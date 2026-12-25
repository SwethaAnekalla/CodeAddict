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
 * container with hard sandbox flags, enforces the time limit, captures a
 * capped log stream, and removes exactly its own container afterwards.
 */
final class SandboxRunner {

    private static final Duration TIME_LIMIT = Duration.ofSeconds(5);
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
        DockerCli.LogsCapture logs = new DockerCli.LogsCapture("", false, 0);

        try {
            Files.createDirectories(codeDir);
            Files.writeString(codeDir.resolve("main.py"), sample.pythonCode(), StandardCharsets.UTF_8);

            DockerCli.CmdResult started = DockerCli.run(dockerRunArgs(container, jobId, codeDir));
            if (started.exitCode() != 0) {
                return failed(sample, "DOCKER_RUN_FAILED", "docker run failed (exit " + started.exitCode()
                        + "): " + started.stderr(), elapsedMs(startedAt));
            }

            timedOut = awaitCompletion(container);

            exitCode = parseExitCode(container);
            oomKilled = Boolean.parseBoolean(
                    DockerCli.firstLine(DockerCli.run(List.of("inspect", "-f", "{{.State.OOMKilled}}", container)), "false"));
            logs = DockerCli.streamLogs(container, OUTPUT_CAP_BYTES, Duration.ofSeconds(15));
        } catch (IOException e) {
            return failed(sample, "HOST_ERROR", e.toString(), elapsedMs(startedAt));
        } finally {
            // Always remove only this run's own container, even on failure paths.
            DockerCli.run(List.of("rm", "-f", container));
        }

        String result = classify(timedOut, oomKilled, exitCode);
        return new RunOutcome(
                sample.id(),
                sample.title(),
                result,
                exitCode,
                elapsedMs(startedAt),
                oomKilled,
                logs.truncated(),
                logs.totalBytes(),
                logs.text()
        );
    }

    private List<String> dockerRunArgs(String container, String jobId, Path codeDir) {
        String mount = windowsFriendly(codeDir.toAbsolutePath()) + ":/code:ro";
        List<String> args = new ArrayList<>(List.of(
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
        return args;
    }

    /** Polls the container until it exits or the time limit passes; returns true on timeout. */
    private boolean awaitCompletion(String container) {
        long deadline = System.nanoTime() + TIME_LIMIT.toNanos();
        while (System.nanoTime() < deadline) {
            DockerCli.CmdResult status = DockerCli.run(
                    List.of("inspect", "-f", "{{.State.Status}}", container));
            if ("exited".equals(DockerCli.firstLine(status, "running"))) {
                return false;
            }
            sleepQuietly(50);
        }
        DockerCli.run(List.of("kill", container));
        return true;
    }

    private Integer parseExitCode(String container) {
        DockerCli.CmdResult code = DockerCli.run(
                List.of("inspect", "-f", "{{.State.ExitCode}}", container));
        try {
            return Integer.parseInt(DockerCli.firstLine(code, "-999"));
        } catch (NumberFormatException e) {
            return -999;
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
