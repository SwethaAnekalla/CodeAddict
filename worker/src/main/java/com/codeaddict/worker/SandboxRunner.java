package com.codeaddict.worker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs one sample at a time inside a fresh, throwaway python:3.12-slim
 * container with hard sandbox flags, enforces the 5-second sample time limit,
 * captures a capped log stream, and removes exactly its own container
 * afterwards. Host-side docker failures are surfaced in the reported output
 * instead of being hidden.
 */
final class SandboxRunner {

    private static final Duration SAMPLE_TIME_LIMIT = Duration.ofSeconds(5);
    /** Image pulls can dwarf a sample run, so docker run gets its own budget. */
    private static final Duration DOCKER_RUN_TIMEOUT = Duration.ofMinutes(10);
    private static final Duration DOCKER_CMD_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration DOCKER_LOGS_TIMEOUT = Duration.ofSeconds(15);
    private static final long OUTPUT_CAP_BYTES = 64L * 1024;
    private static final String CONTAINER_PREFIX = "codeaddict-worker-";
    private static final String IMAGE = "python:3.12-slim";

    private final Path sandboxRoot;

    SandboxRunner(Path sandboxRoot) {
        this.sandboxRoot = sandboxRoot;
    }

    RunOutcome run(Sample sample) {
        String jobId = sample.id() + "-" + System.currentTimeMillis();
        String container = CONTAINER_PREFIX + jobId;
        Path codeDir = sandboxRoot.resolve(jobId).resolve("code");
        long startedAt = System.nanoTime();
        boolean timedOut = false;
        Integer exitCode = null;
        boolean oomKilled = false;
        StringBuilder hostErrors = new StringBuilder();
        DockerCli.LogsCapture logs = new DockerCli.LogsCapture("", false, 0);

        try {
            Files.createDirectories(codeDir);
            Files.writeString(codeDir.resolve("main.py"), sample.pythonCode(), StandardCharsets.UTF_8);

            DockerCli.CmdResult started =
                    DockerCli.run(dockerRunArgs(container, jobId, codeDir), DOCKER_RUN_TIMEOUT);
            if (started.exitCode() != 0) {
                return failed(sample, "DOCKER_RUN_FAILED",
                        "docker run failed (exit " + started.exitCode()
                                + (started.timedOut() ? ", timed out" : "") + "): " + started.stderr(),
                        elapsedMs(startedAt));
            }

            timedOut = awaitCompletion(container, hostErrors);

            DockerCli.CmdResult exitProbe = DockerCli.run(
                    List.of("inspect", "-f", "{{.State.ExitCode}}", container), DOCKER_CMD_TIMEOUT);
            exitCode = parseIntOr(exitProbe, hostErrors, -999);
            oomKilled = Boolean.parseBoolean(DockerCli.firstLine(DockerCli.run(
                    List.of("inspect", "-f", "{{.State.OOMKilled}}", container), DOCKER_CMD_TIMEOUT), "false"));

            logs = DockerCli.streamLogs(container, OUTPUT_CAP_BYTES, DOCKER_LOGS_TIMEOUT);
        } catch (IOException e) {
            hostErrors.append("host error: ").append(e).append('\n');
        } finally {
            // Always remove only this run's own container, even on failure paths.
            DockerCli.CmdResult rm = DockerCli.run(List.of("rm", "-f", container), DOCKER_CMD_TIMEOUT);
            if (rm.exitCode() != 0) {
                hostErrors.append("docker rm failed (exit ").append(rm.exitCode())
                        .append(rm.timedOut() ? ", timed out" : "")
                        .append("): ").append(rm.stderr()).append('\n');
            }
        }

        String result = classify(timedOut, oomKilled, exitCode);
        String output = hostErrors.isEmpty()
                ? logs.text()
                : "HOST ERRORS:\n" + hostErrors + "---\n" + logs.text();
        return new RunOutcome(
                sample.id(),
                sample.title(),
                result,
                exitCode,
                elapsedMs(startedAt),
                oomKilled,
                logs.truncated() || hostErrors.length() > 0,
                logs.totalBytes(),
                output
        );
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

    /** Polls the container until it exits or the sample time limit passes; true means timeout. */
    private boolean awaitCompletion(String container, StringBuilder hostErrors) {
        long deadline = System.nanoTime() + SAMPLE_TIME_LIMIT.toNanos();
        String lastStatus = "";
        while (System.nanoTime() < deadline) {
            DockerCli.CmdResult status = DockerCli.run(
                    List.of("inspect", "-f", "{{.State.Status}}", container), DOCKER_CMD_TIMEOUT);
            if (status.exitCode() != 0) {
                hostErrors.append("docker inspect(status) failed (exit ").append(status.exitCode())
                        .append(status.timedOut() ? ", timed out" : "")
                        .append("): ").append(status.stderr()).append('\n');
            } else {
                lastStatus = status.stdout();
                if ("exited".equals(lastStatus)) {
                    return false;
                }
            }
            sleepQuietly(50);
        }
        if ("exited".equals(lastStatus)) {
            return false; // exited between the last poll and the deadline
        }
        DockerCli.CmdResult kill = DockerCli.run(List.of("kill", container), DOCKER_CMD_TIMEOUT);
        if (kill.exitCode() != 0) {
            hostErrors.append("docker kill failed (exit ").append(kill.exitCode())
                    .append(kill.timedOut() ? ", timed out" : "")
                    .append("): ").append(kill.stderr()).append('\n');
        }
        return true;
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

    private static RunOutcome failed(Sample sample, String result, String detail, long elapsedMs) {
        return new RunOutcome(sample.id(), sample.title(), result, null, elapsedMs, false, false, 0, detail);
    }

    private static long elapsedMs(long startedAt) {
        return Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Docker Desktop on Windows accepts drive paths best with forward slashes. */
    private static String windowsFriendly(Path path) {
        return path.toString().replace('\\', '/');
    }
}
