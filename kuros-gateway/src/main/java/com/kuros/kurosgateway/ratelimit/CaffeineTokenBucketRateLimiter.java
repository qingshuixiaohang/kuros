package com.kuros.kurosgateway.ratelimit;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

@Component
public class CaffeineTokenBucketRateLimiter implements EdgeRateLimiter {

    private static final String REQUESTS_METRIC = "gateway.rate_limit.requests";
    private static final Decision ALLOWED = new Decision(true, 0);

    private final EdgeRateLimitProperties properties;
    private final LongSupplier nanoClock;
    private final Cache<String, TokenBucket> buckets;
    private final Map<RateLimitGroup, OutcomeCounters> counters;

    @Autowired
    public CaffeineTokenBucketRateLimiter(EdgeRateLimitProperties properties, ObjectProvider<MeterRegistry> registries) {
        this(properties, registries.getIfAvailable(), System::nanoTime);
    }

    CaffeineTokenBucketRateLimiter(EdgeRateLimitProperties properties, MeterRegistry registry, LongSupplier nanoClock) {
        this.properties = properties;
        this.nanoClock = nanoClock;
        this.buckets = Caffeine.newBuilder()
                .maximumSize(properties.maxBuckets())
                .expireAfterAccess(properties.bucketExpireSeconds(), TimeUnit.SECONDS)
                .ticker(nanoClock::getAsLong)
                .build();
        this.counters = new EnumMap<>(RateLimitGroup.class);
        if (registry != null) {
            Gauge.builder("gateway.rate_limit.buckets.active", buckets, Cache::estimatedSize).register(registry);
            for (RateLimitGroup group : RateLimitGroup.values()) {
                counters.put(group, new OutcomeCounters(
                        registry.counter(REQUESTS_METRIC, "group", group.metricTag(), "outcome", "allowed"),
                        registry.counter(REQUESTS_METRIC, "group", group.metricTag(), "outcome", "rejected")));
            }
        }
    }

    @Override
    public Decision tryAcquire(RateLimitGroup group, String clientIp) {
        String key = group.metricTag() + ":" + clientIp;
        TokenBucket bucket = buckets.get(key, ignored -> new TokenBucket(properties.policyFor(group), nanoClock.getAsLong()));
        Decision decision = bucket.tryAcquire(nanoClock);
        OutcomeCounters groupCounters = counters.get(group);
        if (groupCounters != null) {
            Counter counter = decision.allowed() ? groupCounters.allowed() : groupCounters.rejected();
            counter.increment();
        }
        return decision;
    }

    void cleanUp() {
        buckets.cleanUp();
    }

    private record OutcomeCounters(Counter allowed, Counter rejected) {
    }

    private static final class TokenBucket {
        private final EdgeRateLimitProperties.Policy policy;
        private double tokens;
        private long lastRefillNanos;

        private TokenBucket(EdgeRateLimitProperties.Policy policy, long nowNanos) {
            this.policy = policy;
            tokens = policy.burst();
            lastRefillNanos = nowNanos;
        }

        private synchronized Decision tryAcquire(LongSupplier nanoClock) {
            long nowNanos = nanoClock.getAsLong();
            long elapsed = Math.max(0L, nowNanos - lastRefillNanos);
            tokens = Math.min(policy.burst(), tokens + elapsed * policy.permitsPerSecond() / 1_000_000_000.0);
            lastRefillNanos += elapsed;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return ALLOWED;
            }
            long retryAfter = (long) Math.ceil((1.0 - tokens) / policy.permitsPerSecond());
            return new Decision(false, Math.max(1L, retryAfter));
        }
    }
}
