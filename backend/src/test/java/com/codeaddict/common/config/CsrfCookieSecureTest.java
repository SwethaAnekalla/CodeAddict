package com.codeaddict.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.codeaddict.auth.config.CookieProperties;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.DefaultCsrfToken;

class CsrfCookieSecureTest {

    @Test
    void httpsRequestGetsSecureCookieWithoutCookieSecureProperty() {
        CsrfTokenRepository repository = new SecurityConfig().csrfTokenRepository(new CookieProperties());
        MockHttpServletRequest request = secureRequest(true);
        MockHttpServletResponse response = new MockHttpServletResponse();

        repository.saveToken(token(), request, response);

        String setCookie = response.getHeader("Set-Cookie");
        assertThat(setCookie).contains("XSRF-TOKEN=").contains("Secure").doesNotContain("HttpOnly");
        assertSameSiteLax(response.getCookie("XSRF-TOKEN"));
    }

    @Test
    void localHttpRequestWithoutCookieSecurePropertyIsNotSecure() {
        CsrfTokenRepository repository = new SecurityConfig().csrfTokenRepository(new CookieProperties());
        MockHttpServletRequest request = secureRequest(false);
        MockHttpServletResponse response = new MockHttpServletResponse();

        repository.saveToken(token(), request, response);

        String setCookie = response.getHeader("Set-Cookie");
        assertThat(setCookie).contains("XSRF-TOKEN=").doesNotContain("Secure").doesNotContain("HttpOnly");
        assertSameSiteLax(response.getCookie("XSRF-TOKEN"));
    }

    @Test
    void cookieSecurePropertyForcesSecureCookieEvenForPlainHttpRequest() {
        CookieProperties properties = new CookieProperties();
        properties.setSecure(true);
        CsrfTokenRepository repository = new SecurityConfig().csrfTokenRepository(properties);
        MockHttpServletRequest request = secureRequest(false);
        MockHttpServletResponse response = new MockHttpServletResponse();

        repository.saveToken(token(), request, response);

        assertThat(response.getHeader("Set-Cookie")).contains("XSRF-TOKEN=").contains("Secure");
        assertSameSiteLax(response.getCookie("XSRF-TOKEN"));
    }

    private static void assertSameSiteLax(Cookie cookie) {
        assertThat(cookie).isNotNull();
        assertThat(cookie.getAttribute("SameSite")).isEqualTo("Lax");
    }

    private static MockHttpServletRequest secureRequest(boolean secure) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/auth/csrf");
        request.setSecure(secure);
        return request;
    }

    private static CsrfToken token() {
        return new DefaultCsrfToken("X-XSRF-TOKEN", "_csrf", "test-token-value");
    }
}
