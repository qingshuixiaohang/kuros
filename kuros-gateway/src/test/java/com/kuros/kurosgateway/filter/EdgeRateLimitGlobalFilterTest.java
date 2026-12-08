package com.kuros.kurosgateway.filter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kuros.kurosgateway.ratelimit.ClientIpResolver;
import com.kuros.kurosgateway.ratelimit.EdgeRateLimitProperties;
import com.kuros.kurosgateway.ratelimit.EdgeRateLimiter;
import com.kuros.kurosgateway.ratelimit.RateLimitGroup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import java.net.InetSocketAddress;
import java.net.URI;

import static com.kuros.kurosgateway.ratelimit.RateLimitGroup.AUTH_WRITE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EdgeRateLimitGlobalFilterTest {

    private static final String CLIENT_IP = "192.0.2.27";

    @ParameterizedTest
    @CsvSource({
            "OPTIONS, /api/v1/auth/login",
            "GET, /actuator/health",
            "GET, /actuator/prometheus",
            "GET, /media/a.png"
    })
    void bypassesOptionsAndNonApiPaths(String method, String path) {
        assertBypassed(true, method, path);
    }

    @Test
    void disabledFilterBypassesApiRequestsBeforeResolvingIp() {
        assertBypassed(false, "POST", "/api/v1/auth/login");
    }

    @ParameterizedTest
    @CsvSource({
            "POST, /api/v1/auth/login, AUTH_WRITE",
            "GET, /api/v1/auth/me, READ",
            "GET, /api/v1/posts, READ",
            "HEAD, /api/v1/posts/p1, READ",
            "GET, /api/v1/feed, READ",
            "GET, /api/v1/search, READ",
            "GET, /api/v1/characters, READ",
            "GET, /api/v1/news, READ",
            "GET, /api/v1/echoes, READ",
            "GET, /api/v1/users/u1, READ",
            "POST, /api/v1/interaction-operations, WRITE",
            "POST, /api/v1/users/u1/follow, WRITE",
            "PATCH, /api/v1/posts/p1, WRITE",
            "GET, /api/v1/auth/me/extra, DEFAULT_API",
            "GET, /api/v1/posts-extra, DEFAULT_API",
            "GET, /api/v1/other, DEFAULT_API"
    })
    void classifiesApiRequestAndForwardsWhenAllowed(String method, String path, RateLimitGroup group) {
        var properties = properties(true);
        var limiter = mock(EdgeRateLimiter.class);
        when(limiter.tryAcquire(group, CLIENT_IP)).thenReturn(new EdgeRateLimiter.Decision(true, 0));
        var filter = new EdgeRateLimitGlobalFilter(properties, new ClientIpResolver(properties), limiter);
        var exchange = exchange(method, path);
        var chain = passingChain(exchange);

        filter.filter(exchange, chain).block();

        verify(limiter).tryAcquire(group, CLIENT_IP);
        assertThat(exchange.getResponse().isCommitted()).isTrue();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    void rejectedRequestKeepsGeneratedRequestIdAndCorsAndLogsOnlySafeFields() {
        var requestIdFilter = new RequestIdGlobalFilter();
        var properties = properties(true);
        var limiter = mock(EdgeRateLimiter.class);
        when(limiter.tryAcquire(AUTH_WRITE, CLIENT_IP)).thenReturn(new EdgeRateLimiter.Decision(false, 7));
        var filter = new EdgeRateLimitGlobalFilter(properties, new ClientIpResolver(properties), limiter);
        String rawPath = "/api/v1/auth/%6cogin";
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.method(HttpMethod.POST,
                        URI.create(rawPath + "?token=query-secret"))
                .remoteAddress(new InetSocketAddress(CLIENT_IP, 49152))
                .header(HttpHeaders.COOKIE, "session=cookie-secret")
                .header("X-Request-Id", "client-supplied-id").build());
        var response = exchange.getResponse();
        response.getHeaders().setAccessControlAllowOrigin("http://localhost:3000");
        response.getHeaders().setAccessControlAllowCredentials(true);
        var chain = mock(GatewayFilterChain.class);
        Logger logger = (Logger) LoggerFactory.getLogger(EdgeRateLimitGlobalFilter.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);

        try {
            assertThat(filter.getOrder()).isEqualTo(requestIdFilter.getOrder() + 1);
            requestIdFilter.filter(exchange, routed -> filter.filter(routed, chain)).block();

            verify(limiter).tryAcquire(AUTH_WRITE, CLIENT_IP);
            verifyNoInteractions(chain);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
            assertThat(response.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE)).isEqualTo("application/json;charset=UTF-8");
            assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("7");
            assertThat(response.getHeaders().getAccessControlAllowOrigin()).isEqualTo("http://localhost:3000");
            assertThat(response.getHeaders().getAccessControlAllowCredentials()).isTrue();
            assertThat(response.getBodyAsString().block())
                    .isEqualTo("{\"code\":\"RATE_LIMITED\",\"message\":\"请求过于频繁，请稍后再试\"}");
            String requestId = response.getHeaders().getFirst("X-Request-Id");
            assertThat(requestId).matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
            assertThat(appender.list).singleElement().satisfies(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).contains("requestId=" + requestId, "group=auth-write",
                                "clientIp=" + CLIENT_IP, "method=POST", "path=" + rawPath + " ", "retryAfter=7")
                        .doesNotContain("query-secret", "cookie-secret", "client-supplied-id");
            });
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private static void assertBypassed(boolean enabled, String method, String path) {
        var resolver = mock(ClientIpResolver.class);
        var limiter = mock(EdgeRateLimiter.class);
        var filter = new EdgeRateLimitGlobalFilter(properties(enabled), resolver, limiter);
        var exchange = exchange(method, path);

        filter.filter(exchange, passingChain(exchange)).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verifyNoInteractions(resolver, limiter);
    }

    private static MockServerWebExchange exchange(String method, String path) {
        return MockServerWebExchange.from(MockServerHttpRequest.method(HttpMethod.valueOf(method), path)
                .remoteAddress(new InetSocketAddress(CLIENT_IP, 49152)).build());
    }

    private static GatewayFilterChain passingChain(MockServerWebExchange exchange) {
        return forwarded -> {
            assertThat(forwarded).isSameAs(exchange);
            forwarded.getResponse().setStatusCode(HttpStatus.NO_CONTENT);
            return forwarded.getResponse().setComplete();
        };
    }

    private static EdgeRateLimitProperties properties(boolean enabled) {
        var policy = new EdgeRateLimitProperties.Policy(2, 5);
        return new EdgeRateLimitProperties(enabled, 100, 300, "", policy, policy, policy, policy);
    }
}
