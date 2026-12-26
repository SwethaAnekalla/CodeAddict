package com.codeaddict.worker.testsupport;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Companion to FloodMain for the stdout-only case: floods stdout with more
 * than 1 MB (no stderr at all) before printing the STDOUT-LAST marker. The
 * shared cap must keep nearly the full 64 KB budget for this single stream
 * once the (already EOF) stderr reserve is released.
 */
public final class StdoutFloodMain {

    public static void main(String[] args) throws IOException {
        OutputStream out = System.out;
        byte[] chunk = new byte[64 * 1024];
        java.util.Arrays.fill(chunk, (byte) 'o');
        for (int i = 0; i < 32; i++) { // 2 MB of stdout, nothing on stderr
            out.write(chunk);
            out.flush();
        }
        System.out.println("STDOUT-LAST");
        System.out.flush();
    }

    private StdoutFloodMain() {
    }
}
