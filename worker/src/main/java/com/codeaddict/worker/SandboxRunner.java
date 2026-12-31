package com.codeaddict.worker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Runs one sample at a time inside a fresh, throwaway container with hard
 * sandbox flags, enforces the per-language time limit, captures a capped log
 * stream, and removes exactly its own containers and per-job folder
 * afterwards. Host-side docker failures are surfaced as SYSTEM_ERROR instead
 * of being hidden.
 *
 * <p>Java samples run in two containers: a compile container
 * (eclipse-temurin:21-jdk, javac, 10 s limit) that is the only phase with a
 * writable bind mount (the per-job folder), and a run container that sees the
 * compiled classes read-only and launches {@code java -XX:+UseSerialGC} with a
 * heap below the 256 MB container limit. Python samples keep the single
 * read-only-mount container they always had.
 *
 * <p>Deadline discipline: every inspect call is given only the time remaining
 * before the phase deadline (not the full DOCKER_CMD_TIMEOUT), so a slow
 * daemon cannot push the total runtime past that limit. At the deadline the
 * runner does one final state check with a short independent timeout using the
 * container's StartedAt / FinishedAt to decide whether the sample actually
 * finished in time. Only if it did not (or the state cannot be read) is
 * docker kill issued and TIME_LIMIT reported.
 *
 * <p>Result codes: OK, COMPILE_ERROR, RUNTIME_ERROR (exception class
 * reported), TIME_LIMIT, MEMORY_LIMIT (container OOM kill, or a JVM-reported
 * OutOfMemoryError on a non-zero exit), OUTPUT_LIMIT (output past the 64 KB
 * cap on a normally exiting program), SYSTEM_ERROR (docker/compiler
 * infrastructure failure).
 */
final class SandboxRunner {

    static final Duration PYTHON_TIME_LIMIT = Duration.ofSeconds(5);
    static final Duration JAVA_COMPILE_LIMIT = Duration.ofSeconds(10);
    static final Duration JAVA_RUN_LIMIT_DEFAULT = Duration.ofSeconds(2);
    static final String JAVA_IMAGE = "eclipse-temurin:21-jdk";
    static final String PYTHON_IMAGE = "python:3.12-slim";
    static final String JAVA_HEAP_FLAG = "-Xmx192m";
    static final long CONTAINER_MEMORY_MB = 256;

    static final String OK = "OK";
    static final String COMPILE_ERROR = "COMPILE_ERROR";
    static final String RUNTIME_ERROR = "RUNTIME_ERROR";
    static final String TIME_LIMIT = "TIME_LIMIT";
    static final String MEMORY_LIMIT = "MEMORY_LIMIT";
    static final String OUTPUT_LIMIT = "OUTPUT_LIMIT";
    static final String SYSTEM_ERROR = "SYSTEM_ERROR";

    private static final int COMPILER_OUTPUT_MAX_CHARS = 2_000;

    /**
     * Matches the JVM's own report line, e.g.
     * {@code Exception in thread "main" java.lang.OutOfMemoryError: Java heap space}.
     * Deliberately line-anchored and paired with a non-zero exit code so a
     * program that merely prints the text (and exits normally) is not
     * classified as MEMORY_LIMIT.
     */
    private static final Pattern JVM_OOM_PATTERN =
            Pattern.compile("(?m)^Exception in thread .*java\\.lang\\.OutOfMemoryError");

    /** Captures the exception class from an uncaught-exception report line. */
    private static final Pattern JVM_EXCEPTION_CLASS_PATTERN =
            Pattern.compile("(?m)^Exception in thread \"[^\"]*\" ([A-Za-z0-9_.$]+(?:Exception|Error))");

    /** Duration for inspect/kill/rm commands; independent of phase deadlines. */
    private static final Duration DOCKER_CLEANUP_TIMEOUT = Duration.ofSeconds(60);
    /** Extra budget for the live `docker logs -f` follower beyond the phase limit. */
    private static final Duration LIVE_FOLLOW_MARGIN = Duration.ofSeconds(30);
    /** How long the phase waits for the live follower to finish after the container exited. */
    private static final Duration LIVE_JOIN_TIMEOUT = Duration.ofSeconds(20);
    /** Short, independent timeout for the final-state check at the deadline. */
    private static final Duration FINAL_STATE_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration DOCKER_LOGS_TIMEOUT = Duration.ofSeconds(15);
    /** Optional program input is delivered as a read-only file (TDD 8.4). */
    private static final String STDIN_MOUNT_PATH = "/input.txt";
    /** Cap measured in UTF-8 bytes of the input text (1 MB); the backend's
     * 4 KB Run-level limit is a later concern. */
    static final int STDIN_MAX_UTF8_BYTES = 1024 * 1024;
    /** Image pulls can dwarf a sample run; docker run gets its own budget. */
    private static final Duration DOCKER_RUN_TIMEOUT = Duration.ofMinutes(10);
    private static final String CONTAINER_PREFIX = "codeaddict-worker-";

    private final Path sandboxRoot;
    private final CommandRunner commandRunner;
    private final Clock clock;

    SandboxRunner(Path sandboxRoot) {
        this.sandboxRoot = sandboxRoot;
        this.commandRunner = DockerCli::run;
        this.clock = Clock.systemUTC();
    }

    /** Package-visible constructor for tests that inject a fake CommandRunner. */
    SandboxRunner(Path sandboxRoot, CommandRunner commandRunner) {
        this.sandboxRoot = sandboxRoot;
        this.commandRunner = commandRunner;
        this.clock = Clock.systemUTC();
    }

    /** Package-visible constructor for tests that inject both a fake runner and clock. */
    SandboxRunner(Path sandboxRoot, CommandRunner commandRunner, Clock clock) {
        this.sandboxRoot = sandboxRoot;
        this.commandRunner = commandRunner;
        this.clock = clock;
    }

    /** Java run limit: 2 s by default, configurable for this JVM only. */
    static Duration javaRunTimeLimit() {
        return javaRunTimeLimit(System.getProperty("codeaddict.java.timelimit.ms"),
                System.getenv("CODEADDICT_JAVA_TIME_LIMIT_MS"));
    }

    /**
     * Injectable form used by tests: explicit property and environment values
     * in the exact names the runner reads. A positive property wins, then a
     * positive environment value, then the 2 s default. Invalid, blank, or
     * non-positive values fall through to the next source or the default.
     */
    static Duration javaRunTimeLimit(String propertyValue, String envValue) {
        long fromProperty = parsePositive(propertyValue);
        if (fromProperty > 0) {
            return Duration.ofMillis(fromProperty);
        }
        long fromEnv = parsePositive(envValue);
        if (fromEnv > 0) {
            return Duration.ofMillis(fromEnv);
        }
        return JAVA_RUN_LIMIT_DEFAULT;
    }

    private static long parsePositive(String raw) {
        if (raw == null || raw.isBlank()) {
            return -1;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    RunOutcome run(Sample sample) {
        String jobId = sample.id() + "-" + System.currentTimeMillis();
        Path jobDir = sandboxRoot.resolve(jobId);
        Path codeDir = jobDir.resolve("code");
        Path classesDir = jobDir.resolve("classes");
        boolean java = sample.language() == Language.JAVA;

        String runContainerName = java
                ? CONTAINER_PREFIX + jobId + "-run"
                : CONTAINER_PREFIX + jobId;
        String compileContainerName = CONTAINER_PREFIX + jobId + "-compile";

        long startedAt = System.nanoTime();
        long compileMs = 0;
        long runMs = 0;
        StringBuilder hostErrors = new StringBuilder();
        StringBuilder cleanupErrors = new StringBuilder();

        // Filled by the phases; the first non-null terminal marker wins.
        String systemError = null;
        String compileErrorText = null;
        PhaseOutcome runPhaseOutcome = null;

        String compileTarget = compileContainerName;
        String runTarget = runContainerName;
        boolean compileRunFailed = false;
        boolean runRunFailed = false;

        try {
            Files.createDirectories(codeDir);
            String sourceFile = java ? "Main.java" : "main.py";
            Files.writeString(codeDir.resolve(sourceFile), sample.sourceCode(), StandardCharsets.UTF_8);

            // Optional program input: measured in UTF-8 bytes, written to a
            // per-job file that only the run container sees, read-only. Blank
            // or absent input means no file and no redirection: the program
            // gets the container default and immediate EOF.
            if (sample.hasStdin()) {
                long stdinBytes = sample.stdin().getBytes(StandardCharsets.UTF_8).length;
                if (stdinBytes > STDIN_MAX_UTF8_BYTES) {
                    systemError = "stdin exceeds the 1 MB (1,048,576 UTF-8 byte) input cap: "
                            + stdinBytes + " bytes";
                } else {
                    Files.writeString(jobDir.resolve("input.txt"), sample.stdin(),
                            StandardCharsets.UTF_8);
                }
            }

            if (java && systemError == null) {
                Files.createDirectories(classesDir);
                long compileStarted = System.nanoTime();
                PhaseOutcome compileOutcome = runPhase(
                        javaCompileArgs(compileContainerName, jobId, jobDir),
                        compileContainerName,
                        JAVA_COMPILE_LIMIT,
                        hostErrors);
                compileMs = Duration.ofNanos(System.nanoTime() - compileStarted).toMillis();
                compileTarget = compileOutcome.target();
                compileRunFailed = compileOutcome.dockerRunFailed();

                if (compileOutcome.dockerRunFailed()) {
                    systemError = "javac container could not be started (SYSTEM_ERROR): "
                            + compileOutcome.runFailureDetail();
                } else if (compileOutcome.timedOut()) {
                    systemError = "javac exceeded the " + JAVA_COMPILE_LIMIT.toSeconds()
                            + " s compile limit (SYSTEM_ERROR, not a compile error)";
                } else if (compileOutcome.exitCode() != null && compileOutcome.exitCode() != 0) {
                    compileErrorText = sanitizeCompilerOutput(compileOutcome.logs().text());
                } else if (!Files.exists(classesDir.resolve("Main.class"))) {
                    systemError = "javac reported success but "
                            + classesDir.resolve("Main.class")
                            + " was not created: the non-root user (10001:10001) could not write "
                            + "the mounted job folder. Refusing to loosen hardening flags or run as root.";
                }
            }

            if (systemError == null && compileErrorText == null) {
                long runStarted = System.nanoTime();
                runPhaseOutcome = runPhase(
                        runArgs(sample, runContainerName, jobId, jobDir, codeDir, classesDir),
                        runContainerName,
                        java ? javaRunTimeLimit() : PYTHON_TIME_LIMIT,
                        hostErrors);
                runMs = Duration.ofNanos(System.nanoTime() - runStarted).toMillis();
                runTarget = runPhaseOutcome.target();
                runRunFailed = runPhaseOutcome.dockerRunFailed();
            }
        } catch (IOException e) {
            hostErrors.append("host error: ").append(e).append('\n');
        } finally {
            cleanupContainer(compileContainerName, compileTarget, compileRunFailed, cleanupErrors);
            cleanupContainer(runContainerName, runTarget, runRunFailed, cleanupErrors);
            deleteJobFolder(jobDir, cleanupErrors);
        }

        String cleanupError = cleanupErrors.toString();
        hostErrors.append(cleanupError);

        if (systemError == null && runPhaseOutcome != null && runPhaseOutcome.dockerRunFailed()) {
            systemError = runPhaseOutcome.runFailureDetail();
        }

        String result;
        Integer exitCode = null;
        boolean oomKilled = false;
        boolean outputTruncated = false;
        long drained = 0;
        long retained = 0;
        String exceptionClass = null;
        String output;

        if (systemError != null) {
            result = SYSTEM_ERROR;
            output = systemError;
        } else if (compileErrorText != null) {
            result = COMPILE_ERROR;
            output = compileErrorText;
        } else if (runPhaseOutcome != null) {
            DockerCli.LogsCapture logs = runPhaseOutcome.logs();
            exitCode = runPhaseOutcome.exitCode();
            oomKilled = runPhaseOutcome.oomKilled();
            outputTruncated = logs.truncated() || logs.limitExceeded();
            drained = logs.drainedBytes();
            retained = logs.retainedBytes();
            String logsText = logs.text();
            exceptionClass = exceptionClassFrom(logsText);
            result = classify(runPhaseOutcome.timedOut(), oomKilled, exitCode,
                    jvmReportedOutOfMemory(logsText, exitCode), logs.limitExceeded());
            output = hostErrors.isEmpty()
                    ? logsText
                    : "HOST ERRORS:\n" + hostErrors + "---\n" + logsText;
        } else {
            result = SYSTEM_ERROR;
            output = "no execution phase produced a result";
        }

        if (systemError != null || compileErrorText != null) {
            output = hostErrors.isEmpty()
                    ? output
                    : output + "\nHOST ERRORS:\n" + hostErrors;
            if (!cleanupError.isBlank()) {
                output = output + "\nCLEANUP ERRORS:\n" + cleanupError;
            }
            outputTruncated = false;
        }

        return new RunOutcome(
                sample.id(), sample.title(), sample.language(), result, exitCode,
                Duration.ofNanos(System.nanoTime() - startedAt).toMillis(),
                compileMs, runMs, oomKilled, exceptionClass,
                outputTruncated, drained, retained, output, cleanupError,
                runPhaseOutcome == null ? null : runPhaseOutcome.startedAt(),
                runPhaseOutcome == null ? null : runPhaseOutcome.finishedAt());
    }

    // --- phases --------------------------------------------------------

    /**
     * One container phase: start with {@code docker run -d}, wait for
     * completion under the given limit, then read exit code, OOM flag, and
     * capped logs. Never removes the container; cleanup is centralised in the
     * caller's finally block.
     */
    private PhaseOutcome runPhase(List<String> dockerArgs, String containerName, Duration limit,
                                  StringBuilder hostErrors) {
        String target = containerName;
        DockerCli.LogsCapture logs = new DockerCli.LogsCapture("", false, 0, 0, false);
        DockerCli.CmdResult started = commandRunner.run(dockerArgs, DOCKER_RUN_TIMEOUT);
        if (started.exitCode() != 0) {
            return new PhaseOutcome(true,
                    "docker run failed (exit " + started.exitCode()
                            + (started.timedOut() ? ", timed out" : "") + "): " + started.stderr(),
                    false, null, false, logs, target, null, null);
        }
        String createdId = DockerCli.firstLine(started, "");
        if (!createdId.isBlank()) {
            target = createdId;
        }
        final String followTarget = target;

        // Live output counting: follow the container's output from the moment
        // it exists, so the drained/truncated metrics reflect what the program
        // actually wrote — json-file rotation can shrink or discard stored
        // logs, but it cannot un-write bytes the follower already consumed.
        // The follower ends when the container exits (or is killed at the
        // deadline); the margin keeps it alive through our teardown calls.
        java.util.concurrent.CompletableFuture<DockerCli.CmdResult> liveFollow =
                java.util.concurrent.CompletableFuture.supplyAsync(() ->
                        commandRunner.run(List.of("logs", "-f", followTarget),
                                limit.plus(LIVE_FOLLOW_MARGIN)));

        boolean timedOut = awaitCompletion(target, limit, hostErrors);

        DockerCli.CmdResult exitProbe = commandRunner.run(
                List.of("inspect", "-f", "{{.State.ExitCode}}", target), DOCKER_CLEANUP_TIMEOUT);
        Integer exitCode = parseIntOr(exitProbe, hostErrors, -999);
        boolean oomKilled = Boolean.parseBoolean(DockerCli.firstLine(commandRunner.run(
                List.of("inspect", "-f", "{{.State.OOMKilled}}", target), DOCKER_CLEANUP_TIMEOUT), "false"));

        String[] containerTimes = readContainerTimes(target, hostErrors);

        DockerCli.CmdResult liveResult = null;
        try {
            liveResult = liveFollow.get(LIVE_JOIN_TIMEOUT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (RuntimeException | java.util.concurrent.ExecutionException
                 | java.util.concurrent.TimeoutException | InterruptedException e) {
            liveFollow.cancel(true);
            hostErrors.append("live log follow failed: ").append(e).append('\n');
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
        DockerCli.CmdResult outputResult = liveResult;
        if (outputResult == null) {
            // Fallback only when the live follower failed; this path is
            // rotation-sensitive and is reported alongside the host error.
            outputResult = commandRunner.run(List.of("logs", target), DOCKER_LOGS_TIMEOUT);
        }
        logs = DockerCli.toLogsCapture(outputResult);
        return new PhaseOutcome(false, null, timedOut, exitCode, oomKilled, logs, target,
                containerTimes[0], containerTimes[1]);
    }

    /** Reads StartedAt|FinishedAt for the timing report; blank values become null. */
    private String[] readContainerTimes(String target, StringBuilder hostErrors) {
        DockerCli.CmdResult probe = commandRunner.run(
                List.of("inspect", "-f", "{{.State.StartedAt}}|{{.State.FinishedAt}}", target),
                DOCKER_CLEANUP_TIMEOUT);
        if (probe.exitCode() != 0 || probe.stdout().isBlank()) {
            if (probe.exitCode() != 0) {
                hostErrors.append("container time probe failed (exit ").append(probe.exitCode())
                        .append(probe.timedOut() ? ", timed out" : "")
                        .append("): ").append(probe.stderr()).append('\n');
            }
            return new String[]{null, null};
        }
        String[] parts = probe.stdout().split("\\|", -1);
        String startedAt = parts.length > 0 && !parts[0].isBlank() ? parts[0].trim() : null;
        String finishedAt = parts.length > 1 && !parts[1].isBlank() ? parts[1].trim() : null;
        return new String[]{startedAt, finishedAt};
    }

    private record PhaseOutcome(boolean dockerRunFailed, String runFailureDetail,
                                 boolean timedOut, Integer exitCode, boolean oomKilled,
                                 DockerCli.LogsCapture logs, String target,
                                 String startedAt, String finishedAt) {
    }

    private List<String> javaCompileArgs(String container, String jobId, Path jobDir) {
        List<String> args = new ArrayList<>();
        args.add("run");
        args.add("-d");
        args.addAll(List.of("--name", container));
        addHardeningFlags(args, jobId);
        args.addAll(List.of("--workdir", "/work"));
        // The compile phase is the ONLY phase with a writable bind mount.
        args.addAll(List.of("-v", windowsFriendly(jobDir.toAbsolutePath()) + ":/work:rw"));
        args.add(JAVA_IMAGE);
        args.addAll(List.of("javac", "-d", "/work/classes", "/work/code/Main.java"));
        return args;
    }

    private List<String> runArgs(Sample sample, String container, String jobId, Path jobDir,
                                 Path codeDir, Path classesDir) {
        List<String> args = new ArrayList<>();
        args.add("run");
        args.add("-d");
        args.addAll(List.of("--name", container));
        addHardeningFlags(args, jobId);
        Path inputFile = jobDir.resolve("input.txt");
        boolean hasInput = Files.exists(inputFile);
        if (sample.language() == Language.JAVA) {
            args.addAll(List.of("--workdir", "/work"));
            args.addAll(List.of("-v", windowsFriendly(classesDir.toAbsolutePath()) + ":/work:ro"));
            if (hasInput) {
                args.addAll(List.of("-v", windowsFriendly(inputFile.toAbsolutePath())
                        + ":" + STDIN_MOUNT_PATH + ":ro"));
                args.add(JAVA_IMAGE);
                // Fixed worker-built text: program identity and redirection
                // only — never input or student code inside the shell string.
                args.addAll(List.of("sh", "-c", stdinRedirectCommand(Language.JAVA)));
            } else {
                args.add(JAVA_IMAGE);
                args.addAll(List.of("java", JAVA_HEAP_FLAG, "-XX:+UseSerialGC", "-cp", "/work", "Main"));
            }
        } else {
            args.addAll(List.of("--workdir", "/code"));
            args.addAll(List.of("-v", windowsFriendly(codeDir.toAbsolutePath()) + ":/code:ro"));
            if (hasInput) {
                args.addAll(List.of("-v", windowsFriendly(inputFile.toAbsolutePath())
                        + ":" + STDIN_MOUNT_PATH + ":ro"));
                args.add(PYTHON_IMAGE);
                args.addAll(List.of("sh", "-c", stdinRedirectCommand(Language.PYTHON)));
            } else {
                args.add(PYTHON_IMAGE);
                args.addAll(List.of("python", "/code/main.py"));
            }
        }
        return args;
    }

    /**
     * The exact argv the run phase already uses today, joined into a fixed
     * shell line with the input redirection appended. Built only from worker
     * constants; no input or student data is ever interpolated.
     */
    static String stdinRedirectCommand(Language language) {
        List<String> argv = language == Language.JAVA
                ? List.of("exec", "java", JAVA_HEAP_FLAG, "-XX:+UseSerialGC", "-cp", "/work", "Main")
                : List.of("exec", "python", "/code/main.py");
        return String.join(" ", argv) + " < " + STDIN_MOUNT_PATH;
    }

    private void addHardeningFlags(List<String> args, String jobId) {
        args.addAll(List.of(
                "--user", "10001:10001",
                "--cap-drop", "ALL",
                "--security-opt", "no-new-privileges:true",
                "--network", "none",
                "--read-only",
                "--tmpfs", "/tmp:rw,noexec,nosuid,size=16m",
                "--pids-limit", "64",
                "--memory", CONTAINER_MEMORY_MB + "m",
                "--memory-swap", CONTAINER_MEMORY_MB + "m",
                "--cpus", "1",
                "--log-opt", "max-size=1m",
                "--log-opt", "max-file=1",
                "--label", "codeaddict.job=" + jobId
        ));
    }

    // --- classification and text handling -------------------------------

    static String classify(boolean timedOut, boolean oomKilled, Integer exitCode,
                           boolean jvmOomReported, boolean outputLimitExceeded) {
        if (timedOut) {
            return TIME_LIMIT;
        }
        if (oomKilled || jvmOomReported) {
            return MEMORY_LIMIT;
        }
        if (exitCode != null && exitCode != 0) {
            return RUNTIME_ERROR;
        }
        if (outputLimitExceeded) {
            return OUTPUT_LIMIT;
        }
        return OK;
    }

    /**
     * MEMORY_LIMIT from an OutOfMemoryError only when the JVM itself reported
     * it (line-anchored report) AND the process exited non-zero. A program
     * that merely prints the text and exits normally stays OK.
     */
    static boolean jvmReportedOutOfMemory(String text, Integer exitCode) {
        if (exitCode == null || exitCode == 0 || text == null) {
            return false;
        }
        return JVM_OOM_PATTERN.matcher(text).find();
    }

    static String exceptionClassFrom(String text) {
        if (text == null) {
            return null;
        }
        Matcher matcher = JVM_EXCEPTION_CLASS_PATTERN.matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }

    /**
     * Strips container paths (keeps {@code Main.java:line:} so line numbers
     * survive), then trims to at most 2,000 characters keeping both a head
     * and a tail of the compiler output.
     */
    static String sanitizeCompilerOutput(String raw) {
        if (raw == null || raw.isBlank()) {
            return "(javac produced no output)";
        }
        String s = raw
                .replace("/work/code/", "")
                .replace("/work/", "")
                .replaceAll("(?m)^/[^\\s:]*Main\\.java", "Main.java");
        if (s.length() > COMPILER_OUTPUT_MAX_CHARS) {
            int head = 1_700;
            int tail = 250;
            s = s.substring(0, head)
                    + "\n...[compiler output truncated]...\n"
                    + s.substring(s.length() - tail);
        }
        return s.trim();
    }

    // --- waiting, cleanup, utilities ------------------------------------

    /** Legacy signature kept for the Python limit and existing tests. */
    boolean awaitCompletion(String container, StringBuilder hostErrors) {
        return awaitCompletion(container, PYTHON_TIME_LIMIT, hostErrors);
    }

    /**
     * Polls the container status until it exits or the phase deadline passes.
     * Each inspect call receives only the time remaining before the deadline,
     * so a slow daemon cannot push past it. When time runs out the method
     * performs one final state check with a short, independent timeout: it
     * reads StartedAt and FinishedAt to determine whether the container
     * actually finished within the limit. If yes, the real exit is returned.
     * If the container is still running, or the state cannot be read, docker
     * kill is issued, the error (if any) is recorded, and a timeout is
     * returned.
     *
     * @return true if the phase timed out, false if it finished in time
     */
    boolean awaitCompletion(String container, Duration limit, StringBuilder hostErrors) {
        // Capture nanoTime and Instant at the same point so the two clocks are aligned.
        long deadlineNanos = System.nanoTime() + limit.toNanos();
        Instant deadlineInstant = Instant.now(clock).plus(limit);

        while (true) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0) {
                break;
            }
            Duration inspectTimeout = Duration.ofNanos(
                    Math.min(remainingNanos, DOCKER_CLEANUP_TIMEOUT.toNanos()));
            DockerCli.CmdResult status = commandRunner.run(
                    List.of("inspect", "-f", "{{.State.Status}}", container), inspectTimeout);

            if (status.exitCode() == 0 && "exited".equals(status.stdout())) {
                return false;
            }
            sleepQuietly(50);
        }

        return checkFinalState(container, deadlineInstant, hostErrors);
    }

    /**
     * Reads the container's StartedAt and FinishedAt with a short independent
     * timeout. FinishedAt is compared against the wall-clock deadline Instant
     * (not against the runtime duration): if FinishedAt is at or before the
     * deadline the sample finished in time; if it is after the deadline, or
     * equals Docker's zero date (0001-01-01T00:00:00Z — meaning the container
     * never finished), or cannot be parsed, the phase timed out.
     */
    private boolean checkFinalState(String container, Instant deadlineInstant, StringBuilder hostErrors) {
        // Docker's sentinel value for "not finished yet"
        final Instant DOCKER_ZERO = Instant.parse("0001-01-01T00:00:00Z");

        DockerCli.CmdResult state = commandRunner.run(
                List.of("inspect", "-f",
                        "{{.State.Status}}|{{.State.StartedAt}}|{{.State.FinishedAt}}",
                        container),
                FINAL_STATE_TIMEOUT);

        if (state.exitCode() == 0 && !state.stdout().isBlank()) {
            String[] parts = state.stdout().split("\\|", -1);
            String status = parts[0].trim();
            if ("exited".equals(status) && parts.length >= 3) {
                try {
                    Instant finished = Instant.parse(parts[2].trim());
                    // Zero date means Docker has not recorded a real finish time.
                    if (!finished.equals(DOCKER_ZERO) && !finished.isAfter(deadlineInstant)) {
                        return false; // finished at or before the wall-clock deadline
                    }
                } catch (Exception ignored) {
                    // unparseable FinishedAt falls through to kill
                }
            }
        } else if (state.exitCode() != 0) {
            hostErrors.append("final state check failed (exit ").append(state.exitCode())
                    .append(state.timedOut() ? ", timed out" : "")
                    .append("): ").append(state.stderr()).append('\n');
        }

        // Container is still running, missed the deadline, or state unreadable: kill it.
        DockerCli.CmdResult kill = commandRunner.run(
                List.of("kill", container), DOCKER_CLEANUP_TIMEOUT);
        if (kill.exitCode() != 0) {
            hostErrors.append("docker kill failed (exit ").append(kill.exitCode())
                    .append(kill.timedOut() ? ", timed out" : "")
                    .append("): ").append(kill.stderr()).append('\n');
        }
        return true;
    }

    private void cleanupContainer(String container, String target, boolean dockerRunFailed,
                                  StringBuilder cleanupErrors) {
        final int maxAttempts = dockerRunFailed ? 12 : 6;
        String rmFailure = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                DockerCli.CmdResult rm = commandRunner.run(
                        List.of("rm", "-f", target), DOCKER_CLEANUP_TIMEOUT);
                if (rm.exitCode() != 0 && !isNoSuchContainer(rm.stderr())) {
                    rmFailure = "docker rm failed (exit " + rm.exitCode()
                            + (rm.timedOut() ? ", timed out" : "")
                            + "): " + rm.stderr();
                }
                DockerCli.CmdResult check = commandRunner.run(
                        List.of("inspect", "-f", "{{.Id}}", target), DOCKER_CLEANUP_TIMEOUT);
                if (check.exitCode() != 0) {
                    if (!dockerRunFailed || attempt == maxAttempts) {
                        if (rmFailure != null) {
                            appendCleanupError(cleanupErrors, rmFailure);
                        }
                        return;
                    }
                    sleepQuietly(250);
                    continue;
                }
                if (attempt == maxAttempts) {
                    if (rmFailure != null) {
                        appendCleanupError(cleanupErrors, rmFailure);
                    }
                    appendCleanupError(cleanupErrors,
                            "container " + container + " still exists after cleanup attempts");
                    return;
                }
                sleepQuietly(250);
            } catch (RuntimeException e) {
                appendCleanupError(cleanupErrors, "docker cleanup failed: " + e);
                return;
            }
        }
    }

    /**
     * Deletes the per-job folder (source and classes) recursively, always,
     * including after failures — target/ content is never kept or committed.
     */
    private static void deleteJobFolder(Path jobDir, StringBuilder cleanupErrors) {
        if (jobDir == null || !Files.exists(jobDir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(jobDir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.delete(path);
                } catch (IOException e) {
                    appendCleanupError(cleanupErrors, "could not delete " + path + ": " + e);
                }
            });
        } catch (IOException | RuntimeException e) {
            appendCleanupError(cleanupErrors, "job folder cleanup failed: " + e);
        }
    }

    private static boolean isNoSuchContainer(String stderr) {
        String lower = stderr.toLowerCase(Locale.ROOT);
        return lower.contains("no such container") || lower.contains("no such object");
    }

    private static void appendCleanupError(StringBuilder cleanupErrors, String message) {
        cleanupErrors.append(message.trim()).append('\n');
    }

    private static Integer parseIntOr(DockerCli.CmdResult probe, StringBuilder hostErrors, int fallback) {
        try {
            return Integer.parseInt(probe.stdout());
        } catch (NumberFormatException e) {
            hostErrors.append("could not read exit code (probe exit ")
                    .append(probe.exitCode()).append("): ").append(probe.stderr()).append('\n');
            return fallback;
        }
    }

    static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String windowsFriendly(Path path) {
        return path.toString().replace('\\', '/');
    }
}
