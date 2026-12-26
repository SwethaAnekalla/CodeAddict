package com.codeaddict.worker.testsupport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Writes its own OS PID to the file named by the first argument, then sleeps
 * for 60 seconds. Used by DockerCliTimeoutTest to verify that runCommand()'s
 * timeout actually kills the helper process.
 */
public final class SleepMain {

    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length < 1) {
            System.err.println("usage: SleepMain <pid-file-path>");
            System.exit(1);
        }
        Path pidFile = Path.of(args[0]);
        Files.writeString(pidFile, String.valueOf(ProcessHandle.current().pid()));
        Thread.sleep(60_000);
    }

    private SleepMain() {
    }
}
