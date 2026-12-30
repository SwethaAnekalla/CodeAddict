package com.codeaddict.worker;

import java.nio.file.Path;
import java.util.List;

/**
 * Prototype entry point: executes every hard-coded sample (Python and Java)
 * in its own sandboxed container, one at a time, and prints the outcome of
 * each, including compile and run timings for Java samples.
 */
public final class WorkerPrototype {

    public static void main(String[] args) throws Exception {
        Path sandboxRoot = Path.of("target", "sandbox");
        SandboxRunner runner = new SandboxRunner(sandboxRoot);

        if (args.length > 0 && "repeat-java-hello".equals(args[0])) {
            int times = args.length > 1 ? Integer.parseInt(args[1]) : 10;
            repeatJavaHello(runner, times);
            return;
        }

        System.out.println("CodeAddict worker prototype: " + Samples.all().size() + " samples");
        System.out.println("Java limits: run "
                + SandboxRunner.javaRunTimeLimit().toMillis() + " ms (configurable via"
                + " -Dcodeaddict.java.timelimit.ms), heap " + SandboxRunner.JAVA_HEAP_FLAG
                + " inside a " + SandboxRunner.CONTAINER_MEMORY_MB + " MB container (no extra swap),"
                + " compile " + SandboxRunner.JAVA_COMPILE_LIMIT.toSeconds() + " s");
        int ok = 0;
        int failures = 0;
        for (Sample sample : Samples.all()) {
            System.out.println();
            System.out.println("=== " + sample.id() + " (" + sample.language() + ") : "
                    + sample.title() + " ===");
            RunOutcome outcome = runner.run(sample);
            System.out.println("result     : " + outcome.result());
            System.out.println("language   : " + outcome.language());
            if (outcome.language() == Language.JAVA) {
                System.out.println("compile    : " + outcome.compileMs() + " ms (own container, 10 s limit)");
                System.out.println("heap       : " + SandboxRunner.JAVA_HEAP_FLAG
                        + " inside " + SandboxRunner.CONTAINER_MEMORY_MB + " MB container");
            }
            System.out.println("run time   : " + outcome.runMs() + " ms"
                    + (outcome.language() == Language.JAVA
                        ? " (limit " + SandboxRunner.javaRunTimeLimit().toMillis() + " ms incl. JVM start)"
                        : ""));
            System.out.println("total      : " + outcome.elapsedMs() + " ms");
            System.out.println("exit code  : " + outcome.exitCode());
            System.out.println("oom killed : " + outcome.oomKilled());
            if (outcome.exceptionClass() != null) {
                System.out.println("exception  : " + outcome.exceptionClass());
            }
            System.out.println("output     : " + outcome.outputDrainedBytes() + " bytes drained"
                    + ", " + outcome.outputRetainedBytes() + " bytes retained"
                    + (outcome.outputTruncated() ? " (capped at 64 KB)" : ""));
            if (!outcome.cleanupError().isBlank()) {
                System.out.println("cleanup    : " + outcome.cleanupError().trim());
            }
            System.out.println("--- output begin ---");
            System.out.println(outcome.output());
            System.out.println("--- output end ---");
            if ("OK".equals(outcome.result())) {
                ok++;
            } else {
                failures++;
            }
        }
        System.out.println();
        System.out.println("summary: " + ok + " ok, " + failures + " non-ok (expected for failure samples)");
        List<String> expectedNonOk = List.of(
                "infinite-loop", "memory-hog", "network-access", "write-outside-tmp",
                "runtime-error", "endless-print",
                "java-compile-error", "java-infinite-loop", "java-memory-hog",
                "java-output-flood-100k", "java-output-flood-2m", "java-runtime-exception",
                "java-network-access", "java-write-outside-tmp");
        System.out.println("expected non-ok samples: " + expectedNonOk);
    }

    private WorkerPrototype() {
    }

    /**
     * Timing-evidence mode: runs the java-hello sample repeatedly and prints,
     * per run, the Docker-reported StartedAt/FinishedAt (and the duration
     * between them), the host-measured run time, and the result — so the
     * container-lifetime measurement behind TIME_LIMIT can be compared with
     * the orchestration overhead behind runMs.
     */
    private static void repeatJavaHello(SandboxRunner runner, int times) {
        Sample hello = Samples.all().stream()
                .filter(s -> s.id().equals("java-hello"))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("java-hello sample missing"));
        int ok = 0;
        System.out.println("java-hello x" + times + ", Java run limit "
                + SandboxRunner.javaRunTimeLimit().toMillis() + " ms");
        System.out.println("run result startedAt finishedAt containerMs runMs");
        for (int i = 1; i <= times; i++) {
            RunOutcome outcome = runner.run(hello);
            String containerMs;
            try {
                java.time.Instant start = java.time.Instant.parse(outcome.startedAt());
                java.time.Instant end = java.time.Instant.parse(outcome.finishedAt());
                containerMs = String.valueOf(java.time.Duration.between(start, end).toMillis());
            } catch (Exception unparsable) {
                containerMs = "n/a";
            }
            if ("OK".equals(outcome.result())) {
                ok++;
            }
            System.out.println(i + " " + outcome.result() + " " + outcome.startedAt()
                    + " " + outcome.finishedAt() + " " + containerMs + " " + outcome.runMs());
        }
        System.out.println("summary: " + ok + "/" + times + " OK");
    }
}
