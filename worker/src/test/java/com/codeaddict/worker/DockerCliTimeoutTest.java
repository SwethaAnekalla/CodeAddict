package com.codeaddict.worker;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies that DockerCli.runCommand() honours its timeout: a sleeper helper
 * process is started (it writes its own OS PID to a temp file), runCommand()
 * is called with a 2-second timeout, and afterwards the test asserts the PID
 * is no longer alive.
 *
 * <p>SEPARATE_THREAD keeps surefire moving if anything blocks; @AfterEach
 * kills survivors regardless of test outcome.
 */
class DockerCliTimeoutTest {

    private volatile long helperPid = -1;

    @TempDir
    Path tempDir;

    @Test
    @Timeout(value = 15, threadMode = ThreadMode.SEPARATE_THREAD)
    void runCommandTimeoutKillsChildProcess() throws Exception {
        String classpath = System.getProperty("java.class.path");
        String javaBin = ProcessHandle.current().info().command().orElse("java");
        Path pidFile = tempDir.resolve("sleeper.pid");

        List<String> cmd = List.of(javaBin, "-cp", classpath,
                "com.codeaddict.worker.testsupport.SleepMain",
                pidFile.toAbsolutePath().toString());

        // runCommand starts SleepMain internally; SleepMain writes its PID to
        // pidFile before sleeping, so the file will exist when runCommand returns.
        DockerCli.CmdResult result = DockerCli.runCommand(cmd, Duration.ofSeconds(2), 64 * 1024);

        assertTrue(result.timedOut(), "runCommand must report timedOut=true");
        assertTrue(Files.exists(pidFile) && Files.size(pidFile) > 0,
                "SleepMain must have written its PID file before the timeout fired");

        helperPid = Long.parseLong(Files.readString(pidFile).trim());

        // Allow a moment for the OS to reap the killed process.
        Thread.sleep(500);

        boolean pidDead = ProcessHandle.of(helperPid)
                .map(p -> !p.isAlive()).orElse(true);
        assertTrue(pidDead,
                "sleeper PID " + helperPid + " must not be alive after runCommand timeout");
    }

    @AfterEach
    void killSurvivors() {
        if (helperPid > 0) {
            ProcessHandle.of(helperPid).ifPresent(ProcessHandle::destroyForcibly);
        }
        long self = ProcessHandle.current().pid();
        ProcessHandle.allProcesses()
                .filter(p -> p.pid() != self)
                .filter(p -> p.info().commandLine()
                        .map(cl -> cl.contains("testsupport.SleepMain"))
                        .orElse(false))
                .forEach(ProcessHandle::destroyForcibly);
    }
}
