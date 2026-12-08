package com.kuros.kurosgateway.ratelimit;

import io.netty.util.NetUtil;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.Objects;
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
        this.trustedProxies = Arrays.stream(Objects.requireNonNullElse(trustedProxies, "").split(","))
                .map(ClientIpResolver::normalizeIp)
                .filter(proxy -> !proxy.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    public String resolve(ServerHttpRequest request) {
        InetSocketAddress remoteAddress = request.getRemoteAddress();
        if (remoteAddress == null) {
            return "unknown";
        }
        String peerIp = normalizeIp(remoteAddress.isUnresolved()
                ? remoteAddress.getHostString()
                : remoteAddress.getAddress().getHostAddress());
        if (!trustedProxies.contains(peerIp)) {
            return peerIp;
        }

        // Repeated header fields form one chain in wire order.
        for (String header : request.getHeaders().getOrEmpty(X_FORWARDED_FOR).reversed()) {
            String[] hops = header.split(",");
            for (int index = hops.length - 1; index >= 0; index--) {
                String hop = normalizeIp(hops[index]);
                if (!hop.isEmpty() && !trustedProxies.contains(hop)) {
                    return hop;
                }
            }
        }
        return peerIp;
    }

    private static String normalizeIp(String token) {
        String ip = token.trim();
        var address = NetUtil.createInetAddressFromIpAddressString(ip);
        return address == null ? ip : address.getHostAddress();
    }
}
