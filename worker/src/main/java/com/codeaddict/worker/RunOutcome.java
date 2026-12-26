package com.codeaddict.worker;

public record RunOutcome(
        String sampleId,
        String title,
        String result,
        Integer exitCode,
        long elapsedMs,
        boolean oomKilled,
        boolean outputTruncated,
        long outputDrainedBytes,
        long outputRetainedBytes,
        String output,
        String cleanupError
) {
}
