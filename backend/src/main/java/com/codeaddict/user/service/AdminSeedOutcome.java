package com.codeaddict.user.service;

public enum AdminSeedOutcome {
    SEEDED,
    SKIPPED_MISSING_INPUT,
    SKIPPED_INVALID_PASSWORD,
    SKIPPED_DUPLICATE,
    SKIPPED_ADMIN_CAP_REACHED
}
