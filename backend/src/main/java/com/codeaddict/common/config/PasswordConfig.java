package com.codeaddict.common.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

@Configuration
public class PasswordConfig {

    /**
     * Argon2id: 16-byte salt, 32-byte hash, 1 thread, 64 MiB memory, 3 iterations.
     * Produces strings like "$argon2id$..." that fit the VARCHAR(255) column.
     */
    @Bean
    PasswordEncoder passwordEncoder() {
        return new Argon2PasswordEncoder(16, 32, 1, 65536, 3);
    }
}
