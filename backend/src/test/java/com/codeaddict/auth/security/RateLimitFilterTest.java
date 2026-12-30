package com.codeaddict.auth.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.codeaddict.auth.config.RateLimitProperties;
import com.codeaddict.auth.service.IpRateLimiter;
import com.codeaddict.auth.web.AuthController;
import com.codeaddict.auth.web.dto.LoginRequest;
import com.codeaddict.auth.web.dto.RegisterRequest;
import com.codeaddict.common.util.MutableClock;
import com.codeaddict.common.web.ApiErrorResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import jakarta.validation.Valid;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

class RateLimitFilterTest {

    private RateLimitProperties properties;
    private MutableClock clock;
    private IpRateLimiter limiter;
    private SpyAuthController controller;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        properties = new RateLimitProperties();
        clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        rebuildMvc();
    }

    private void rebuildMvc() {
        limiter = new IpRateLimiter(properties, clock);
        ClientIpResolver resolver = new ClientIpResolver(properties);
        RateLimitFilter filter = new RateLimitFilter(limiter, resolver, new ObjectMapper());
        controller = spy(new SpyAuthController());
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(filter)
                .build();
    }

    @Test
    void loginLimitRejectsTwentyFirstRequestWithStandardEnvelopeBeforeController() throws Exception {
        String url = AuthController.BASE_PATH + "/login";
        for (int i = 1; i <= 20; i++) {
            mockMvc.perform(post(url)
                            .with(request -> {
                                request.setRemoteAddr("203.0.113.1");
                                return request;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"a@example.com\",\"password\":\"Passw0rd123\"}"))
                    .andExpect(status().isOk());
        }

        MvcResult result = mockMvc.perform(post(url)
                        .with(request -> {
                            request.setRemoteAddr("203.0.113.1");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@example.com\",\"password\":\"Passw0rd123\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.error.message").isNotEmpty())
                .andExpect(jsonPath("$.error.request_id").value(Matchers.matchesPattern("req_[0-9a-f]{32}")))
                .andExpect(jsonPath("$.error.retry_after_seconds").value(60))
                .andExpect(header().string("Retry-After", "60"))
                .andReturn();
        assertThat(result.getResponse().getHeader(ApiErrorResponse.HEADER_NAME))
                .isEqualTo(new ObjectMapper().readTree(result.getResponse().getContentAsString())
                        .at("/error/request_id").asText());

        mockMvc.perform(post(url)
                        .with(request -> {
                            request.setRemoteAddr("203.0.113.2");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@example.com\",\"password\":\"Passw0rd123\"}"))
                .andExpect(status().isOk());

        verify(controller, times(21)).login(any());
    }

    @Test
    void spoofedXForwardedForDoesNotBypassLimitForUntrustedPeer() throws Exception {
        String url = AuthController.BASE_PATH + "/login";
        for (int i = 1; i <= 20; i++) {
            final int index = i;
            mockMvc.perform(post(url)
                            .header("X-Forwarded-For", "10.0.0." + index)
                            .header("X-Real-IP", "192.0.2." + index)
                            .with(request -> {
                                request.setRemoteAddr("198.51.100.55");
                                return request;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"a@example.com\",\"password\":\"Passw0rd123\"}"))
                    .andExpect(status().isOk());
        }

        mockMvc.perform(post(url)
                        .header("X-Forwarded-For", "10.99.99.99")
                        .with(request -> {
                            request.setRemoteAddr("198.51.100.55");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@example.com\",\"password\":\"Passw0rd123\"}"))
                .andExpect(status().isTooManyRequests());
        verify(controller, times(20)).login(any());
    }

    @Test
    void trustedProxyXffSeparatesRealClientsAndIgnoresSpoofedPrefix() throws Exception {
        properties.setTrustedProxies(List.of("10.0.0.0/8"));
        rebuildMvc();
        String url = AuthController.BASE_PATH + "/login";

        for (int i = 1; i <= 20; i++) {
            mockMvc.perform(post(url)
                            .header("X-Forwarded-For", "192.0.2." + i + ", 203.0.113.50")
                            .with(request -> {
                                request.setRemoteAddr("10.0.0.1");
                                return request;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"a@example.com\",\"password\":\"Passw0rd123\"}"))
                    .andExpect(status().isOk());
        }

        mockMvc.perform(post(url)
                        .header("X-Forwarded-For", "192.0.2.200, 203.0.113.50")
                        .with(request -> {
                            request.setRemoteAddr("10.0.0.1");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@example.com\",\"password\":\"Passw0rd123\"}"))
                .andExpect(status().isTooManyRequests());

        mockMvc.perform(post(url)
                        .header("X-Forwarded-For", "203.0.113.51")
                        .with(request -> {
                            request.setRemoteAddr("10.0.0.1");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@example.com\",\"password\":\"Passw0rd123\"}"))
                .andExpect(status().isOk());

        verify(controller, times(21)).login(any());
    }

    @Test
    void registrationLimitRejectsSixthAttemptBeforeValidationAndAllowsOtherIp() throws Exception {
        String registerUrl = AuthController.BASE_PATH + "/register";
        for (int i = 1; i <= 3; i++) {
            mockMvc.perform(post(registerUrl)
                            .with(request -> {
                                request.setRemoteAddr("198.51.100.70");
                                return request;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"User\"}"))
                    .andExpect(status().isBadRequest());
        }
        for (int i = 4; i <= 5; i++) {
            mockMvc.perform(post(registerUrl)
                            .with(request -> {
                                request.setRemoteAddr("198.51.100.70");
                                return request;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(validRegisterBody("user" + i + "@example.com")))
                    .andExpect(status().isCreated());
        }

        mockMvc.perform(post(registerUrl)
                        .with(request -> {
                            request.setRemoteAddr("198.51.100.70");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validRegisterBody("sixth@example.com")))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.code").value("RATE_LIMITED"))
                .andExpect(result -> assertThat(result.getResponse().getHeader("Retry-After")).isEqualTo("3600"));

        verify(controller, times(2)).register(any());

        mockMvc.perform(post(registerUrl)
                        .with(request -> {
                            request.setRemoteAddr("198.51.100.71");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validRegisterBody("other@example.com")))
                .andExpect(status().isCreated());

        mockMvc.perform(post(AuthController.BASE_PATH + "/login")
                        .with(request -> {
                            request.setRemoteAddr("198.51.100.70");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@example.com\",\"password\":\"Passw0rd123\"}"))
                .andExpect(status().isOk());

        clock.advance(Duration.ofHours(1));
        mockMvc.perform(post(registerUrl)
                        .with(request -> {
                            request.setRemoteAddr("198.51.100.70");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validRegisterBody("afterhour@example.com")))
                .andExpect(status().isCreated());

        verify(controller, times(4)).register(any());
    }

    @Test
    void nonAuthEndpointsAndNonPostRequestsAreNotRateLimited() throws Exception {
        for (int i = 1; i <= 30; i++) {
            mockMvc.perform(get(AuthController.BASE_PATH + "/csrf"))
                    .andExpect(status().isOk());
            mockMvc.perform(options(AuthController.BASE_PATH + "/login"))
                    .andExpect(result -> assertThat(result.getResponse().getStatus()).isNotEqualTo(429));
        }
    }

    @Test
    void percentEncodedLoginVariantsShareLoginBucketFromSameIp() throws Exception {
        String[] encodedPaths = {
                AuthController.BASE_PATH + "/%6cogin",
                AuthController.BASE_PATH + "/l%6fgin",
                AuthController.BASE_PATH + "/lo%67in",
                AuthController.BASE_PATH + "/logi%6e",
                AuthController.BASE_PATH + "/%6Cogin"
        };
        for (int i = 0; i < 20; i++) {
            URI uri = URI.create(encodedPaths[i % encodedPaths.length]);
            mockMvc.perform(post(uri)
                            .with(request -> {
                                assertThat(request.getRequestURI()).contains("%");
                                request.setRemoteAddr("203.0.113.80");
                                return request;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"a@example.com\",\"password\":\"Passw0rd123\"}"))
                    .andExpect(status().isOk());
        }

        mockMvc.perform(post(URI.create(AuthController.BASE_PATH + "/%6Cogin"))
                        .with(request -> {
                            request.setRemoteAddr("203.0.113.80");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@example.com\",\"password\":\"Passw0rd123\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.code").value("RATE_LIMITED"));

        mockMvc.perform(post(AuthController.BASE_PATH + "/login")
                        .with(request -> {
                            request.setRemoteAddr("203.0.113.80");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@example.com\",\"password\":\"Passw0rd123\"}"))
                .andExpect(status().isTooManyRequests());

        verify(controller, times(20)).login(any());
    }

    @Test
    void percentEncodedRegisterVariantsShareRegistrationBucketFromSameIp() throws Exception {
        String[] encodedPaths = {
                AuthController.BASE_PATH + "/registe%72",
                AuthController.BASE_PATH + "/%72egister",
                AuthController.BASE_PATH + "/r%65gister",
                AuthController.BASE_PATH + "/reg%69ster",
                AuthController.BASE_PATH + "/regist%65r"
        };
        for (int i = 0; i < 5; i++) {
            URI uri = URI.create(encodedPaths[i]);
            mockMvc.perform(post(uri)
                            .with(request -> {
                                assertThat(request.getRequestURI()).contains("%");
                                request.setRemoteAddr("198.51.100.80");
                                return request;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(validRegisterBody("encoded" + i + "@example.com")))
                    .andExpect(status().isCreated());
        }

        mockMvc.perform(post(URI.create(AuthController.BASE_PATH + "/registe%72"))
                        .with(request -> {
                            request.setRemoteAddr("198.51.100.80");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validRegisterBody("sixth-encoded@example.com")))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.code").value("RATE_LIMITED"));

        verify(controller, times(5)).register(any());
    }

    @Test
    void nullOrBlankRemoteAddrSharesUnknownFallbackBucket() throws Exception {
        String url = AuthController.BASE_PATH + "/login";
        String body = "{\"email\":\"a@example.com\",\"password\":\"Passw0rd123\"}";
        for (int i = 1; i <= 20; i++) {
            final int index = i;
            mockMvc.perform(post(url)
                            .with(request -> {
                                request.setRemoteAddr(index % 2 == 0 ? null : "   ");
                                return request;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isOk());
        }

        mockMvc.perform(post(url)
                        .with(request -> {
                            request.setRemoteAddr(null);
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.code").value("RATE_LIMITED"));

        verify(controller, times(20)).login(any());
    }

    @Test
    void trailingSlashAndOtherMethodsOnAuthPathsAreNotRateLimitedAsLogin() throws Exception {
        for (int i = 1; i <= 25; i++) {
            mockMvc.perform(post(URI.create(AuthController.BASE_PATH + "/login/"))
                            .with(request -> {
                                request.setRemoteAddr("203.0.113.90");
                                return request;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"a@example.com\",\"password\":\"Passw0rd123\"}"))
                    .andExpect(result -> assertThat(result.getResponse().getStatus()).isNotEqualTo(429));
            mockMvc.perform(get(URI.create(AuthController.BASE_PATH + "/%6cogin"))
                            .with(request -> {
                                request.setRemoteAddr("203.0.113.90");
                                return request;
                            }))
                    .andExpect(status().isMethodNotAllowed());
        }
    }

    private static String validRegisterBody(String email) {
        return """
                {"name":"Valid User","email":"%s","password":"Passw0rd123","privacyNoticeAccepted":true}
                """.formatted(email);
    }

    @RestController
    static class SpyAuthController {

        @GetMapping(AuthController.BASE_PATH + "/csrf")
        ResponseEntity<Map<String, String>> csrf() {
            return ResponseEntity.ok(Map.of("csrfToken", "token"));
        }

        @PostMapping(AuthController.BASE_PATH + "/login")
        ResponseEntity<Map<String, Object>> login(@Valid @RequestBody LoginRequest request) {
            return ResponseEntity.ok(Map.of("status", "handled"));
        }

        @PostMapping(AuthController.BASE_PATH + "/register")
        ResponseEntity<Map<String, Object>> register(@Valid @RequestBody RegisterRequest request) {
            return ResponseEntity.status(201).body(Map.of("status", "created"));
        }
    }
}
