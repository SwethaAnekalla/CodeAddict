package com.codeaddict.worker;

public record RunOutcome(
        String sampleId,
        String title,
        Language language,
        String result,
        Integer exitCode,
        long elapsedMs,
        long compileMs,
        long runMs,
        boolean oomKilled,
        String exceptionClass,
        boolean outputTruncated,
        long outputDrainedBytes,
        long outputRetainedBytes,
        String output,
        String cleanupError,
        String startedAt,
        String finishedAt
) {
}
