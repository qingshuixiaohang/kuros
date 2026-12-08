package com.kuros.kurosgateway.ratelimit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;

import java.net.InetSocketAddress;

import static org.assertj.core.api.Assertions.assertThat;

class ClientIpResolverTest {

    private static final String FORWARDED_FOR = "X-Forwarded-For";

    @ParameterizedTest
    @ValueSource(strings = {"", "192.0.2.41"})
    void ignoresForwardedHeaderFromUntrustedPeer(String trustedProxies) {
        var request = MockServerHttpRequest.get("/")
                .remoteAddress(new InetSocketAddress("192.0.2.40", 49152))
                .header(FORWARDED_FOR, "203.0.113.77").build();

        assertThat(new ClientIpResolver(trustedProxies).resolve(request)).isEqualTo("192.0.2.40");
    }

    @Test
    void walksForwardedHeaderFromTheRightAcrossTrustedProxies() {
        var request = MockServerHttpRequest.get("/")
                .remoteAddress(new InetSocketAddress("192.0.2.40", 49152))
                .header(FORWARDED_FOR, "203.0.113.77, 198.51.100.17, , 192.0.2.41").build();

        assertThat(new ClientIpResolver(" 192.0.2.40, ,192.0.2.41 ").resolve(request)).isEqualTo("198.51.100.17");
    }

    @Test
    void matchesCompressedAndUppercaseIpv6AcrossTrustedProxies() {
        var request = MockServerHttpRequest.get("/")
                .remoteAddress(new InetSocketAddress("0:0:0:0:0:0:0:1", 49152))
                .header(FORWARDED_FOR, "198.51.100.7, 2001:db8::1").build();

        assertThat(new ClientIpResolver("::1,2001:DB8::1").resolve(request)).isEqualTo("198.51.100.7");
    }

    @Test
    void normalizesForwardedClientIpv6() {
        var request = MockServerHttpRequest.get("/")
                .remoteAddress(new InetSocketAddress("192.0.2.40", 49152))
                .header(FORWARDED_FOR, "2001:DB8::7").build();

        assertThat(new ClientIpResolver("192.0.2.40").resolve(request)).isEqualTo("2001:db8:0:0:0:0:0:7");
    }

    @Test
    void nullTrustedProxiesBehaveLikeAnEmptyList() {
        var request = MockServerHttpRequest.get("/")
                .remoteAddress(new InetSocketAddress("192.0.2.40", 49152))
                .header(FORWARDED_FOR, "203.0.113.77").build();
        var policy = new EdgeRateLimitProperties.Policy(2, 5);
        var properties = new EdgeRateLimitProperties(true, 100, 300, null, policy, policy, policy, policy);

        assertThat(properties.trustedProxies()).isEmpty();
        assertThat(new ClientIpResolver(properties).resolve(request)).isEqualTo("192.0.2.40");
        assertThat(new ClientIpResolver((String) null).resolve(request)).isEqualTo("192.0.2.40");
    }

    @Test
    void resolvesRepeatedHeaderFieldsAsOneChain() {
        var request = MockServerHttpRequest.get("/")
                .remoteAddress(new InetSocketAddress("192.0.2.40", 49152))
                .header(FORWARDED_FOR, "203.0.113.77", "198.51.100.17, 192.0.2.41", "192.0.2.42").build();

        assertThat(new ClientIpResolver("192.0.2.40,192.0.2.41,192.0.2.42").resolve(request))
                .isEqualTo("198.51.100.17");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " , , ", "192.0.2.41, ,192.0.2.40"})
    void fallsBackToPeerWhenHeaderContainsNoClient(String forwarded) {
        var request = MockServerHttpRequest.get("/")
                .remoteAddress(new InetSocketAddress("192.0.2.40", 49152))
                .header(FORWARDED_FOR, forwarded).build();

        assertThat(new ClientIpResolver("192.0.2.40,192.0.2.41").resolve(request)).isEqualTo("192.0.2.40");
    }

    @Test
    void usesUnresolvedPeerHostString() {
        var request = MockServerHttpRequest.get("/")
                .remoteAddress(InetSocketAddress.createUnresolved("peer.example", 49152))
                .header(FORWARDED_FOR, "203.0.113.77").build();

        assertThat(new ClientIpResolver("").resolve(request)).isEqualTo("peer.example");
    }

    @Test
    void missingPeerFallsBackToUnknown() {
        var request = MockServerHttpRequest.get("/").header(FORWARDED_FOR, "203.0.113.77").build();

        assertThat(new ClientIpResolver("203.0.113.77").resolve(request)).isEqualTo("unknown");
    }
}
