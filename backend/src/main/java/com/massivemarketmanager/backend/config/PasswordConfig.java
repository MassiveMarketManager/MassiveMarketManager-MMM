package com.massivemarketmanager.backend.config;

import com.massivemarketmanager.backend.auth.BoundedPasswordEncoder;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

@Configuration
public class PasswordConfig {

    private static final int SALT_BYTES = 16;
    private static final int HASH_BYTES = 32;

    // Argon2id, OWASP recommendation: 19 MiB of memory, 2 passes, 1 lane. The parameters are stored
    // in every hash, so they can be raised later: sign-in then re-hashes the password it was given.
    // That works between Argon2id parameters only. The BCrypt hashes used before are not readable on
    // purpose: there were no real accounts, and production starts with an empty database.
    private static final int MEMORY_KIB = 19 * 1024;
    private static final int ITERATIONS = 2;
    private static final int PARALLELISM = 1;

    /** Measured: more than this brings nothing even on 12 cores (memory bandwidth). */
    private static final int MAX_USEFUL_PARALLEL = 4;

    /** @param maxParallel hashes at the same time; 0 = one per CPU core, at most 4 */
    @Bean
    public PasswordEncoder passwordEncoder(
            @Value("${app.auth.password-hashing.max-parallel:0}") int maxParallel,
            @Value("${app.auth.password-hashing.max-waiting:50}") int maxWaiting,
            @Value("${app.auth.password-hashing.max-wait:2s}") Duration maxWait) {
        return new BoundedPasswordEncoder(
                new Argon2PasswordEncoder(SALT_BYTES, HASH_BYTES, PARALLELISM, MEMORY_KIB, ITERATIONS),
                slots(maxParallel, Runtime.getRuntime().availableProcessors()), maxWaiting, maxWait);
    }

    static int slots(int configured, int cores) {
        return configured > 0 ? configured : Math.min(cores, MAX_USEFUL_PARALLEL);
    }
}
