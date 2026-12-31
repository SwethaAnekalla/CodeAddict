package com.codeaddict.worker;

/**
 * One hard-coded sample executed inside a sandbox container. {@code stdin}
 * is optional program input delivered through a read-only input file; null
 * or blank means no input at all (the program sees immediate EOF).
 */
public record Sample(String id, String title, Language language, String sourceCode, String stdin) {

    /** Python shorthand without stdin, used by tests and the legacy catalogue. */
    public Sample(String id, String title, String pythonCode) {
        this(id, title, Language.PYTHON, pythonCode, null);
    }

    /** Python shorthand with stdin. */
    public Sample(String id, String title, String pythonCode, String stdin) {
        this(id, title, Language.PYTHON, pythonCode, stdin);
    }

    /** Language shorthand without stdin. */
    public Sample(String id, String title, Language language, String sourceCode) {
        this(id, title, language, sourceCode, null);
    }

    /** True when this sample carries usable (non-blank) stdin. */
    public boolean hasStdin() {
        return stdin != null && !stdin.isBlank();
    }
}
