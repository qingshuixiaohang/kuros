package com.kuros.kurosgateway.ratelimit;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

import static com.kuros.kurosgateway.ratelimit.RateLimitGroup.AUTH_WRITE;
import static com.kuros.kurosgateway.ratelimit.RateLimitGroup.READ;
import static org.assertj.core.api.Assertions.assertThat;

class CaffeineTokenBucketRateLimiterTest {

    private static final String IP = "192.0.2.15";
    private static final EdgeRateLimiter.Decision ALLOWED = new EdgeRateLimiter.Decision(true, 0);
    private static final String REQUESTS = "gateway.rate_limit.requests";
    private static final String BUCKETS = "gateway.rate_limit.buckets.active";

    private final AtomicLong nanoClock = new AtomicLong();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @AfterEach
    void closeRegistry() {
        registry.close();
    }

    @Test
    void consumesBurstThenRefillsWithElapsedTimeAndRoundsRetryAfterUp() {
        var limiter = new CaffeineTokenBucketRateLimiter(properties(100, 300), null, nanoClock::get);

        assertThat(limiter.tryAcquire(AUTH_WRITE, IP)).isEqualTo(ALLOWED);
        assertThat(limiter.tryAcquire(AUTH_WRITE, IP)).isEqualTo(ALLOWED);
        assertThat(limiter.tryAcquire(AUTH_WRITE, IP)).isEqualTo(new EdgeRateLimiter.Decision(false, 4));

        nanoClock.addAndGet(Duration.ofMillis(1_500).toNanos());
        assertThat(limiter.tryAcquire(AUTH_WRITE, IP)).isEqualTo(new EdgeRateLimiter.Decision(false, 3));
        nanoClock.addAndGet(Duration.ofMillis(2_500).toNanos());
        assertThat(limiter.tryAcquire(AUTH_WRITE, IP)).isEqualTo(ALLOWED);
        assertThat(limiter.tryAcquire(AUTH_WRITE, IP)).isEqualTo(new EdgeRateLimiter.Decision(false, 4));
    }

    @Test
    void isolatesBucketsByIpAndGroupAndReportsDecisions() {
        var limiter = new CaffeineTokenBucketRateLimiter(properties(100, 300), registry, nanoClock::get);
        assertThat(registry.get(BUCKETS).gauge().value()).isZero();

        assertThat(limiter.tryAcquire(AUTH_WRITE, IP)).isEqualTo(ALLOWED);
        assertThat(limiter.tryAcquire(AUTH_WRITE, IP)).isEqualTo(ALLOWED);
        assertThat(limiter.tryAcquire(AUTH_WRITE, IP).allowed()).isFalse();
        assertThat(limiter.tryAcquire(AUTH_WRITE, "192.0.2.16")).isEqualTo(ALLOWED);
        assertThat(limiter.tryAcquire(READ, IP)).isEqualTo(ALLOWED);
        assertThat(limiter.tryAcquire(AUTH_WRITE, IP).allowed()).isFalse();

        assertThat(registry.get(REQUESTS).tags("group", "auth-write", "outcome", "allowed").counter().count())
                .isEqualTo(3);
        assertThat(registry.get(REQUESTS).tags("group", "auth-write", "outcome", "rejected").counter().count())
                .isEqualTo(2);
        assertThat(registry.get(REQUESTS).tags("group", "read", "outcome", "allowed").counter().count())
                .isEqualTo(1);
        assertThat(registry.get(REQUESTS).tags("group", "read", "outcome", "rejected").counter().count())
                .isZero();
        assertThat(registry.get(BUCKETS).gauge().value()).isEqualTo(3);
    }

    @Test
    void evictsBucketsWhenDistinctIpsExceedMaximum() {
        var limiter = new CaffeineTokenBucketRateLimiter(properties(16, 300), registry, nanoClock::get);
        var random = new Random(42);
        for (int index = 0; index < 2_000; index++) {
            String ip = "2001:db8::%x:%x".formatted(index, random.nextInt(0x10000));
            assertThat(limiter.tryAcquire(AUTH_WRITE, ip)).isEqualTo(ALLOWED);
        }
        limiter.cleanUp();

        assertThat(registry.get(BUCKETS).gauge().value()).isBetween(1.0, 16.0);
    }

    @Test
    void expiresBucketsOnlyAfterTheyHaveBeenIdle() {
        var limiter = new CaffeineTokenBucketRateLimiter(properties(100, 5), registry, nanoClock::get);
        assertThat(limiter.tryAcquire(READ, IP)).isEqualTo(ALLOWED);

        nanoClock.addAndGet(Duration.ofSeconds(3).toNanos());
        assertThat(limiter.tryAcquire(READ, IP).allowed()).isFalse();
        nanoClock.addAndGet(Duration.ofSeconds(3).toNanos());
        assertThat(limiter.tryAcquire(READ, IP).allowed()).isFalse();

        nanoClock.addAndGet(Duration.ofSeconds(5).toNanos());
        limiter.cleanUp();
        assertThat(registry.get(BUCKETS).gauge().value()).isZero();
        assertThat(limiter.tryAcquire(READ, IP)).isEqualTo(ALLOWED);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "max-buckets=0",
            "bucket-expire-seconds=0",
            "auth-write.permits-per-second=NaN",
            "auth-write.burst=0",
            "write.permits-per-second=Infinity",
            "write.burst=0",
            "read.permits-per-second=0",
            "read.burst=0",
            "default-api.permits-per-second=-0.5",
            "default-api.burst=0"
    })
    void invalidThresholdFailsSpringConfigurationBinding(String invalid) {
        String property = "app.rate-limit." + invalid.substring(0, invalid.indexOf('='));
        new ApplicationContextRunner().withUserConfiguration(BoundProperties.class)
                .withPropertyValues(
                        "app.rate-limit.max-buckets=16",
                        "app.rate-limit.bucket-expire-seconds=300",
                        "app.rate-limit.auth-write.permits-per-second=2",
                        "app.rate-limit.auth-write.burst=5",
                        "app.rate-limit.write.permits-per-second=10",
                        "app.rate-limit.write.burst=20",
                        "app.rate-limit.read.permits-per-second=30",
                        "app.rate-limit.read.burst=60",
                        "app.rate-limit.default-api.permits-per-second=20",
                        "app.rate-limit.default-api.burst=40")
                .withPropertyValues("app.rate-limit." + invalid)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).rootCause()
                            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(property);
                });
    }

    private static EdgeRateLimitProperties properties(int maxBuckets, long bucketExpireSeconds) {
        var writePolicy = new EdgeRateLimitProperties.Policy(0.25, 2);
        var readPolicy = new EdgeRateLimitProperties.Policy(0.05, 1);
        return new EdgeRateLimitProperties(true, maxBuckets, bucketExpireSeconds, "",
                writePolicy, writePolicy, readPolicy, readPolicy);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(EdgeRateLimitProperties.class)
    static class BoundProperties {
    }
}
