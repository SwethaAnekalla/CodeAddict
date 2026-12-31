package com.codeaddict.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;

/**
 * Regression test for PR review: docker CLI commands must drain stdout and
 * stderr concurrently. FloodMain floods stderr (>1 MB) before writing any
 * stdout, so a sequential stdout-first reader blocks forever on the full
 * stderr pipe. SEPARATE_THREAD keeps the surefire run moving even if the
 * production read blocks, and the @AfterEach kills any lingering FloodMain
 * java process so nothing leaks between runs.
 */
class WorkerCliDrainTest {

    private static final long CAP_BYTES = 64L * 1024;

    @Test
    @Timeout(value = 20, threadMode = ThreadMode.SEPARATE_THREAD)
    void drainsConcurrentStdoutAndStderrWithoutDeadlock() {
        String classpath = System.getProperty("java.class.path");
        String javaBin = ProcessHandle.current().info().command().orElse("java");
        List<String> cmd = List.of(javaBin, "-cp", classpath,
                "com.codeaddict.worker.testsupport.FloodMain");

        DockerCli.CmdResult result = DockerCli.runCommand(cmd, Duration.ofSeconds(15), CAP_BYTES);

        assertEquals(0, result.exitCode(), "flood helper must exit 0; stderr tail: "
                + tail(result.stderr()) + " stdout tail: " + tail(result.stdout()));
        assertTrue(result.stdout().contains("STDOUT-DONE"),
                "stdout marker must be captured; got: " + tail(result.stdout()));
        assertTrue(result.stderr().length() > 0, "some stderr should have been captured");
        assertTrue(result.truncated(), "the 2 MB stderr flood must be reported as truncated");
        assertTrue(result.drainedBytes() >= CAP_BYTES,
                "draining must continue past the cap; drained=" + result.drainedBytes());
    }

    @Test
    @Timeout(value = 20, threadMode = ThreadMode.SEPARATE_THREAD)
    void stdoutOnlyFloodKeepsNearlyFullCap() {
        String classpath = System.getProperty("java.class.path");
        String javaBin = ProcessHandle.current().info().command().orElse("java");
        List<String> cmd = List.of(javaBin, "-cp", classpath,
                "com.codeaddict.worker.testsupport.StdoutFloodMain");

        DockerCli.CmdResult result = DockerCli.runCommand(cmd, Duration.ofSeconds(15), CAP_BYTES);

        assertEquals(0, result.exitCode(), "stdout flood helper must exit 0; stderr tail: "
                + tail(result.stderr()));
        assertTrue(result.stdout().contains("STDOUT-LAST") || result.truncated(),
                "flooded stdout is truncated, so the marker may legitimately be discarded; "
                        + "kept bytes: " + result.stdout().getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        assertTrue(result.truncated(), "the 2 MB stdout flood must be reported as truncated");
        int kept = result.stdout().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        System.out.println("stdout-only flood kept bytes: " + kept
                + " (cap " + CAP_BYTES + "), drained " + result.drainedBytes());
        assertTrue(kept <= CAP_BYTES, "kept stdout must not exceed the cap; kept=" + kept);
        assertTrue(kept >= CAP_BYTES - 1024,
                "single-stream flood must keep nearly the whole cap, not a half split; kept=" + kept);
        assertTrue(result.drainedBytes() >= CAP_BYTES,
                "draining must continue past the cap; drained=" + result.drainedBytes());
    }

    @Test
    @Timeout(value = 20, threadMode = ThreadMode.SEPARATE_THREAD)
    void stderrTailSurvivesStdoutFlood() {
        String classpath = System.getProperty("java.class.path");
        String javaBin = ProcessHandle.current().info().command().orElse("java");
        List<String> cmd = List.of(javaBin, "-cp", classpath,
                "com.codeaddict.worker.testsupport.StdoutFloodThenStderrMain");

        DockerCli.CmdResult result = DockerCli.runCommand(cmd, Duration.ofSeconds(15), CAP_BYTES);

        assertEquals(0, result.exitCode(), "helper must exit 0; stderr tail: " + tail(result.stderr()));
        assertTrue(result.stdoutTruncated(), "stdout flood past the cap must be flagged per stream");
        assertTrue(result.stderrTail().contains("LATE-STDERR-MARKER")
                        || result.stderr().contains("LATE-STDERR-MARKER"),
                "the end of stderr (late exception report) must survive a stdout flood;"
                        + " tail was: " + tail(result.stderrTail()));
        assertTrue(result.stderrTail().contains("java.lang.ArithmeticException"),
                "stderr tail must keep the exception line: " + tail(result.stderrTail()));
    }

    private static String tail(String text) {
        if (text == null || text.isBlank()) {
            return "<empty>";
        }
        int from = Math.max(0, text.length() - 400);
        return text.substring(from).replace('\n', ' ');
    }

    @AfterEach
    void killLingeringFloodHelpers() {
        long self = ProcessHandle.current().pid();
        ProcessHandle.allProcesses()
                .filter(p -> p.pid() != self)
                .filter(p -> p.info().commandLine()
                        .map(cmdLine -> cmdLine.contains("com.codeaddict.worker.testsupport."))
                        .orElse(false))
                .forEach(p -> p.destroyForcibly());
    }
}
