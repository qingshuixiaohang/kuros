package com.kuros.kurosgateway.routing;

import com.kuros.kurosgateway.testsupport.StubBackend;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.rate-limit.enabled=true",
        "app.rate-limit.trusted-proxies=",
        "app.rate-limit.auth-write.burst=2",
        "app.rate-limit.auth-write.permits-per-second=0.1",
        "app.rate-limit.read.burst=3",
        "app.rate-limit.read.permits-per-second=0.1"
})
class EdgeRateLimitIntegrationTest {

    private static final String ORIGIN = "http://localhost:3000";
    private static final String LOGIN = "/api/v1/auth/login";
    private static final StubBackend BACKEND = new StubBackend();
    private static final StubBackend USER = new StubBackend("user", 200);

    static {
        BACKEND.start();
        USER.start();
    }

    @AfterAll
    static void stopStubs() {
        BACKEND.stop();
        USER.stop();
    }

    @DynamicPropertySource
    static void routingProperties(DynamicPropertyRegistry registry) {
        registry.add("app.routes.backend-uri", () -> "http://127.0.0.1:" + BACKEND.port());
        registry.add("app.routes.user-uri", () -> "http://127.0.0.1:" + USER.port());
    }

    @Autowired
    private Environment environment;

    @Test
    void rejectsThirdLoginAtGatewayAndPreservesCorsRequestIdAndOtherGroups() throws Exception {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            var bodyHandler = HttpResponse.BodyHandlers.ofString();

            for (int count = 1; count <= 2; count++) {
                var allowed = client.send(login(LOGIN, "203.0.113." + count), bodyHandler);
                assertThat(allowed.statusCode()).isEqualTo(200);
                assertThat(allowed.headers().allValues(StubBackend.STUB_HEADER)).containsExactly("user");
                assertThat(allowed.body()).isEqualTo("login-payload");
                assertThat(USER.requestCount()).isEqualTo(count);
            }

            var limited = client.send(login(LOGIN, "203.0.113.3"), bodyHandler);
            assertThat(limited.statusCode()).isEqualTo(429);
            assertThat(USER.requestCount()).isEqualTo(2);
            assertThat(limited.body()).isEqualTo("{\"code\":\"RATE_LIMITED\",\"message\":\"请求过于频繁，请稍后再试\"}");
            assertThat(limited.headers().allValues("Content-Type")).containsExactly("application/json;charset=UTF-8");
            assertThat(limited.headers().firstValueAsLong("Content-Length").orElseThrow())
                    .isEqualTo(limited.body().getBytes(StandardCharsets.UTF_8).length);
            assertThat(limited.headers().firstValueAsLong("Retry-After").orElseThrow()).isGreaterThanOrEqualTo(1);
            assertThat(limited.headers().allValues("X-Request-Id")).singleElement().asString().matches(
                    "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
            assertThat(limited.headers().allValues("Access-Control-Allow-Origin")).containsExactly(ORIGIN);
            assertThat(limited.headers().allValues("Access-Control-Allow-Credentials")).containsExactly("true");
            var exposedHeaders = limited.headers().allValues("Access-Control-Expose-Headers").stream()
                    .flatMap(value -> Arrays.stream(value.split(","))).map(String::trim).toList();
            assertThat(exposedHeaders).contains("X-XSRF-TOKEN", "Retry-After", "X-Request-Id");

            for (String path : List.of("/%61pi/v1/auth/login", "/api/v1/%61uth/login")) {
                var encodedLogin = client.send(login(path, "203.0.113.3"), bodyHandler);
                assertThat(encodedLogin.statusCode()).as("status for %s", path).isEqualTo(429);
                assertThat(encodedLogin.body()).isEqualTo(limited.body());
            }
            assertThat(USER.requestCount()).isEqualTo(2);
            assertThat(BACKEND.requestCount()).isZero();

            var preflight = request(LOGIN).method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                    .header("Origin", ORIGIN).header("Access-Control-Request-Method", "POST").build();
            assertThat(client.send(preflight, bodyHandler).statusCode()).isEqualTo(200);
            assertThat(USER.requestCount()).isEqualTo(2);

            var health = client.send(request("/actuator/health").GET().build(), bodyHandler);
            assertThat(health.statusCode()).isEqualTo(200);
            assertThat(health.headers().allValues(StubBackend.STUB_HEADER)).isEmpty();

            var posts = client.send(request("/api/v1/posts").GET().build(), bodyHandler);
            assertThat(posts.statusCode()).isEqualTo(200);
            assertThat(posts.headers().allValues(StubBackend.STUB_HEADER)).containsExactly("backend");
        }
    }

    private HttpRequest login(String path, String forwardedIp) {
        return request(path).header("Origin", ORIGIN).header("X-Forwarded-For", forwardedIp)
                .POST(HttpRequest.BodyPublishers.ofString("login-payload")).build();
    }

    private HttpRequest.Builder request(String path) {
        String port = environment.getRequiredProperty("local.server.port");
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(5));
    }
}
