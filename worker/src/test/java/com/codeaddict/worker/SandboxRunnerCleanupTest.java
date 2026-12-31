package com.codeaddict.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;
import org.junit.jupiter.api.io.TempDir;

class SandboxRunnerCleanupTest {

    @TempDir
    Path tempDir;

    @Test
    void cleanupAttemptedAfterSuccess_andOutputMetricsAreAccurate() {
        List<String> commands = new ArrayList<>();
        AtomicBoolean removed = new AtomicBoolean(false);
        CommandRunner fake = (args, timeout) -> {
            String cmd = String.join(" ", args);
            commands.add(cmd);
            if (cmd.startsWith("run -d")) return ok("created-id");
            if (cmd.contains("{{.State.Status}}")) return ok("exited");
            if (cmd.contains("{{.State.ExitCode}}")) return ok("0");
            if (cmd.contains("{{.State.OOMKilled}}")) return ok("false");
            if (cmd.contains("StartedAt")) return ok("started|finished");
            if (cmd.startsWith("logs ")) {
                return new DockerCli.CmdResult(0, "A".repeat(70_000), "", false, true, 100_000);
            }
            if (cmd.startsWith("rm -f ")) {
                removed.set(true);
                return ok("created-id");
            }
            if (cmd.contains("{{.Id}}")) {
                return removed.get() ? err("Error: No such object: created-id") : ok("created-id");
            }
            throw new AssertionError("unexpected command: " + cmd);
        };

        RunOutcome outcome = new SandboxRunner(tempDir, fake).run(sample());

        assertEquals("OUTPUT_LIMIT", outcome.result(),
                "a normally exiting program whose output passed the 64 KB cap is OUTPUT_LIMIT");
        assertEquals(0, outcome.exitCode());
        assertEquals("", outcome.cleanupError());
        assertTrue(commands.contains("rm -f created-id"));
        assertTrue(commands.stream().anyMatch(c -> c.contains("{{.Id}}")));
        assertEquals(100_000, outcome.outputDrainedBytes());
        assertEquals(70_000, outcome.outputRetainedBytes());
        assertTrue(outcome.outputTruncated());
    }

    @Test
    @Timeout(value = 15, threadMode = ThreadMode.SEPARATE_THREAD)
    void cleanupAttemptedAfterTimeout() {
        List<String> commands = new ArrayList<>();
        AtomicBoolean removed = new AtomicBoolean(false);
        CommandRunner fake = (args, timeout) -> {
            String cmd = String.join(" ", args);
            commands.add(cmd);
            if (cmd.startsWith("run -d")) return ok("timeout-id");
            if (cmd.contains("{{.State.Status}}")) return ok("running");
            if (cmd.contains("StartedAt")) return ok("running||");
            if (cmd.startsWith("kill ")) return ok("timeout-id");
            if (cmd.contains("{{.State.ExitCode}}")) return ok("137");
            if (cmd.contains("{{.State.OOMKilled}}")) return ok("false");
            if (cmd.startsWith("logs ")) return ok("");
            if (cmd.startsWith("rm -f ")) {
                removed.set(true);
                return ok("timeout-id");
            }
            if (cmd.contains("{{.Id}}")) {
                return removed.get() ? err("Error: No such object: timeout-id") : ok("timeout-id");
            }
            throw new AssertionError("unexpected command: " + cmd);
        };

        RunOutcome outcome = new SandboxRunner(tempDir, fake).run(sample());

        assertEquals("TIME_LIMIT", outcome.result());
        assertEquals("", outcome.cleanupError());
        assertTrue(commands.contains("kill timeout-id"));
        assertTrue(commands.contains("rm -f timeout-id"));
    }

    @Test
    void cleanupAttemptedAfterOomKill() {
        List<String> commands = new ArrayList<>();
        AtomicBoolean removed = new AtomicBoolean(false);
        CommandRunner fake = (args, timeout) -> {
            String cmd = String.join(" ", args);
            commands.add(cmd);
            if (cmd.startsWith("run -d")) return ok("oom-id");
            if (cmd.contains("{{.State.Status}}")) return ok("exited");
            if (cmd.contains("{{.State.ExitCode}}")) return ok("137");
            if (cmd.contains("{{.State.OOMKilled}}")) return ok("true");
            if (cmd.contains("StartedAt")) return ok("started|finished");
            if (cmd.startsWith("logs ")) return ok("");
            if (cmd.startsWith("rm -f ")) {
                removed.set(true);
                return ok("oom-id");
            }
            if (cmd.contains("{{.Id}}")) {
                return removed.get() ? err("Error: No such object: oom-id") : ok("oom-id");
            }
            throw new AssertionError("unexpected command: " + cmd);
        };

        RunOutcome outcome = new SandboxRunner(tempDir, fake).run(sample());

        assertEquals("MEMORY_LIMIT", outcome.result());
        assertTrue(outcome.oomKilled());
        assertEquals("", outcome.cleanupError());
        assertTrue(commands.contains("rm -f oom-id"));
    }

    @Test
    void cleanupAttemptedAfterRuntimeError() {
        List<String> commands = new ArrayList<>();
        AtomicBoolean removed = new AtomicBoolean(false);
        CommandRunner fake = (args, timeout) -> {
            String cmd = String.join(" ", args);
            commands.add(cmd);
            if (cmd.startsWith("run -d")) return ok("error-id");
            if (cmd.contains("{{.State.Status}}")) return ok("exited");
            if (cmd.contains("{{.State.ExitCode}}")) return ok("1");
            if (cmd.contains("{{.State.OOMKilled}}")) return ok("false");
            if (cmd.contains("StartedAt")) return ok("started|finished");
            if (cmd.startsWith("logs ")) return ok("ZeroDivisionError");
            if (cmd.startsWith("rm -f ")) {
                removed.set(true);
                return ok("error-id");
            }
            if (cmd.contains("{{.Id}}")) {
                return removed.get() ? err("Error: No such object: error-id") : ok("error-id");
            }
            throw new AssertionError("unexpected command: " + cmd);
        };

        RunOutcome outcome = new SandboxRunner(tempDir, fake).run(sample());

        assertEquals("RUNTIME_ERROR", outcome.result());
        assertEquals(1, outcome.exitCode());
        assertTrue(outcome.output().contains("ZeroDivisionError"));
        assertEquals("", outcome.cleanupError());
        assertTrue(commands.contains("rm -f error-id"));
    }

    @Test
    void cleanupFailureReportedWithoutHidingOriginalResult() {
        CommandRunner fake = (args, timeout) -> {
            String cmd = String.join(" ", args);
            if (cmd.startsWith("run -d")) return ok("keep-id");
            if (cmd.contains("{{.State.Status}}")) return ok("exited");
            if (cmd.contains("{{.State.ExitCode}}")) return ok("0");
            if (cmd.contains("{{.State.OOMKilled}}")) return ok("false");
            if (cmd.contains("StartedAt")) return ok("started|finished");
            if (cmd.startsWith("logs ")) return ok("hello output");
            if (cmd.startsWith("rm -f ")) return err("Error response from daemon: access denied");
            if (cmd.contains("{{.Id}}")) return ok("keep-id");
            throw new AssertionError("unexpected command: " + cmd);
        };

        RunOutcome outcome = new SandboxRunner(tempDir, fake).run(sample());

        assertEquals("OK", outcome.result(), "cleanup failure must not alter execution result");
        assertEquals(0, outcome.exitCode());
        assertFalse(outcome.oomKilled());
        assertTrue(outcome.output().contains("hello output"));
        assertTrue(outcome.output().contains("HOST ERRORS:"));
        assertFalse(outcome.outputTruncated(),
                "host/cleanup errors must not fake an output-limit hit");
        assertTrue(outcome.cleanupError().contains("docker rm failed"), outcome.cleanupError());
        assertTrue(outcome.cleanupError().contains("still exists"), outcome.cleanupError());
    }

    @Test
    void cleanupExceptionDoesNotHideOriginalResult() {
        CommandRunner fake = (args, timeout) -> {
            String cmd = String.join(" ", args);
            if (cmd.startsWith("run -d")) return ok("exception-id");
            if (cmd.contains("{{.State.Status}}")) return ok("exited");
            if (cmd.contains("{{.State.ExitCode}}")) return ok("0");
            if (cmd.contains("{{.State.OOMKilled}}")) return ok("false");
            if (cmd.contains("StartedAt")) return ok("started|finished");
            if (cmd.startsWith("logs ")) return ok("original output");
            if (cmd.startsWith("rm -f ")) throw new IllegalStateException("cleanup crashed");
            throw new AssertionError("unexpected command: " + cmd);
        };

        RunOutcome outcome = new SandboxRunner(tempDir, fake).run(sample());

        assertEquals("OK", outcome.result());
        assertTrue(outcome.output().contains("original output"));
        assertTrue(outcome.cleanupError().contains("docker cleanup failed"), outcome.cleanupError());
    }

    @Test
    void cleanupStillAttemptedWhenExecutionThrows() {
        AtomicBoolean removeCalled = new AtomicBoolean(false);
        CommandRunner fake = (args, timeout) -> {
            String cmd = String.join(" ", args);
            if (cmd.startsWith("run -d")) return ok("boom-id");
            if (cmd.contains("{{.State.Status}}")) return ok("exited");
            if (cmd.startsWith("logs ")) throw new IllegalStateException("unexpected CLI failure");
            if (cmd.startsWith("rm -f ")) {
                removeCalled.set(true);
                return ok("boom-id");
            }
            if (cmd.contains("{{.Id}}")) {
                return removeCalled.get() ? err("No such object") : ok("boom-id");
            }
            return ok("");
        };

        IllegalStateException thrown = assertThrows(
                IllegalStateException.class, () -> new SandboxRunner(tempDir, fake).run(sample()));
        assertEquals("unexpected CLI failure", thrown.getMessage());
        assertTrue(removeCalled.get(), "cleanup must run even when execution throws");
    }

    @Test
    void lateDaemonCreationAfterFailedDockerRunIsStillCleanedUp() {
        AtomicInteger rmCalls = new AtomicInteger();
        AtomicBoolean created = new AtomicBoolean(false);
        AtomicBoolean removed = new AtomicBoolean(false);
        AtomicInteger inspectIdCalls = new AtomicInteger();
        CommandRunner fake = (args, timeout) -> {
            String cmd = String.join(" ", args);
            if (cmd.startsWith("run -d")) {
                return new DockerCli.CmdResult(
                        1, "", "docker: simulated CLI failure while daemon creates container",
                        true, true, 0);
            }
            if (cmd.startsWith("rm -f ")) {
                rmCalls.incrementAndGet();
                if (created.get()) {
                    removed.set(true);
                    return ok("late-id");
                }
                return err("Error: No such container: codeaddict-worker-hello-1");
            }
            if (cmd.contains("{{.Id}}")) {
                if (inspectIdCalls.incrementAndGet() == 4) {
                    created.set(true);
                }
                return created.get() && !removed.get()
                        ? ok("late-id")
                        : err("Error: No such object: codeaddict-worker-hello-1");
            }
            throw new AssertionError("unexpected command: " + cmd);
        };

        RunOutcome outcome = new SandboxRunner(tempDir, fake).run(sample());

        assertEquals("SYSTEM_ERROR", outcome.result());
        assertEquals("", outcome.cleanupError(), "late-created container must be removed cleanly");
        assertTrue(outcome.output().contains("docker run failed"));
        assertFalse(outcome.output().contains("CLEANUP ERRORS"));
        assertTrue(created.get());
        assertTrue(removed.get());
        assertTrue(rmCalls.get() >= 2);
    }

    @Test
    void cleanupFailureOnDockerRunFailureIsReported() {
        CommandRunner fake = (args, timeout) -> {
            String cmd = String.join(" ", args);
            if (cmd.startsWith("run -d")) return err("docker: pull failed");
            if (cmd.startsWith("rm -f ")) return err("cannot connect to daemon");
            if (cmd.contains("{{.Id}}")) return err("cannot connect to daemon");
            throw new AssertionError("unexpected command: " + cmd);
        };

        RunOutcome outcome = new SandboxRunner(tempDir, fake).run(sample());

        assertEquals("SYSTEM_ERROR", outcome.result());
        assertTrue(outcome.cleanupError().contains("docker rm failed"), outcome.cleanupError());
        assertTrue(outcome.output().contains("docker run failed"));
        assertTrue(outcome.output().contains("CLEANUP ERRORS"));
    }

    private static Sample sample() {
        return new Sample("hello", "Hello world", "print('hi')");
    }

    private static DockerCli.CmdResult ok(String stdout) {
        return new DockerCli.CmdResult(0, stdout, "", false, false, 0);
    }

    private static DockerCli.CmdResult err(String stderr) {
        return new DockerCli.CmdResult(1, "", stderr, false, false, 0);
    }
}
