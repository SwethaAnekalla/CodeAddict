package com.codeaddict.worker;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests SandboxRunner.awaitCompletion() with a fake CommandRunner and an
 * injectable Clock so no real Docker or wall-clock drift is involved.
 *
 * <ul>
 *   <li>Finished in time, slow inspect → not TIMEOUT</li>
 *   <li>Still running at deadline → TIMEOUT</li>
 *   <li>Final state unreadable → TIMEOUT with error</li>
 *   <li>Runtime &lt; 5 s but FinishedAt is after the deadline Instant
 *       → must be TIMEOUT (regression for clock-based deadline check)</li>
 *   <li>FinishedAt is just before the deadline Instant → must keep real result</li>
 * </ul>
 */
class AwaitCompletionTest {

    private static final Duration SAMPLE_LIMIT = Duration.ofSeconds(5);
    private static final Duration SLACK = Duration.ofSeconds(4);

    // A fixed "now" that every injected Clock returns, so test behaviour is
    // deterministic regardless of real wall-clock time.
    private static final Instant FIXED_NOW = Instant.parse("2026-01-01T12:00:00Z");
    private static final Instant FIXED_DEADLINE = FIXED_NOW.plus(SAMPLE_LIMIT);

    @TempDir
    Path tempDir;

    // -----------------------------------------------------------------------
    // Existing cases
    // -----------------------------------------------------------------------

    /**
     * Container exits at t≈0 but every inspect takes ~1 s. Must not be TIMEOUT
     * because the final state check sees FinishedAt before the deadline.
     */
    @Test
    @Timeout(value = 15, threadMode = ThreadMode.SEPARATE_THREAD)
    void finishedInTimeButInspectWasSlow_notTimeout() throws Exception {
        Instant startedAt = FIXED_NOW.minusSeconds(2);
        Instant finishedAt = FIXED_NOW.plusSeconds(1);  // well before the 5s deadline

        CommandRunner fake = (args, timeout) -> {
            String cmd = String.join(" ", args);
            if (cmd.contains("StartedAt")) {
                return ok("exited|" + startedAt + "|" + finishedAt);
            }
            SandboxRunner.sleepQuietly(1_000);
            return ok("running");
        };

        SandboxRunner runner = new SandboxRunner(tempDir, fake, fixedClock());
        StringBuilder hostErrors = new StringBuilder();

        long before = System.nanoTime();
        boolean timedOut = runner.awaitCompletion("test-container", hostErrors);
        long elapsedMs = Duration.ofNanos(System.nanoTime() - before).toMillis();

        assertFalse(timedOut,
                "container finished before deadline; must not be TIMEOUT. hostErrors: " + hostErrors);
        assertTrue(hostErrors.isEmpty(), "unexpected host errors: " + hostErrors);
        assertTrue(elapsedMs < SAMPLE_LIMIT.toMillis() + SLACK.toMillis(),
                "took too long: " + elapsedMs + " ms");
    }

    @Test
    @Timeout(value = 15, threadMode = ThreadMode.SEPARATE_THREAD)
    void stillRunningAtDeadline_timeout() {
        AtomicInteger killCalls = new AtomicInteger();
        CommandRunner fake = (args, timeout) -> {
            String cmd = String.join(" ", args);
            if (cmd.contains("StartedAt")) return ok("running||");
            if (cmd.contains("kill")) { killCalls.incrementAndGet(); return ok(""); }
            return ok("running");
        };

        SandboxRunner runner = new SandboxRunner(tempDir, fake, fixedClock());
        StringBuilder hostErrors = new StringBuilder();

        long before = System.nanoTime();
        boolean timedOut = runner.awaitCompletion("test-container", hostErrors);
        long elapsedMs = Duration.ofNanos(System.nanoTime() - before).toMillis();

        assertTrue(timedOut, "container still running; must be TIMEOUT");
        assertTrue(killCalls.get() >= 1, "docker kill must have been called");
        assertTrue(elapsedMs < SAMPLE_LIMIT.toMillis() + SLACK.toMillis(),
                "took too long: " + elapsedMs + " ms");
    }

    @Test
    @Timeout(value = 15, threadMode = ThreadMode.SEPARATE_THREAD)
    void finalStateUnreadable_timeoutWithError() {
        AtomicInteger killCalls = new AtomicInteger();
        CommandRunner fake = (args, timeout) -> {
            String cmd = String.join(" ", args);
            if (cmd.contains("StartedAt")) return error("inspect failed: daemon unreachable");
            if (cmd.contains("kill")) { killCalls.incrementAndGet(); return ok(""); }
            return ok("running");
        };

        SandboxRunner runner = new SandboxRunner(tempDir, fake, fixedClock());
        StringBuilder hostErrors = new StringBuilder();

        boolean timedOut = runner.awaitCompletion("test-container", hostErrors);

        assertTrue(timedOut, "unreadable final state must result in TIMEOUT");
        assertTrue(killCalls.get() >= 1, "docker kill must have been called");
        assertTrue(hostErrors.toString().contains("final state check failed"),
                "host error must mention 'final state check failed'; got: " + hostErrors);
    }

    // -----------------------------------------------------------------------
    // New regression cases: wall-clock deadline, not duration-from-start
    // -----------------------------------------------------------------------

    /**
     * Runtime is only 3 s (well under the 5 s limit), but FinishedAt is 100 ms
     * <em>after</em> the deadline Instant. The old code (which compares
     * FinishedAt − StartedAt against SAMPLE_TIME_LIMIT) would return false
     * (keep real result). The correct code must return true (TIMEOUT) because
     * the container missed the wall-clock deadline.
     *
     * <p>This test is expected to FAIL against the old SandboxRunner (which
     * uses duration-from-start) and PASS after the fix.
     */
    @Test
    @Timeout(value = 15, threadMode = ThreadMode.SEPARATE_THREAD)
    void finishedAfterDeadlineInstant_mustBeTimeout() {
        // StartedAt is 4 s before the deadline, FinishedAt is 1 s before the
        // deadline, so duration = 3 s < 5 s but FinishedAt is still before it…
        // Wait — we need FinishedAt AFTER the deadline to prove the regression:
        // StartedAt = deadline − 4 s, FinishedAt = deadline + 100 ms (3 s runtime but past deadline)
        Instant startedAt = FIXED_DEADLINE.minusSeconds(4);
        Instant finishedAt = FIXED_DEADLINE.plusMillis(100);  // 3 s runtime, BUT after deadline

        AtomicInteger killCalls = new AtomicInteger();
        CommandRunner fake = (args, timeout) -> {
            String cmd = String.join(" ", args);
            if (cmd.contains("StartedAt")) {
                return ok("exited|" + startedAt + "|" + finishedAt);
            }
            if (cmd.contains("kill")) { killCalls.incrementAndGet(); return ok(""); }
            return ok("running");
        };

        SandboxRunner runner = new SandboxRunner(tempDir, fake, fixedClock());
        StringBuilder hostErrors = new StringBuilder();

        boolean timedOut = runner.awaitCompletion("test-container", hostErrors);

        assertTrue(timedOut,
                "FinishedAt is after the deadline Instant; must be TIMEOUT even though runtime < 5 s");
        assertTrue(killCalls.get() >= 1, "docker kill must have been called");
    }

    /**
     * FinishedAt is 100 ms before the deadline Instant → real result, not TIMEOUT.
     */
    @Test
    @Timeout(value = 15, threadMode = ThreadMode.SEPARATE_THREAD)
    void finishedJustBeforeDeadlineInstant_notTimeout() {
        Instant startedAt = FIXED_DEADLINE.minusSeconds(4);
        Instant finishedAt = FIXED_DEADLINE.minusMillis(100);  // just before deadline

        CommandRunner fake = (args, timeout) -> {
            String cmd = String.join(" ", args);
            if (cmd.contains("StartedAt")) {
                return ok("exited|" + startedAt + "|" + finishedAt);
            }
            return ok("running");
        };

        SandboxRunner runner = new SandboxRunner(tempDir, fake, fixedClock());
        StringBuilder hostErrors = new StringBuilder();

        boolean timedOut = runner.awaitCompletion("test-container", hostErrors);

        assertFalse(timedOut,
                "FinishedAt is before the deadline Instant; must keep real result");
        assertTrue(hostErrors.isEmpty(), "unexpected host errors: " + hostErrors);
    }

    /**
     * Docker zero date (0001-01-01T00:00:00Z) for FinishedAt means the
     * container has not actually finished. Must be treated as TIMEOUT.
     */
    @Test
    @Timeout(value = 15, threadMode = ThreadMode.SEPARATE_THREAD)
    void zeroFinishedAt_treatedAsNotFinished() {
        Instant startedAt = FIXED_DEADLINE.minusSeconds(3);
        String finishedAt = "0001-01-01T00:00:00Z"; // Docker sentinel

        AtomicInteger killCalls = new AtomicInteger();
        CommandRunner fake = (args, timeout) -> {
            String cmd = String.join(" ", args);
            if (cmd.contains("StartedAt")) {
                return ok("exited|" + startedAt + "|" + finishedAt);
            }
            if (cmd.contains("kill")) { killCalls.incrementAndGet(); return ok(""); }
            return ok("running");
        };

        SandboxRunner runner = new SandboxRunner(tempDir, fake, fixedClock());
        StringBuilder hostErrors = new StringBuilder();

        boolean timedOut = runner.awaitCompletion("test-container", hostErrors);

        assertTrue(timedOut, "zero FinishedAt must be treated as not finished → TIMEOUT");
        assertTrue(killCalls.get() >= 1, "docker kill must have been called");
    }

    // -----------------------------------------------------------------------
    // helpers
    // -----------------------------------------------------------------------

    /** Fixed clock anchored at FIXED_NOW so awaitCompletion's deadline is FIXED_DEADLINE. */
    private static Clock fixedClock() {
        return Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
    }

    private static DockerCli.CmdResult ok(String stdout) {
        return new DockerCli.CmdResult(0, stdout, "", false, false, 0);
    }

    private static DockerCli.CmdResult error(String stderr) {
        return new DockerCli.CmdResult(1, "", stderr, false, false, 0);
    }
}
