package com.kuros.kurosgateway.ratelimit;

public interface EdgeRateLimiter {

    Decision tryAcquire(RateLimitGroup group, String clientIp);

    record Decision(boolean allowed, long retryAfterSeconds) {
    }
}
