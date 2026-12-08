package com.kuros.kurosgateway.filter;

import com.kuros.kurosgateway.ratelimit.ClientIpResolver;
import com.kuros.kurosgateway.ratelimit.EdgeRateLimitProperties;
import com.kuros.kurosgateway.ratelimit.EdgeRateLimiter;
import com.kuros.kurosgateway.ratelimit.RateLimitGroup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;

@Component
public class EdgeRateLimitGlobalFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(EdgeRateLimitGlobalFilter.class);
    private static final MediaType JSON_UTF8 = new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8);
    private static final byte[] RATE_LIMITED_BODY =
            "{\"code\":\"RATE_LIMITED\",\"message\":\"请求过于频繁，请稍后再试\"}".getBytes(StandardCharsets.UTF_8);

    private final EdgeRateLimitProperties properties;
    private final ClientIpResolver clientIpResolver;
    private final EdgeRateLimiter rateLimiter;

    public EdgeRateLimitGlobalFilter(EdgeRateLimitProperties properties, ClientIpResolver clientIpResolver,
                                     EdgeRateLimiter rateLimiter) {
        this.properties = properties;
        this.clientIpResolver = clientIpResolver;
        this.rateLimiter = rateLimiter;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 1;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!properties.enabled()) {
            return chain.filter(exchange);
        }
        var request = exchange.getRequest();
        String rawPath = request.getURI().getRawPath();
        RateLimitGroup group = RateLimitGroup.resolve(request.getMethod(), rawPath);
        if (group == null) {
            return chain.filter(exchange);
        }
        String clientIp = clientIpResolver.resolve(request);
        EdgeRateLimiter.Decision decision = rateLimiter.tryAcquire(group, clientIp);
        if (decision.allowed()) {
            return chain.filter(exchange);
        }

        long retryAfter = decision.retryAfterSeconds();
        log.warn("request rate limited requestId={} group={} clientIp={} method={} path={} retryAfter={}",
                request.getHeaders().getFirst(RequestIdGlobalFilter.HEADER_NAME), group.metricTag(), clientIp,
                request.getMethod(), rawPath, retryAfter);
        var response = exchange.getResponse();
        response.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        response.getHeaders().setContentType(JSON_UTF8);
        response.getHeaders().setContentLength(RATE_LIMITED_BODY.length);
        response.getHeaders().set(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter));
        return response.writeWith(Mono.fromSupplier(() -> response.bufferFactory().wrap(RATE_LIMITED_BODY)));
    }
}
