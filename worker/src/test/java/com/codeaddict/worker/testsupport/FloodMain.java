package com.codeaddict.worker.testsupport;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Regression helper for the docker-CLI stream draining: floods stderr with
 * more than 1 MB before printing the STDOUT-DONE marker on stdout and exiting
 * 0. Sequential stdout-then-stderr readers deadlock on this process because
 * the stderr pipe fills while stdout has no data yet; concurrent draining
 * must survive it.
 */
public final class FloodMain {

    public static void main(String[] args) throws IOException {
        OutputStream err = System.err;
        byte[] chunk = new byte[64 * 1024];
        java.util.Arrays.fill(chunk, (byte) 'e');
        for (int i = 0; i < 32; i++) { // 2 MB of stderr before any stdout
            err.write(chunk);
            err.flush();
        }
        System.out.println("STDOUT-DONE");
        System.out.flush();
    }

    private FloodMain() {
    }
}
