package com.kuros.kurosgateway.ratelimit;

import org.springframework.http.HttpMethod;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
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
        if (HttpMethod.OPTIONS.equals(method) || rawPath == null) {
            return null;
        }
        String path = normalizePath(rawPath);
        if (!path.startsWith("/api/")) {
            return null;
        }
        if (!HttpMethod.GET.equals(method) && !HttpMethod.HEAD.equals(method)) {
            return path.startsWith("/api/v1/auth/") ? AUTH_WRITE : WRITE;
        }
        if (path.equals("/api/v1/auth/me")) {
            return READ;
        }
        for (String readPath : READ_PATHS) {
            if (path.equals(readPath) || path.startsWith(readPath + "/")) {
                return READ;
            }
        }
        return DEFAULT_API;
    }

    private static String normalizePath(String rawPath) {
        var segments = new ArrayDeque<String>();
        boolean trailingSlash = false;
        for (String rawSegment : rawPath.split("/", -1)) {
            String decoded = decodeSegment(rawSegment);
            trailingSlash = decoded.isEmpty() || decoded.endsWith("/");
            for (String segment : decoded.split("/")) {
                switch (segment) {
                    case "", "." -> { }
                    case ".." -> segments.pollLast();
                    default -> segments.addLast(segment);
                }
            }
        }
        String path = "/" + String.join("/", segments);
        // Preserve the boundary slash used to classify /api/ and /api/v1/auth/.
        return trailingSlash && !segments.isEmpty() ? path + "/" : path;
    }

    private static String decodeSegment(String rawSegment) {
        // PathContainer strips matrix parameters before it decodes the segment.
        int matrixStart = rawSegment.indexOf(';');
        String segment = matrixStart < 0 ? rawSegment : rawSegment.substring(0, matrixStart);
        try {
            return UriUtils.decode(segment, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalidPercentEncoding) {
            return segment;
        }
    }
}
