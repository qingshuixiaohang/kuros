package com.kuros.kurosgateway.ratelimit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitGroupTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "/%61pi/v1/auth/login",
            "/api/v1/%61uth/login",
            "/api;v=1/v1/auth/login",
            "//api/v1/auth/login",
            "/x/../api/v1/auth/login",
            "/api%2Fv1/auth/./login",
            "/api/v1/auth/"
    })
    void placesNormalizedAuthWritesInTheAuthWriteGroup(String path) {
        assertThat(RateLimitGroup.resolve(HttpMethod.POST, path)).isEqualTo(RateLimitGroup.AUTH_WRITE);
    }

    @Test
    void keepsMalformedPercentEncodingLocalToItsSegment() {
        String path = "/api/v1/posts/%ZZ";
        assertThat(RateLimitGroup.resolve(HttpMethod.GET, path)).isEqualTo(RateLimitGroup.READ);
        assertThat(RateLimitGroup.resolve(HttpMethod.POST, path)).isEqualTo(RateLimitGroup.WRITE);
    }

    @Test
    void decodesPathSegmentsOnlyOnce() {
        assertThat(RateLimitGroup.resolve(HttpMethod.POST, "/api/v1/%2561uth/login"))
                .isEqualTo(RateLimitGroup.WRITE);
    }
}
