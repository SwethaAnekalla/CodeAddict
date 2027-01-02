package com.codeaddict.auth.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codeaddict.auth.config.RateLimitProperties;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ClientIpResolverTest {

    @Test
    void noTrustedProxiesIgnoresAllForwardedHeaders() {
        ClientIpResolver resolver = new ClientIpResolver(new RateLimitProperties());
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        request.setRemoteAddr("198.51.100.7");
        request.addHeader("X-Forwarded-For", "1.2.3.4, 10.0.0.1");
        request.addHeader("X-Real-IP", "5.6.7.8");
        request.addHeader("Forwarded", "for=9.9.9.9");

        assertThat(resolver.resolve(request)).isEqualTo("198.51.100.7");
    }

    @Test
    void untrustedPeerIsNotAllowedToSupplyXForwardedFor() {
        RateLimitProperties props = new RateLimitProperties();
        props.setTrustedProxies(List.of("10.0.0.0/8"));
        ClientIpResolver resolver = new ClientIpResolver(props);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        request.setRemoteAddr("198.51.100.7");
        request.addHeader("X-Forwarded-For", "203.0.113.99");

        assertThat(resolver.resolve(request)).isEqualTo("198.51.100.7");
    }

    @Test
    void trustedPeerUsesFirstUntrustedAddressFromRightIgnoringAttackerPrependedValues() {
        RateLimitProperties props = new RateLimitProperties();
        props.setTrustedProxies(List.of("10.0.0.0/8", "192.168.0.0/16"));
        ClientIpResolver resolver = new ClientIpResolver(props);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        request.setRemoteAddr("192.168.1.10");
        request.addHeader("X-Forwarded-For", "6.6.6.6, 1.1.1.1, 203.0.113.42, 10.0.0.5");

        assertThat(resolver.resolve(request)).isEqualTo("203.0.113.42");
    }

    @Test
    void trustedPeerFallsBackToPeerWhenXffMissingBlankInvalidOrAllTrusted() {
        RateLimitProperties props = new RateLimitProperties();
        props.setTrustedProxies(List.of("10.0.0.0/8"));
        ClientIpResolver resolver = new ClientIpResolver(props);

        assertThat(resolver.resolve(request("10.0.0.2", null))).isEqualTo("10.0.0.2");
        assertThat(resolver.resolve(request("10.0.0.2", "   "))).isEqualTo("10.0.0.2");
        assertThat(resolver.resolve(request("10.0.0.2", "not-an-ip"))).isEqualTo("10.0.0.2");
        assertThat(resolver.resolve(request("10.0.0.2", "10.0.0.8, garbage"))).isEqualTo("10.0.0.2");
        assertThat(resolver.resolve(request("10.0.0.2", "10.0.0.8, 10.0.0.9"))).isEqualTo("10.0.0.2");
    }

    @Test
    void supportsExactIpv4Ipv6AndCidrPrefixes() throws Exception {
        RateLimitProperties props = new RateLimitProperties();
        props.setTrustedProxies(List.of("127.0.0.1", "2001:db8:1::/48", "192.168.1.128/25"));
        ClientIpResolver resolver = new ClientIpResolver(props);

        assertThat(resolver.resolve(request("127.0.0.1", "198.51.100.10"))).isEqualTo("198.51.100.10");
        assertThat(resolver.resolve(request("127.0.0.2", "198.51.100.10"))).isEqualTo("127.0.0.2");
        assertThat(resolver.resolve(request("2001:db8:1::5", "2001:db8:abcd::9")))
                .isEqualTo(canonical("2001:db8:abcd::9"));
        assertThat(resolver.resolve(request("2001:db9::5", "203.0.113.10"))).isEqualTo(canonical("2001:db9::5"));
        assertThat(resolver.resolve(request("192.168.1.200", "203.0.113.11"))).isEqualTo("203.0.113.11");
        assertThat(resolver.resolve(request("192.168.1.100", "203.0.113.11"))).isEqualTo("192.168.1.100");
    }

    private static String canonical(String ip) throws Exception {
        return java.net.InetAddress.getByName(ip).getHostAddress();
    }

    @Test
    void handlesIpv4MappedIpv6AndBracketedIpv6XffHops() throws Exception {
        RateLimitProperties props = new RateLimitProperties();
        props.setTrustedProxies(List.of("2001:db8:1::/48"));
        ClientIpResolver resolver = new ClientIpResolver(props);

        assertThat(resolver.resolve(request("::ffff:10.0.0.5", "2001:db8:abcd::9")))
                .isEqualTo("::ffff:10.0.0.5");
        assertThat(resolver.resolve(request("2001:db8:1::5", "[2001:db8:abcd::9]")))
                .isEqualTo(canonical("2001:db8:abcd::9"));
    }

    @Test
    void ipv6CidrDoesNotMatchIpv4PeerAndCidrHostBitsAreMasked() {
        RateLimitProperties props = new RateLimitProperties();
        props.setTrustedProxies(List.of("2001:db8:1::/48", "10.0.0.5/8"));
        ClientIpResolver resolver = new ClientIpResolver(props);

        assertThat(resolver.resolve(request("192.0.2.10", "203.0.113.7")))
                .isEqualTo("192.0.2.10");
        assertThat(resolver.resolve(request("10.200.1.2", "203.0.113.7")))
                .isEqualTo("203.0.113.7");
        assertThat(resolver.resolve(request("::ffff:10.0.0.5", "203.0.113.7")))
                .isEqualTo("::ffff:10.0.0.5");
    }

    @Test
    void rejectsInvalidTrustedProxyConfigurationAtStartup() {
        RateLimitProperties invalid = new RateLimitProperties();
        invalid.setTrustedProxies(List.of("10.0.0.0/33"));
        assertThatThrownBy(() -> new ClientIpResolver(invalid))
                .isInstanceOf(IllegalArgumentException.class);

        invalid.setTrustedProxies(List.of("999.1.1.1"));
        assertThatThrownBy(() -> new ClientIpResolver(invalid))
                .isInstanceOf(IllegalArgumentException.class);

        invalid.setTrustedProxies(List.of("10.0.0.0/abc"));
        assertThatThrownBy(() -> new ClientIpResolver(invalid))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static MockHttpServletRequest request(String remoteAddr, String xff) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        request.setRemoteAddr(remoteAddr);
        if (xff != null) {
            request.addHeader("X-Forwarded-For", xff);
        }
        return request;
    }
}
