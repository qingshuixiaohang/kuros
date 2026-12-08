package com.kuros.kurosgateway.testsupport;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 进程内桩后端：模拟 kuros-backend / kuros-user 接收网关转发的请求（Q1 决策的"桩服务器"缝）。
 *
 * 选择 JDK 自带 HttpServer 而非 WireMock/MockWebServer：零额外依赖、启动毫秒级，
 * 且只需记录"收到了什么"并原样回显，断言的是转发链路本身而非桩的行为。
 * 具名构造（split-06）：多桩同场时响应头 X-Kuros-Stub 回带桩名，
 * 调用方据此判定"本次请求实际命中哪个服务"，与测试执行顺序无关。
 */
public final class StubBackend {

    public static final String STUB_JSON = "{\"source\":\"stub\",\"ok\":true}";
    public static final String STUB_HEADER = "X-Kuros-Stub";

    private final String name;
    private final int postStatus;
    private final AtomicInteger requestCount = new AtomicInteger();
    private HttpServer server;
    private volatile String lastMethod;
    private volatile String lastPath;
    private volatile String lastQuery;
    private volatile String lastCookie;
    private volatile String lastContentType;
    private volatile String lastBody;
    private volatile String lastRequestId;

    /** 默认桩名 backend：与历史单桩用法兼容（Nacos 发现测试等）。 */
    public StubBackend() {
        this("backend");
    }

    public StubBackend(String name) {
        this(name, 201);
    }

    public StubBackend(String name, int postStatus) {
        this.name = name;
        this.postStatus = postStatus;
    }

    public void start() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/", exchange -> {
            requestCount.incrementAndGet();
            lastMethod = exchange.getRequestMethod();
            lastPath = exchange.getRequestURI().getPath();
            lastQuery = exchange.getRequestURI().getRawQuery();
            lastCookie = exchange.getRequestHeaders().getFirst("Cookie");
            lastContentType = exchange.getRequestHeaders().getFirst("Content-Type");
            lastRequestId = exchange.getRequestHeaders().getFirst("X-Request-Id");
            byte[] requestBody = exchange.getRequestBody().readAllBytes();
            lastBody = new String(requestBody, StandardCharsets.UTF_8);

            // POST 回显请求体（模拟上传/提交类接口），GET 返回固定 JSON
            boolean isPost = "POST".equalsIgnoreCase(lastMethod);
            byte[] responseBody = isPost ? requestBody : STUB_JSON.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", isPost ? "text/plain" : "application/json");
            exchange.getResponseHeaders().set(STUB_HEADER, name);
            // 模拟各服务 CorsConfig 对真实跨域响应加的 ACAO（下游侧那一套）：
            // 网关 globalcors 也会加一套，两套并存即浏览器拒绝的重复头场景——
            // 去重过滤器的回归断言依赖桩复现这个下游行为
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "http://localhost:3000");
            exchange.sendResponseHeaders(isPost ? postStatus : 200, responseBody.length == 0 ? -1 : responseBody.length);
            if (responseBody.length > 0) {
                exchange.getResponseBody().write(responseBody);
            }
            exchange.close();
        });
        server.start();
    }

    public void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    public int requestCount() {
        return requestCount.get();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public String lastMethod() {
        return lastMethod;
    }

    public String lastPath() {
        return lastPath;
    }

    public String lastQuery() {
        return lastQuery;
    }

    public String lastCookie() {
        return lastCookie;
    }

    public String lastContentType() {
        return lastContentType;
    }

    public String lastBody() {
        return lastBody;
    }

    public String lastRequestId() {
        return lastRequestId;
    }

}
