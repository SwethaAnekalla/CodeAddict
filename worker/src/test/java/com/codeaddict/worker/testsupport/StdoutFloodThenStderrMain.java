package com.codeaddict.worker.testsupport;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Companion helper for the stderr-tail guarantee: floods stdout with more
 * than 1 MB first (consuming the entire shared output pool), then reports an
 * uncaught-looking exception line on stderr and exits 0. The stderr tail
 * buffer must keep that late stderr line even though the shared pool was
 * exhausted while stdout was flooding.
 */
public final class StdoutFloodThenStderrMain {

    public static void main(String[] args) throws IOException {
        OutputStream out = System.out;
        byte[] chunk = new byte[64 * 1024];
        java.util.Arrays.fill(chunk, (byte) 'o');
        for (int i = 0; i < 32; i++) { // 2 MB of stdout first
            out.write(chunk);
            out.flush();
        }
        System.err.println("Exception in thread \"main\" java.lang.ArithmeticException: "
                + "/ by zero (LATE-STDERR-MARKER)");
        System.err.flush();
        System.out.println("STDOUT-LAST");
        System.out.flush();
    }

    private StdoutFloodThenStderrMain() {
    }
}
