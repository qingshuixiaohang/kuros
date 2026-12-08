package com.kuros.kurosgateway.ratelimit;

import org.springframework.http.HttpMethod;

import java.util.List;

public enum RateLimitGroup {
    AUTH_WRITE("auth-write"),
    WRITE("write"),
    READ("read"),
    DEFAULT_API("default-api");

    private static final List<String> READ_PATHS = List.of(
            "/api/v1/posts", "/api/v1/feed", "/api/v1/search", "/api/v1/characters",
            "/api/v1/news", "/api/v1/echoes", "/api/v1/users");

    private final String metricTag;

    RateLimitGroup(String metricTag) {
        this.metricTag = metricTag;
    }

    public String metricTag() {
        return metricTag;
    }

    public static RateLimitGroup resolve(HttpMethod method, String rawPath) {
        if (method == HttpMethod.OPTIONS || rawPath == null || !rawPath.startsWith("/api/")) {
            return null;
        }
        if (method != HttpMethod.GET && method != HttpMethod.HEAD) {
            return rawPath.startsWith("/api/v1/auth/") ? AUTH_WRITE : WRITE;
        }
        if (rawPath.equals("/api/v1/auth/me")) {
            return READ;
        }
        for (String readPath : READ_PATHS) {
            if (rawPath.equals(readPath) || rawPath.startsWith(readPath + "/")) {
                return READ;
            }
        }
        return DEFAULT_API;
    }
}
