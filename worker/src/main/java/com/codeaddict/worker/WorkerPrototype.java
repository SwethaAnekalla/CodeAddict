package com.codeaddict.worker;

import java.nio.file.Path;
import java.util.List;

/**
 * Prototype entry point: executes every hard-coded sample in its own
 * sandboxed container, one at a time, and prints the outcome of each.
 */
public final class WorkerPrototype {

    public static void main(String[] args) throws Exception {
        Path sandboxRoot = Path.of("target", "sandbox");
        SandboxRunner runner = new SandboxRunner(sandboxRoot);

        System.out.println("CodeAddict worker prototype: " + Samples.all().size() + " samples");
        int ok = 0;
        int failures = 0;
        for (Sample sample : Samples.all()) {
            System.out.println();
            System.out.println("=== " + sample.id() + " : " + sample.title() + " ===");
            RunOutcome outcome = runner.run(sample);
            System.out.println("result     : " + outcome.result());
            System.out.println("exit code  : " + outcome.exitCode());
            System.out.println("oom killed : " + outcome.oomKilled());
            System.out.println("elapsed    : " + outcome.elapsedMs() + " ms");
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
        List<String> expectedNonOk = List.of("infinite-loop", "memory-hog", "network-access",
                "write-outside-tmp", "runtime-error", "endless-print");
        System.out.println("expected non-ok samples: " + expectedNonOk);
    }

    private WorkerPrototype() {
    }
}
