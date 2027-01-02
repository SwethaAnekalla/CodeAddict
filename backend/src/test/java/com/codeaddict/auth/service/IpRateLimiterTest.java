package com.codeaddict.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.codeaddict.auth.config.RateLimitProperties;
import com.codeaddict.common.util.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class IpRateLimiterTest {

    private MutableClock clock;
    private IpRateLimiter limiter;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        limiter = new IpRateLimiter(new RateLimitProperties(), clock);
    }

    @Test
    void loginAllowsTwentyPerMinuteThenRejectsTwentyFirstUntilWindowEnds() {
        String ip = "203.0.113.10";
        for (int i = 1; i <= 20; i++) {
            assertThat(limiter.checkLogin(ip).allowed()).as("request %d", i).isTrue();
        }

        IpRateLimiter.RateLimitDecision rejected = limiter.checkLogin(ip);
        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfterSeconds()).isEqualTo(60L);

        clock.advance(Duration.ofSeconds(30));
        IpRateLimiter.RateLimitDecision halfWay = limiter.checkLogin(ip);
        assertThat(halfWay.allowed()).isFalse();
        assertThat(halfWay.retryAfterSeconds()).isEqualTo(30L);

        clock.advance(Duration.ofSeconds(29));
        assertThat(limiter.checkLogin(ip).retryAfterSeconds()).isEqualTo(1L);

        clock.advance(Duration.ofSeconds(1));
        assertThat(limiter.checkLogin(ip).allowed()).isTrue();
    }

    @Test
    void rejectedRequestsDoNotExtendWindow() {
        String ip = "203.0.113.11";
        for (int i = 1; i <= 20; i++) {
            limiter.checkLogin(ip);
        }
        clock.advance(Duration.ofSeconds(59));
        assertThat(limiter.checkLogin(ip).allowed()).isFalse();
        clock.advance(Duration.ofSeconds(1));
        assertThat(limiter.checkLogin(ip).allowed()).isTrue();
    }

    @Test
    void loginLimitIsTrackedIndependentlyPerIp() {
        for (int i = 1; i <= 21; i++) {
            limiter.checkLogin("203.0.113.20");
        }
        assertThat(limiter.checkLogin("203.0.113.20").allowed()).isFalse();
        assertThat(limiter.checkLogin("203.0.113.21").allowed()).isTrue();
    }

    @Test
    void registrationAllowsFivePerHourThenRejectsSixthUntilHourEnds() {
        String ip = "203.0.113.30";
        for (int i = 1; i <= 5; i++) {
            assertThat(limiter.checkRegistration(ip).allowed()).isTrue();
        }
        IpRateLimiter.RateLimitDecision sixth = limiter.checkRegistration(ip);
        assertThat(sixth.allowed()).isFalse();
        assertThat(sixth.retryAfterSeconds()).isEqualTo(3600L);

        clock.advance(Duration.ofMinutes(59).plusSeconds(59));
        assertThat(limiter.checkRegistration(ip).retryAfterSeconds()).isEqualTo(1L);

        clock.advance(Duration.ofSeconds(1));
        assertThat(limiter.checkRegistration(ip).allowed()).isTrue();
    }

    @Test
    void loginAndRegistrationLimitsAreSeparateFromEachOther() {
        String ip = "203.0.113.40";
        for (int i = 1; i <= 5; i++) {
            limiter.checkRegistration(ip);
        }
        assertThat(limiter.checkRegistration(ip).allowed()).isFalse();

        for (int i = 1; i <= 20; i++) {
            assertThat(limiter.checkLogin(ip).allowed()).isTrue();
        }
        assertThat(limiter.checkLogin(ip).allowed()).isFalse();

        String otherIp = "203.0.113.41";
        assertThat(limiter.checkRegistration(otherIp).allowed()).isTrue();
        assertThat(limiter.checkLogin(otherIp).allowed()).isTrue();
    }

    @Test
    void concurrentRequestsCannotExceedLimit() throws Exception {
        int threads = 10;
        int perThread = 5;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    int allowed = 0;
                    for (int i = 0; i < perThread; i++) {
                        if (limiter.checkLogin("198.51.100.200").allowed()) {
                            allowed++;
                        }
                    }
                    return allowed;
                }));
            }
            start.countDown();
            int totalAllowed = 0;
            for (Future<Integer> future : futures) {
                totalAllowed += future.get(10, TimeUnit.SECONDS);
            }
            assertThat(totalAllowed).isEqualTo(20);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void cleanupAboveThresholdIsThrottledPerIntervalAndStillEvictsExpiredEntries() {
        RateLimitProperties properties = new RateLimitProperties();
        properties.setLoginWindow(Duration.ofSeconds(30));
        limiter = new IpRateLimiter(properties, clock);

        for (int i = 0; i < 10_000; i++) {
            limiter.checkLogin("10.0." + (i / 256) + "." + (i % 256));
        }
        Map<String, ?> counters =
                (Map<String, ?>) ReflectionTestUtils.getField(limiter, "loginCounters");
        assertThat(counters).isNotNull();
        assertThat(counters.size()).isEqualTo(10_000);

        limiter.checkLogin("10.1.0.0");
        assertThat(counters.size()).isEqualTo(10_001);

        clock.advance(Duration.ofSeconds(31));
        limiter.checkLogin("10.1.0.1");
        assertThat(counters.size()).isEqualTo(10_002);

        clock.advance(Duration.ofSeconds(30));
        limiter.checkLogin("10.1.0.2");
        assertThat(counters.size()).isEqualTo(1);
    }
}
