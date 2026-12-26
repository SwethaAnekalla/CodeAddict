package com.codeaddict.worker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Runs one sample at a time inside a fresh, throwaway python:3.12-slim
 * container with hard sandbox flags, enforces the 5-second sample time limit,
 * captures a capped log stream, and removes exactly its own container
 * afterwards. Host-side docker failures are surfaced in the reported output
 * instead of being hidden.
 *
 * <p>Deadline discipline: every inspect call is given only the time remaining
 * before the sample deadline (not the full DOCKER_CMD_TIMEOUT), so a slow
 * daemon cannot push the total runtime past that limit. At the deadline the
 * runner does one final state check with a short independent timeout using the
 * container's StartedAt / FinishedAt to decide whether the sample actually
 * finished in time. Only if it did not (or the state cannot be read) is
 * docker kill issued and TIMEOUT reported.
 */
final class SandboxRunner {

    private static final Duration SAMPLE_TIME_LIMIT = Duration.ofSeconds(5);
    /** Image pulls can dwarf a sample run; docker run gets its own budget. */
    private static final Duration DOCKER_RUN_TIMEOUT = Duration.ofMinutes(10);
    /** Independent budget for cleanup and final-state commands. */
    private static final Duration DOCKER_CLEANUP_TIMEOUT = Duration.ofSeconds(60);
    /** Short, independent timeout for the final-state check at the deadline. */
    private static final Duration FINAL_STATE_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration DOCKER_LOGS_TIMEOUT = Duration.ofSeconds(15);
    private static final String CONTAINER_PREFIX = "codeaddict-worker-";
    private static final String IMAGE = "python:3.12-slim";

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

    RunOutcome run(Sample sample) {
        String jobId = sample.id() + "-" + System.currentTimeMillis();
        String container = CONTAINER_PREFIX + jobId;
        String target = container;
        Path codeDir = sandboxRoot.resolve(jobId).resolve("code");
        long startedAt = System.nanoTime();
        boolean timedOut = false;
        Integer exitCode = null;
        boolean oomKilled = false;
        StringBuilder hostErrors = new StringBuilder();
        StringBuilder cleanupErrors = new StringBuilder();
        DockerCli.LogsCapture logs = new DockerCli.LogsCapture("", false, 0);
        String dockerRunFailure = null;

        try {
            Files.createDirectories(codeDir);
            Files.writeString(codeDir.resolve("main.py"), sample.pythonCode(), StandardCharsets.UTF_8);

            DockerCli.CmdResult started = commandRunner.run(
                    dockerRunArgs(container, jobId, codeDir), DOCKER_RUN_TIMEOUT);
            if (started.exitCode() != 0) {
                dockerRunFailure = "docker run failed (exit " + started.exitCode()
                        + (started.timedOut() ? ", timed out" : "") + "): " + started.stderr();
            } else {
                String createdId = DockerCli.firstLine(started, "");
                if (!createdId.isBlank()) {
                    target = createdId;
                }

                timedOut = awaitCompletion(target, hostErrors);

                DockerCli.CmdResult exitProbe = commandRunner.run(
                        List.of("inspect", "-f", "{{.State.ExitCode}}", target), DOCKER_CLEANUP_TIMEOUT);
                exitCode = parseIntOr(exitProbe, hostErrors, -999);
                oomKilled = Boolean.parseBoolean(DockerCli.firstLine(commandRunner.run(
                        List.of("inspect", "-f", "{{.State.OOMKilled}}", target), DOCKER_CLEANUP_TIMEOUT), "false"));

                logs = DockerCli.toLogsCapture(commandRunner.run(
                        List.of("logs", target), DOCKER_LOGS_TIMEOUT));
            }
        } catch (IOException e) {
            hostErrors.append("host error: ").append(e).append('\n');
        } finally {
            cleanupContainer(container, target, dockerRunFailure != null, cleanupErrors);
        }

        String cleanupError = cleanupErrors.toString();
        if (dockerRunFailure != null) {
            String detail = cleanupError.isEmpty()
                    ? dockerRunFailure
                    : dockerRunFailure + "\nCLEANUP ERRORS:\n" + cleanupError;
            return new RunOutcome(
                    sample.id(), sample.title(), "DOCKER_RUN_FAILED", null,
                    elapsedMs(startedAt), false, !cleanupError.isEmpty(),
                    0, 0, detail, cleanupError);
        }

        hostErrors.append(cleanupError);
        String result = classify(timedOut, oomKilled, exitCode);
        String output = hostErrors.isEmpty()
                ? logs.text()
                : "HOST ERRORS:\n" + hostErrors + "---\n" + logs.text();
        return new RunOutcome(
                sample.id(), sample.title(), result, exitCode,
                elapsedMs(startedAt), oomKilled,
                logs.truncated() || hostErrors.length() > 0,
                logs.drainedBytes(), logs.text().getBytes(StandardCharsets.UTF_8).length,
                output, cleanupError);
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

    private static boolean isNoSuchContainer(String stderr) {
        String lower = stderr.toLowerCase(Locale.ROOT);
        return lower.contains("no such container") || lower.contains("no such object");
    }

    private static void appendCleanupError(StringBuilder cleanupErrors, String message) {
        cleanupErrors.append(message.trim()).append('\n');
    }

    /**
     * Polls the container status until it exits or the sample deadline passes.
     *
     * <p>Each inspect call receives only the time remaining before the deadline,
     * so a slow daemon cannot push past it. When time runs out the method
     * performs one final state check with a short, independent timeout: it reads
     * StartedAt and FinishedAt to determine whether the container actually
     * finished within the sample limit. If yes, the real exit is returned. If
     * the container is still running, or the state cannot be read, docker kill
     * is issued, the error (if any) is recorded, and TIMEOUT is returned.
     *
     * @return true if the sample timed out, false if it finished in time
     */
    boolean awaitCompletion(String container, StringBuilder hostErrors) {
        // Capture nanoTime and Instant at the same point so the two clocks are aligned.
        long deadlineNanos = System.nanoTime() + SAMPLE_TIME_LIMIT.toNanos();
        Instant deadlineInstant = Instant.now(clock).plus(SAMPLE_TIME_LIMIT);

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
     * never finished), or cannot be parsed, the sample is TIMEOUT.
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

    private List<String> dockerRunArgs(String container, String jobId, Path codeDir) {
        String mount = windowsFriendly(codeDir.toAbsolutePath()) + ":/code:ro";
        return new ArrayList<>(List.of(
                "run", "-d",
                "--name", container,
                "--user", "10001:10001",
                "--cap-drop", "ALL",
                "--security-opt", "no-new-privileges:true",
                "--network", "none",
                "--read-only",
                "--tmpfs", "/tmp:rw,noexec,nosuid,size=16m",
                "--pids-limit", "64",
                "--memory", "256m",
                "--memory-swap", "256m",
                "--cpus", "1",
                "--log-opt", "max-size=1m",
                "--log-opt", "max-file=1",
                "--label", "codeaddict.job=" + jobId,
                "--workdir", "/code",
                "-v", mount,
                IMAGE,
                "python", "/code/main.py"
        ));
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

    private static String classify(boolean timedOut, boolean oomKilled, Integer exitCode) {
        if (timedOut) {
            return "TIMEOUT";
        }
        if (oomKilled) {
            return "OOM_KILLED";
        }
        if (exitCode != null && exitCode == 0) {
            return "OK";
        }
        return "FAILED";
    }

    private static long elapsedMs(long startedAt) {
        return Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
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
