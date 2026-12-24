package com.codeaddict.common.util;

import java.security.SecureRandom;
import java.util.HexFormat;

/** Generation of random, never-reused account keys (32 hex characters). */
public final class AccountKeys {

    private static final SecureRandom RANDOM = new SecureRandom();

    private AccountKeys() {
    }

    public static String newAccountKey() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
