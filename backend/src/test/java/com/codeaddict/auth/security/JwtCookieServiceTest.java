package com.codeaddict.auth.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.codeaddict.auth.config.CookieProperties;
import com.codeaddict.auth.config.JwtProperties;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class JwtCookieServiceTest {

    private static String setCookieHeader(boolean configSecure, boolean requestSecure,
                                          boolean clear) {
        JwtProperties jwtProperties = new JwtProperties();
        jwtProperties.setSecret("test-secret-key-at-least-32-chars-long");
        jwtProperties.setExpirationMs(3600000L);
        CookieProperties cookieProperties = new CookieProperties();
        cookieProperties.setSecure(configSecure);
        cookieProperties.setSameSite("Lax");
        JwtCookieService service = new JwtCookieService(jwtProperties, cookieProperties);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSecure(requestSecure);
        MockHttpServletResponse response = new MockHttpServletResponse();
        if (clear) {
            service.clearCookie(request, response);
        } else {
            service.setCookie(request, response, "header.payload.signature");
        }
        return response.getHeader(HttpHeaders.SET_COOKIE);
    }

    @Test
    void httpsRequestSetsSecureHttpOnlySameSiteLaxCookieByDefault() {
        String cookie = setCookieHeader(false, true, false);

        assertThat(cookie).startsWith("codeaddict_token=header.payload.signature;");
        assertThat(cookie).contains("Path=/", "Max-Age=3600", "Secure", "HttpOnly", "SameSite=Lax");
    }

    @Test
    void plainHttpWithoutCookieSecureDoesNotMarkJwtCookieSecure() {
        String cookie = setCookieHeader(false, false, false);

        assertThat(cookie).contains("HttpOnly", "SameSite=Lax").doesNotContain("Secure");
    }

    @Test
    void cookieSecurePropertyForcesSecureAttributeOverPlainHttp() {
        String cookie = setCookieHeader(true, false, false);

        assertThat(cookie).contains("Secure", "HttpOnly", "SameSite=Lax");
    }

    @Test
    void clearCookiePreservesSecureAttributeOnHttps() {
        String cookie = setCookieHeader(false, true, true);

        assertThat(cookie).startsWith("codeaddict_token=;");
        assertThat(cookie).contains("Max-Age=0", "Secure", "HttpOnly", "SameSite=Lax");
    }
}
