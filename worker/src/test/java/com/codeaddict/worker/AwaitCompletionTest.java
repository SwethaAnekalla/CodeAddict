package com.codeaddict.worker;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests SandboxRunner.awaitCompletion() with a fake CommandRunner so no real
 * Docker is involved. Covers two cases:
 *
 * <ol>
 *   <li>Container finishes within the 5-second limit but every inspect takes
 *       ~1 s — slow inspects must not cause a false TIMEOUT.</li>
 *   <li>Container is still running at the deadline — must report TIMEOUT
 *       without pushing past the deadline plus a small slack.</li>
 * </ol>
 */
class AwaitCompletionTest {

    private static final Duration SAMPLE_LIMIT = Duration.ofSeconds(5);
    /** Maximum extra wall-clock time we tolerate beyond the sample limit. */
    private static final Duration SLACK = Duration.ofSeconds(4);

    @TempDir
    Path tempDir;

    /**
     * The container exits at t≈0 but every inspect call takes 1 s (simulated by
     * sleeping in the fake runner). awaitCompletion must return false (not
     * TIMEOUT) because the final state check sees the container exited within
     * the limit.
     */
    @Test
    @Timeout(value = 15, threadMode = ThreadMode.SEPARATE_THREAD)
    void finishedInTimeButInspectWasSlow_notTimeout() throws Exception {
        // The container "started" a moment ago and "finished" 1 s later — well within limit.
        Instant startedAt = Instant.now().minusSeconds(2);
        Instant finishedAt = startedAt.plusSeconds(1);

        AtomicInteger calls = new AtomicInteger();
        CommandRunner fake = (args, timeout) -> {
            calls.incrementAndGet();
            String cmd = String.join(" ", args);
            if (cmd.contains("StartedAt")) {
                // Final state check: report exited within the limit.
                String body = "exited|" + startedAt + "|" + finishedAt;
                return ok(body);
            }
            // All status polls: sleep 1 s (slow daemon) then say "running"
            // so the loop always sees "still running" until the deadline.
            SandboxRunner.sleepQuietly(1_000);
            return ok("running");
        };

        SandboxRunner runner = new SandboxRunner(tempDir, fake);
        StringBuilder hostErrors = new StringBuilder();

        long before = System.nanoTime();
        boolean timedOut = runner.awaitCompletion("test-container", hostErrors);
        long elapsedMs = Duration.ofNanos(System.nanoTime() - before).toMillis();

        assertFalse(timedOut,
                "container finished within the limit; must not be TIMEOUT. hostErrors: " + hostErrors);
        assertTrue(hostErrors.isEmpty(), "unexpected host errors: " + hostErrors);
        assertTrue(elapsedMs < (SAMPLE_LIMIT.toMillis() + SLACK.toMillis()),
                "awaitCompletion took too long: " + elapsedMs + " ms");
    }

    /**
     * The container is still running when the deadline passes. The final state
     * check confirms it, docker kill is issued, and awaitCompletion must return
     * true (TIMEOUT) without exceeding the sample limit plus slack.
     */
    @Test
    @Timeout(value = 15, threadMode = ThreadMode.SEPARATE_THREAD)
    void stillRunningAtDeadline_timeout() {
        AtomicInteger killCalls = new AtomicInteger();
        CommandRunner fake = (args, timeout) -> {
            String cmd = String.join(" ", args);
            if (cmd.contains("StartedAt")) {
                // Final state check: container is still running.
                return ok("running||");
            }
            if (cmd.contains("kill")) {
                killCalls.incrementAndGet();
                return ok("");
            }
            // Status polls: always "running"
            return ok("running");
        };

        SandboxRunner runner = new SandboxRunner(tempDir, fake);
        StringBuilder hostErrors = new StringBuilder();

        long before = System.nanoTime();
        boolean timedOut = runner.awaitCompletion("test-container", hostErrors);
        long elapsedMs = Duration.ofNanos(System.nanoTime() - before).toMillis();

        assertTrue(timedOut, "container was still running; must be TIMEOUT");
        assertTrue(killCalls.get() >= 1, "docker kill must have been called");
        assertTrue(elapsedMs < (SAMPLE_LIMIT.toMillis() + SLACK.toMillis()),
                "awaitCompletion took too long: " + elapsedMs + " ms");
    }

    /**
     * Final state cannot be read (inspect error). Must kill and report TIMEOUT;
     * the error detail must appear in hostErrors.
     */
    @Test
    @Timeout(value = 15, threadMode = ThreadMode.SEPARATE_THREAD)
    void finalStateUnreadable_timeoutWithError() {
        AtomicInteger killCalls = new AtomicInteger();
        CommandRunner fake = (args, timeout) -> {
            String cmd = String.join(" ", args);
            if (cmd.contains("StartedAt")) {
                return error("inspect failed: daemon unreachable");
            }
            if (cmd.contains("kill")) {
                killCalls.incrementAndGet();
                return ok("");
            }
            return ok("running");
        };

        SandboxRunner runner = new SandboxRunner(tempDir, fake);
        StringBuilder hostErrors = new StringBuilder();

        boolean timedOut = runner.awaitCompletion("test-container", hostErrors);

        assertTrue(timedOut, "unreadable final state must result in TIMEOUT");
        assertTrue(killCalls.get() >= 1, "docker kill must have been called");
        assertTrue(hostErrors.toString().contains("final state check failed"),
                "host error must mention 'final state check failed'; got: " + hostErrors);
    }

    // --- helpers -------------------------------------------------------

    private static DockerCli.CmdResult ok(String stdout) {
        return new DockerCli.CmdResult(0, stdout, "", false, false, 0);
    }

    private static DockerCli.CmdResult error(String stderr) {
        return new DockerCli.CmdResult(1, "", stderr, false, false, 0);
    }
}
