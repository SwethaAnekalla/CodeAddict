package com.codeaddict.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Java pipeline tests with a fake CommandRunner: two containers per sample
 * (compile then run), compile/run argument shape, mount permissions, result
 * classification, compiler-output sanitisation, and per-job folder deletion.
 */
class JavaExecutionTest {

    @TempDir
    Path sandboxRoot;

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static Sample javaSample() {
        return new Sample("java-hello", "Java hello", Language.JAVA,
                "public class Main { public static void main(String[] a) {} }");
    }

    private static DockerCli.CmdResult ok(String stdout) {
        return new DockerCli.CmdResult(0, stdout, "", false, false, 0);
    }

    private static DockerCli.CmdResult err(String stderr) {
        return new DockerCli.CmdResult(1, "", stderr, false, false, 0);
    }

    /**
     * Fake docker daemon for the Java two-phase pipeline. Recognises the
     * compile container ("compile-id") and run container ("run-id") by the
     * command text, tracks which run -d commands were issued, and lets each
     * test decide exit codes, OOM state, and logs text.
     */
    private class FakeDocker implements CommandRunner {
        final List<String> runCommands = new ArrayList<>();
        final List<String> allCommands = new ArrayList<>();
        String compileExit = "0";
        String runExit = "0";
        String oomKilled = "false";
        String logsText = "";
        boolean logsTruncated = false;
        boolean compileStatusRunning = false; // compile never exits → 10 s limit
        boolean runStatusRunning = false;      // run never exits → 2 s limit
        boolean compileDockerRunFails = false;
        boolean createClassFile = true;

        @Override
        public DockerCli.CmdResult run(List<String> args, java.time.Duration timeout) {
            String cmd = String.join(" ", args);
            allCommands.add(cmd);
            if (cmd.startsWith("run -d")) {
                runCommands.add(cmd);
                boolean compilePhase = cmd.contains("javac");
                if ((compilePhase && compileDockerRunFails)) {
                    return err("docker: simulated compile-run failure");
                }
                return ok(compilePhase ? "compile-id" : "run-id");
            }
            boolean compileTarget = cmd.contains("compile-id");
            boolean runTarget = cmd.contains("run-id");
            if (cmd.contains("{{.State.Status}}")) {
                if (compileTarget) {
                    return ok(compileStatusRunning ? "running" : "exited");
                }
                if (runTarget) {
                    return ok(runStatusRunning ? "running" : "exited");
                }
                return ok("exited");
            }
            if (cmd.contains("StartedAt")) {
                return ok("|");
            }
            if (cmd.contains("{{.State.ExitCode}}")) {
                return ok(compileTarget ? compileExit : runTarget ? runExit : "0");
            }
            if (cmd.contains("{{.State.OOMKilled}}")) {
                return ok(compileTarget || runTarget ? oomKilled : "false");
            }
            if (cmd.startsWith("logs ")) {
                if (createClassFile) {
                    writeCompiledClassMarker();
                }
                long drained = logsText.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                return new DockerCli.CmdResult(0, logsText, "", false, logsTruncated, drained);
            }
            if (cmd.startsWith("rm -f ")) {
                return ok("removed");
            }
            if (cmd.contains("{{.Id}}")) {
                return err("Error: No such object: " + cmd.substring(cmd.lastIndexOf(' ') + 1));
            }
            if (cmd.startsWith("kill ")) {
                return ok("");
            }
            return ok("");
        }

        /** Simulates javac having written the class file into the job folder. */
        void writeCompiledClassMarker() {
            try (Stream<Path> walk = Files.walk(sandboxRoot)) {
                walk.filter(p -> p.getFileName().toString().equals("Main.java"))
                        .map(p -> p.getParent().getParent().resolve("classes"))
                        .forEach(classesDir -> {
                            try {
                                Files.createDirectories(classesDir);
                                Files.writeString(classesDir.resolve("Main.class"), "compiled");
                            } catch (IOException ignored) {
                                // best effort; missing marker is itself a tested case
                            }
                        });
            } catch (IOException ignored) {
                // best effort
            }
        }
    }

    private static List<String> compileCommand(FakeDocker fake) {
        return fake.runCommands.stream().filter(c -> c.contains("javac")).toList();
    }

    private static List<String> runCommand(FakeDocker fake) {
        return fake.runCommands.stream().filter(c -> c.contains("-XX:+UseSerialGC")).toList();
    }

    // ------------------------------------------------------------------
    // argument shape: containers, mounts, JVM flags, limits
    // ------------------------------------------------------------------

    @Test
    void javaRunsCompileThenRunWithExpectedContainerArgs() {
        FakeDocker fake = new FakeDocker();
        RunOutcome outcome = new SandboxRunner(sandboxRoot, fake).run(javaSample());

        assertEquals(SandboxRunner.OK, outcome.result());
        assertEquals(2, fake.runCommands.size(), "compile and run containers must both start");
        List<String> compile = compileCommand(fake);
        List<String> run = runCommand(fake);
        assertEquals(1, compile.size(), "exactly one compile container");
        assertEquals(1, run.size(), "exactly one run container");

        assertTrue(compile.get(0).contains("eclipse-temurin:21-jdk"), compile.get(0));
        assertTrue(compile.get(0).contains("javac -d /work/classes /work/code/Main.java"), compile.get(0));
        assertTrue(compile.get(0).contains(":/work:rw"),
                "compile container is the only phase with a writable mount: " + compile.get(0));
        assertTrue(compile.get(0).contains("--read-only"));
        assertTrue(compile.get(0).contains("--user 10001:10001"));
        assertTrue(compile.get(0).contains("--memory 256m"));
        assertTrue(compile.get(0).contains("--memory-swap 256m"));

        assertTrue(run.get(0).contains("java -Xmx192m -XX:+UseSerialGC -cp /work Main"), run.get(0));
        assertTrue(run.get(0).contains(":/work:ro"),
                "run container must see the classes folder read-only: " + run.get(0));
        assertFalse(run.get(0).contains(":/work:rw"),
                "run container must not mount the job folder writable: " + run.get(0));
        assertTrue(run.get(0).contains("--read-only"));
        assertTrue(run.get(0).contains("--network none"));
        assertTrue(run.get(0).contains("--cap-drop ALL"));

        assertTrue(outcome.compileMs() >= 0);
        assertTrue(outcome.runMs() >= 0);
        assertEquals(Language.JAVA, outcome.language());
        assertNull(outcome.exceptionClass());
        assertNull(outcome.startedAt(), "blank probe values must surface as null");
        assertNull(outcome.finishedAt(), "blank probe values must surface as null");
        assertFalse(run.get(0).contains("/input.txt"),
                "samples without stdin must not mount or redirect an input file: " + run.get(0));
    }

    @Test
    void pythonKeepsSingleContainerAndOwnImage() {
        FakeDocker fake = new FakeDocker();
        Sample python = new Sample("hello", "Hello", "print('hi')");
        RunOutcome outcome = new SandboxRunner(sandboxRoot, fake).run(python);

        assertEquals(SandboxRunner.OK, outcome.result());
        assertEquals(1, fake.runCommands.size(), "python must keep exactly one container");
        assertTrue(fake.runCommands.get(0).contains("python:3.12-slim"));
        assertTrue(fake.runCommands.get(0).contains("python /code/main.py"));
        assertTrue(fake.runCommands.get(0).contains(":/code:ro"));
        assertEquals(Language.PYTHON, outcome.language());
        assertEquals(0, outcome.compileMs());
    }

    // ------------------------------------------------------------------
    // classification
    // ------------------------------------------------------------------

    @Test
    void compileErrorIsReportedWithSanitisedOutput() {
        FakeDocker fake = new FakeDocker();
        fake.compileExit = "1";
        fake.logsText = "/work/code/Main.java:4: error: ';' expected\n"
                + "        int answer = 42\n"
                + "                    ^\n"
                + "1 error";
        RunOutcome outcome = new SandboxRunner(sandboxRoot, fake).run(javaSample());

        assertEquals(SandboxRunner.COMPILE_ERROR, outcome.result());
        assertTrue(outcome.output().contains("Main.java:4:"), outcome.output());
        assertFalse(outcome.output().contains("/work"), "paths must be removed: " + outcome.output());
        assertEquals(0, runCommand(fake).size(),
                "no run container may start after a compile error");
        assertFalse(fake.allCommands.stream().anyMatch(c -> c.contains("-XX:+UseSerialGC")));
    }

    @Test
    void compileTimeoutIsSystemErrorNotCompileError() {
        FakeDocker fake = new FakeDocker();
        fake.compileStatusRunning = true;
        RunOutcome outcome = new SandboxRunner(sandboxRoot, fake).run(javaSample());

        assertEquals(SandboxRunner.SYSTEM_ERROR, outcome.result());
        assertTrue(outcome.output().contains("compile limit"),
                "compile timeout must be reported clearly: " + outcome.output());
        assertFalse(outcome.output().contains("error:"), outcome.output());
        assertEquals(0, runCommand(fake).size());
    }

    @Test
    void compileDockerRunFailureIsSystemError() {
        FakeDocker fake = new FakeDocker();
        fake.compileDockerRunFails = true;
        RunOutcome outcome = new SandboxRunner(sandboxRoot, fake).run(javaSample());

        assertEquals(SandboxRunner.SYSTEM_ERROR, outcome.result());
        assertTrue(outcome.output().contains("javac container"), outcome.output());
        assertTrue(outcome.output().contains("simulated compile-run failure"), outcome.output());
        assertEquals(1, fake.runCommands.size());
    }

    @Test
    void missingClassFileAfterSuccessfulCompileIsSystemError() {
        FakeDocker fake = new FakeDocker();
        fake.createClassFile = false; // javac "succeeds" but writes nothing
        RunOutcome outcome = new SandboxRunner(sandboxRoot, fake).run(javaSample());

        assertEquals(SandboxRunner.SYSTEM_ERROR, outcome.result());
        assertTrue(outcome.output().contains("could not write"), outcome.output());
        assertTrue(outcome.output().contains("10001:10001"), outcome.output());
        assertEquals(0, runCommand(fake).size(),
                "no run container may start when the class file is missing");
    }

    @Test
    void jvmOutOfMemoryIsMemoryLimitOnlyOnNonZeroExit() {
        String oomLine = "Exception in thread \"main\" java.lang.OutOfMemoryError: Java heap space\n"
                + "\tat Main.main(Main.java:7)";
        FakeDocker failed = new FakeDocker();
        failed.runExit = "1";
        failed.logsText = oomLine;
        RunOutcome failedOutcome = new SandboxRunner(sandboxRoot, failed).run(javaSample());
        assertEquals(SandboxRunner.MEMORY_LIMIT, failedOutcome.result());
        assertEquals("java.lang.OutOfMemoryError", failedOutcome.exceptionClass());

        // A program that merely prints the OOM text and exits normally is NOT memory-limited.
        FakeDocker printed = new FakeDocker();
        printed.runExit = "0";
        printed.logsText = "Exception in thread \"main\" java.lang.OutOfMemoryError: Java heap space\n";
        RunOutcome printedOutcome = new SandboxRunner(sandboxRoot, printed).run(javaSample());
        assertEquals(SandboxRunner.OK, printedOutcome.result(),
                "printed OOM text with exit 0 must not be MEMORY_LIMIT");
    }

    @Test
    void runtimeErrorReportsExceptionClass() {
        FakeDocker fake = new FakeDocker();
        fake.runExit = "1";
        fake.logsText = "about to divide by zero\n"
                + "Exception in thread \"main\" java.lang.ArithmeticException: / by zero\n"
                + "\tat Main.main(Main.java:5)";
        RunOutcome outcome = new SandboxRunner(sandboxRoot, fake).run(javaSample());

        assertEquals(SandboxRunner.RUNTIME_ERROR, outcome.result());
        assertEquals("java.lang.ArithmeticException", outcome.exceptionClass());
        assertTrue(outcome.output().contains("java.lang.ArithmeticException"));
    }

    @Test
    void outputLimitDetectedFromTruncationOnNormalExit() {
        FakeDocker fake = new FakeDocker();
        fake.runExit = "0";
        fake.logsTruncated = true; // drained past the 64 KB cap
        fake.logsText = "x".repeat(100);
        RunOutcome outcome = new SandboxRunner(sandboxRoot, fake).run(javaSample());

        assertEquals(SandboxRunner.OUTPUT_LIMIT, outcome.result());
        assertTrue(outcome.outputTruncated());
    }

    /**
     * Rotation regression: json-file rotation (max-size/max-file) can shrink
     * what a post-hoc `docker logs` returns below the 64 KB cap even though
     * the program wrote megabytes. The live follow (`docker logs -f` from
     * container start) must supply the output metrics, so classification may
     * not depend on the rotated-away residue.
     */
    @Test
    void outputLimitSurvivesLogRotationShrinkingStoredLogs() {
        FakeDocker fake = new FakeDocker() {
            @Override
            public DockerCli.CmdResult run(List<String> args, java.time.Duration timeout) {
                String cmd = String.join(" ", args);
                if (cmd.startsWith("logs -f ")) {
                    // The compile phase's live follow arrives first: satisfy
                    // the class-file marker here too, then report the run
                    // phase's real ~2 MB live-counted output.
                    writeCompiledClassMarker();
                    return new DockerCli.CmdResult(0, "y".repeat(60_000), "",
                            false, true, 2_000_000);
                }
                if (cmd.startsWith("logs ")) {
                    writeCompiledClassMarker(); // keep the compile phase happy
                    // Rotation left only ~50 KB stored: post-hoc logs look small.
                    return new DockerCli.CmdResult(0, "y".repeat(50_000), "",
                            false, false, 50_000);
                }
                return super.run(args, timeout);
            }
        };
        fake.runExit = "0";
        RunOutcome outcome = new SandboxRunner(sandboxRoot, fake).run(javaSample());

        assertEquals(SandboxRunner.OUTPUT_LIMIT, outcome.result(),
                "classification must come from live-counted output, not rotated stored logs");
        assertTrue(outcome.outputDrainedBytes() >= 2_000_000,
                "drained bytes must reflect the live count: " + outcome.outputDrainedBytes());
    }

    // ------------------------------------------------------------------
    // per-job folder lifecycle
    // ------------------------------------------------------------------

    @Test
    void jobFolderIsDeletedAfterEveryRun() throws Exception {
        FakeDocker fake = new FakeDocker();
        new SandboxRunner(sandboxRoot, fake).run(javaSample());

        try (Stream<Path> entries = Files.list(sandboxRoot)) {
            assertTrue(entries.findAny().isEmpty(),
                    "per-job folders must be deleted after the run");
        }
    }

    @Test
    void jobFolderIsDeletedEvenWhenExecutionThrows() throws Exception {
        CommandRunner fake = new FakeDocker() {
            @Override
            public DockerCli.CmdResult run(List<String> args, java.time.Duration timeout) {
                String cmd = String.join(" ", args);
                if (cmd.startsWith("logs ")) {
                    throw new IllegalStateException("unexpected CLI failure");
                }
                return super.run(args, timeout);
            }
        };
        try {
            new SandboxRunner(sandboxRoot, fake).run(javaSample());
        } catch (IllegalStateException expected) {
            assertEquals("unexpected CLI failure", expected.getMessage());
        }
        try (Stream<Path> entries = Files.list(sandboxRoot)) {
            assertTrue(entries.findAny().isEmpty(),
                    "per-job folder must be deleted in finally even after a crash");
        }
    }

    // ------------------------------------------------------------------
    // stdin delivery (read-only input file, fixed shell redirection)
    // ------------------------------------------------------------------

    @Test
    void javaStdinAddsReadOnlyInputMountAndFixedShellRedirection() {
        FakeDocker fake = new FakeDocker();
        Sample echo = new Sample("java-echo-stdin", "Java echo", Language.JAVA,
                "public class Main { public static void main(String[] a) {} }",
                Samples.STDIN_PAYLOAD);
        RunOutcome outcome = new SandboxRunner(sandboxRoot, fake).run(echo);

        assertEquals(SandboxRunner.OK, outcome.result());
        List<String> compile = compileCommand(fake);
        List<String> run = runCommand(fake);
        assertEquals(1, compile.size());
        assertEquals(1, run.size());
        assertTrue(compile.get(0).contains("javac -d /work/classes /work/code/Main.java"),
                "compile command must stay exactly as it is: " + compile.get(0));
        assertFalse(compile.get(0).contains("/input.txt"),
                "the compile container must never see the input file: " + compile.get(0));
        assertTrue(run.get(0).contains("sh -c exec java -Xmx192m -XX:+UseSerialGC -cp /work Main < /input.txt"),
                "run command must be the fixed worker-built line: " + run.get(0));
        assertTrue(run.get(0).contains(":/input.txt:ro"),
                "input must arrive as a read-only file mount: " + run.get(0));
        assertTrue(run.get(0).contains(":/work:ro"), run.get(0));
        assertFalse(run.get(0).contains(Samples.STDIN_PAYLOAD),
                "input bytes must never appear inside the shell command");
    }

    @Test
    void pythonStdinAddsReadOnlyInputMountAndFixedShellRedirection() {
        FakeDocker fake = new FakeDocker();
        Sample echo = new Sample("python-echo-stdin", "Python echo",
                "import sys\nsys.stdin.buffer.read()\n", Samples.STDIN_PAYLOAD);
        RunOutcome outcome = new SandboxRunner(sandboxRoot, fake).run(echo);

        assertEquals(SandboxRunner.OK, outcome.result());
        List<String> run = fake.runCommands;
        assertEquals(1, run.size());
        assertTrue(run.get(0).contains("sh -c exec python /code/main.py < /input.txt"),
                "python run command must be the fixed worker-built line: " + run.get(0));
        assertTrue(run.get(0).contains(":/input.txt:ro"), run.get(0));
        assertTrue(run.get(0).contains(":/code:ro"), run.get(0));
        assertFalse(run.get(0).contains(Samples.STDIN_PAYLOAD));
    }

    @Test
    void blankStdinBehavesLikeAbsentInput() {
        FakeDocker fake = new FakeDocker();
        Sample blank = new Sample("java-blank", "Blank stdin", Language.JAVA,
                "public class Main { public static void main(String[] a) {} }", "   ");
        RunOutcome outcome = new SandboxRunner(sandboxRoot, fake).run(blank);

        assertEquals(SandboxRunner.OK, outcome.result());
        List<String> run = runCommand(fake);
        assertEquals(1, run.size());
        assertFalse(run.get(0).contains("sh -c"), "no redirection without usable input: " + run.get(0));
        assertFalse(run.get(0).contains("/input.txt"), run.get(0));
        assertTrue(run.get(0).contains("java -Xmx192m -XX:+UseSerialGC -cp /work Main"),
                "plain argv run command must stay intact: " + run.get(0));
    }

    @Test
    void stdinOverOneMegabyteOfUtf8BytesIsSystemError() throws Exception {
        FakeDocker fake = new FakeDocker();
        // 600,000 'é' chars are 1,200,000 UTF-8 bytes: over the byte cap even
        // though the character count is below 1,048,576.
        Sample huge = new Sample("java-huge", "Huge stdin", Language.JAVA,
                "public class Main { public static void main(String[] a) {} }",
                "é".repeat(600_000));
        RunOutcome outcome = new SandboxRunner(sandboxRoot, fake).run(huge);

        assertEquals(SandboxRunner.SYSTEM_ERROR, outcome.result());
        assertTrue(outcome.output().contains("1 MB"), outcome.output());
        assertTrue(outcome.output().contains("1200000"), outcome.output());
        assertEquals(0, fake.runCommands.size(),
                "no container may start when stdin exceeds the byte cap");
        try (java.util.stream.Stream<Path> entries = Files.list(sandboxRoot)) {
            assertTrue(entries.findAny().isEmpty(), "job folder must be deleted");
        }
    }

    // ------------------------------------------------------------------
    // M-01: Java run-limit override, exact names, no real timing needed
    // ------------------------------------------------------------------

    @Test
    void javaRunLimitHonoursOverridesAndFallsBackOnInvalidValues() {
        assertEquals(500, SandboxRunner.javaRunTimeLimit("500", null).toMillis());
        assertEquals(5_000, SandboxRunner.javaRunTimeLimit("5000", "1").toMillis());
        assertEquals(2_500, SandboxRunner.javaRunTimeLimit(null, "2500").toMillis());
        assertEquals(2_500, SandboxRunner.javaRunTimeLimit("abc", "2500").toMillis());
        assertEquals(2_000, SandboxRunner.javaRunTimeLimit("-5", null).toMillis());
        assertEquals(2_000, SandboxRunner.javaRunTimeLimit("  ", "abc").toMillis());
        assertEquals(2_000, SandboxRunner.javaRunTimeLimit(null, null).toMillis());
    }

    @Test
    void runPhaseEnforcesShorterSystemPropertyLimitWithoutRealDockerTiming() {
        String previous = System.setProperty("codeaddict.java.timelimit.ms", "300");
        try {
            FakeDocker fake = new FakeDocker();
            fake.runStatusRunning = true; // container never exits
            long before = System.nanoTime();
            RunOutcome outcome = new SandboxRunner(sandboxRoot, fake).run(javaSample());
            long elapsedMs = java.time.Duration.ofNanos(System.nanoTime() - before).toMillis();

            assertEquals(SandboxRunner.TIME_LIMIT, outcome.result());
            assertTrue(fake.allCommands.stream().anyMatch(c -> c.startsWith("kill ")),
                    "the over-limit container must be killed");
            assertTrue(elapsedMs < 1_500,
                    "phase must honour the 300 ms override, not the 2 s default; took " + elapsedMs + " ms");
        } finally {
            if (previous == null) {
                System.clearProperty("codeaddict.java.timelimit.ms");
            } else {
                System.setProperty("codeaddict.java.timelimit.ms", previous);
            }
        }
    }

    // ------------------------------------------------------------------
    // static sanitisation/classification units
    // ------------------------------------------------------------------

    @Test
    void sanitisationKeepsLineNumbersRemovesPathsAndTrims() {
        StringBuilder raw = new StringBuilder();
        raw.append("/work/code/Main.java:7: error: ';' expected\n");
        for (int i = 0; i < 400; i++) {
            raw.append("filler line ").append(i).append('\n');
        }
        raw.append("/work/code/Main.java:9: error: reached end of file while parsing\n");
        String sanitized = SandboxRunner.sanitizeCompilerOutput(raw.toString());

        assertTrue(sanitized.contains("Main.java:7:"), sanitized);
        assertTrue(sanitized.contains("Main.java:9:"),
                "the tail with the last error must survive trimming: " + sanitized);
        assertFalse(sanitized.contains("/work"), sanitized);
        assertTrue(sanitized.length() <= 2_000 + 80, "trimmed near 2,000 chars: " + sanitized.length());
    }

    @Test
    void classifyOrderTimeOverMemoryOverRuntimeOverOutput() {
        assertEquals(SandboxRunner.TIME_LIMIT,
                SandboxRunner.classify(true, true, 137, true, true));
        assertEquals(SandboxRunner.MEMORY_LIMIT,
                SandboxRunner.classify(false, true, 137, false, true));
        assertEquals(SandboxRunner.MEMORY_LIMIT,
                SandboxRunner.classify(false, false, 1, true, false));
        assertEquals(SandboxRunner.RUNTIME_ERROR,
                SandboxRunner.classify(false, false, 1, false, true));
        assertEquals(SandboxRunner.OUTPUT_LIMIT,
                SandboxRunner.classify(false, false, 0, false, true));
        assertEquals(SandboxRunner.OK,
                SandboxRunner.classify(false, false, 0, false, false));
    }
}
