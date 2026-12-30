package com.codeaddict.worker;

/** One hard-coded sample executed inside a sandbox container. */
public record Sample(String id, String title, Language language, String sourceCode) {

    /** Python shorthand used by tests and the legacy sample catalogue. */
    public Sample(String id, String title, String pythonCode) {
        this(id, title, Language.PYTHON, pythonCode);
    }
}
