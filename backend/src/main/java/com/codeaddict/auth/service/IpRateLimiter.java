package com.codeaddict.auth.service;

import com.codeaddict.auth.config.RateLimitProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Service;

@Service
public class IpRateLimiter {

    private static final int CLEANUP_THRESHOLD = 10_000;
    private static final Duration CLEANUP_INTERVAL = Duration.ofMinutes(1);

    private final int loginMaxRequests;
    private final Duration loginWindow;
    private final int registerMaxRequests;
    private final Duration registerWindow;
    private final Clock clock;

    private final Map<String, WindowCounter> loginCounters = new ConcurrentHashMap<>();
    private final Map<String, WindowCounter> registerCounters = new ConcurrentHashMap<>();
    private final AtomicReference<Instant> lastLoginCleanup = new AtomicReference<>();
    private final AtomicReference<Instant> lastRegisterCleanup = new AtomicReference<>();

    public IpRateLimiter(RateLimitProperties properties, Clock clock) {
        if (properties.getLoginMaxRequests() < 1 || properties.getLoginWindow().isZero()
                || properties.getLoginWindow().isNegative()
                || properties.getRegisterMaxRequests() < 1 || properties.getRegisterWindow().isZero()
                || properties.getRegisterWindow().isNegative()) {
            throw new IllegalArgumentException("Rate limit counts and windows must be positive");
        }
        this.loginMaxRequests = properties.getLoginMaxRequests();
        this.loginWindow = properties.getLoginWindow();
        this.registerMaxRequests = properties.getRegisterMaxRequests();
        this.registerWindow = properties.getRegisterWindow();
        this.clock = clock;
    }

    public RateLimitDecision checkLogin(String clientIp) {
        return acquire(loginCounters, lastLoginCleanup, clientIp, loginMaxRequests, loginWindow);
    }

    public RateLimitDecision checkRegistration(String clientIp) {
        return acquire(registerCounters, lastRegisterCleanup, clientIp, registerMaxRequests, registerWindow);
    }

    public void reset() {
        loginCounters.clear();
        registerCounters.clear();
        lastLoginCleanup.set(null);
        lastRegisterCleanup.set(null);
    }

    private RateLimitDecision acquire(Map<String, WindowCounter> counters,
                                      AtomicReference<Instant> lastCleanup,
                                      String clientIp,
                                      int maxRequests,
                                      Duration window) {
        Instant now = clock.instant();
        String key = clientIp == null || clientIp.isBlank() ? "unknown" : clientIp;
        AtomicBoolean allowed = new AtomicBoolean(false);
        long[] retryAfter = new long[1];

        counters.compute(key, (ignored, existing) -> {
            if (existing == null || !now.isBefore(existing.windowStart.plus(window))) {
                allowed.set(true);
                return new WindowCounter(now, 1);
            }
            if (existing.count >= maxRequests) {
                long remainingMillis = Duration.between(now, existing.windowStart.plus(window)).toMillis();
                retryAfter[0] = Math.max(1L, (remainingMillis + 999L) / 1000L);
                return existing;
            }
            existing.count++;
            allowed.set(true);
            return existing;
        });

        cleanupExpiredIfNeeded(counters, lastCleanup, window, now);

        return allowed.get() ? RateLimitDecision.permit() : RateLimitDecision.reject(retryAfter[0]);
    }

    private void cleanupExpiredIfNeeded(Map<String, WindowCounter> counters,
                                        AtomicReference<Instant> lastCleanup,
                                        Duration window,
                                        Instant now) {
        if (counters.size() <= CLEANUP_THRESHOLD) {
            return;
        }
        Instant previous = lastCleanup.get();
        if (previous != null && !now.isBefore(previous)
                && Duration.between(previous, now).compareTo(CLEANUP_INTERVAL) < 0) {
            return;
        }
        if (lastCleanup.compareAndSet(previous, now)) {
            counters.entrySet().removeIf(entry ->
                    !now.isBefore(entry.getValue().windowStart.plus(window)));
        }
    }

    public record RateLimitDecision(boolean allowed, long retryAfterSeconds) {
        static RateLimitDecision permit() {
            return new RateLimitDecision(true, 0L);
        }

        static RateLimitDecision reject(long retryAfterSeconds) {
            return new RateLimitDecision(false, retryAfterSeconds);
        }
    }

    private static final class WindowCounter {
        private final Instant windowStart;
        private int count;

        private WindowCounter(Instant windowStart, int count) {
            this.windowStart = windowStart;
            this.count = count;
        }
    }
}
