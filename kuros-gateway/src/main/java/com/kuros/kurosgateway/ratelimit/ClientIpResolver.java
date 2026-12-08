package com.kuros.kurosgateway.ratelimit;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class ClientIpResolver {

    private static final String X_FORWARDED_FOR = "X-Forwarded-For";
    private final Set<String> trustedProxies;

    @Autowired
    public ClientIpResolver(EdgeRateLimitProperties properties) {
        this(properties.trustedProxies());
    }

    ClientIpResolver(String trustedProxies) {
        this.trustedProxies = Arrays.stream(trustedProxies.split(","))
                .map(String::trim)
                .filter(proxy -> !proxy.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    public String resolve(ServerHttpRequest request) {
        InetSocketAddress remoteAddress = request.getRemoteAddress();
        if (remoteAddress == null) {
            return "unknown";
        }
        String peerIp = remoteAddress.isUnresolved()
                ? remoteAddress.getHostString()
                : remoteAddress.getAddress().getHostAddress();
        if (!trustedProxies.contains(peerIp)) {
            return peerIp;
        }

        // Repeated header fields form one chain in wire order.
        for (String header : request.getHeaders().getOrEmpty(X_FORWARDED_FOR).reversed()) {
            String[] hops = header.split(",");
            for (int index = hops.length - 1; index >= 0; index--) {
                String hop = hops[index].trim();
                if (!hop.isEmpty() && !trustedProxies.contains(hop)) {
                    return hop;
                }
            }
        }
        return peerIp;
    }
}
