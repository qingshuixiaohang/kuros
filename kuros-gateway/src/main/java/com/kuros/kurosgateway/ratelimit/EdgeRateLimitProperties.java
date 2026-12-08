package com.kuros.kurosgateway.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.Objects;

@ConfigurationProperties(prefix = "app.rate-limit")
public record EdgeRateLimitProperties(
        boolean enabled,
        int maxBuckets,
        long bucketExpireSeconds,
        @DefaultValue("") String trustedProxies,
        Policy authWrite,
        Policy write,
        Policy read,
        Policy defaultApi
) {

    public EdgeRateLimitProperties {
        if (maxBuckets < 1) {
            throw new IllegalArgumentException("app.rate-limit.max-buckets must be at least 1");
        }
        if (bucketExpireSeconds < 1) {
            throw new IllegalArgumentException("app.rate-limit.bucket-expire-seconds must be at least 1");
        }
        validatePolicy("auth-write", authWrite);
        validatePolicy("write", write);
        validatePolicy("read", read);
        validatePolicy("default-api", defaultApi);
        trustedProxies = Objects.requireNonNullElse(trustedProxies, "");
    }

    Policy policyFor(RateLimitGroup group) {
        return switch (group) {
            case AUTH_WRITE -> authWrite;
            case WRITE -> write;
            case READ -> read;
            case DEFAULT_API -> defaultApi;
        };
    }

    private static void validatePolicy(String group, Policy policy) {
        String prefix = "app.rate-limit." + group;
        if (policy == null || !Double.isFinite(policy.permitsPerSecond()) || policy.permitsPerSecond() <= 0) {
            throw new IllegalArgumentException(prefix + ".permits-per-second must be finite and greater than 0");
        }
        if (policy.burst() < 1) {
            throw new IllegalArgumentException(prefix + ".burst must be at least 1");
        }
    }

    public record Policy(double permitsPerSecond, int burst) {
    }
}
