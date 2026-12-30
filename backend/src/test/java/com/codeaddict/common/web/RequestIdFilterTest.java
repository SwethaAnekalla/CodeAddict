package com.codeaddict.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

class RequestIdFilterTest {

    private final RequestIdFilter filter = new RequestIdFilter();

    @Test
    void generatesServerSideIdIgnoresClientHeaderAndCleansUp() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/auth/me");
        request.addHeader(ApiErrorResponse.HEADER_NAME, "client-supplied-id");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> mdcInside = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> {
            mdcInside.set(MDC.get(RequestIdFilter.MDC_KEY));
            assertThat(req.getAttribute(ApiErrorResponse.REQUEST_ATTRIBUTE)).isEqualTo(mdcInside.get());
            assertThat(response.getHeader(ApiErrorResponse.HEADER_NAME)).isEqualTo(mdcInside.get());
        });

        assertThat(mdcInside.get()).matches("req_[0-9a-f]{32}");
        assertThat(response.getHeader(ApiErrorResponse.HEADER_NAME)).isEqualTo(mdcInside.get());
        assertThat(response.getHeaders(ApiErrorResponse.HEADER_NAME)).hasSize(1);
        assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isNull();
        assertThat(request.getAttribute(ApiErrorResponse.REQUEST_ATTRIBUTE)).isNull();
    }

    @Test
    void registeredAsSingleHighestPrecedenceComponent() {
        assertThat(OncePerRequestFilter.class.isAssignableFrom(RequestIdFilter.class)).isTrue();
        assertThat(RequestIdFilter.class.getAnnotation(Component.class)).isNotNull();
        Order order = RequestIdFilter.class.getAnnotation(Order.class);
        assertThat(order).isNotNull();
        assertThat(order.value()).isEqualTo(Ordered.HIGHEST_PRECEDENCE);
    }

    @Test
    void errorWriterMatchesHeaderAndFallsBackWhenFilterWasAbsent() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/auth/me");
        MockHttpServletResponse response = new MockHttpServletResponse();

        ApiErrorResponse.write(request, response, new ObjectMapper(), HttpStatus.UNAUTHORIZED,
                "AUTHENTICATION_REQUIRED", "Authentication required", null);

        String requestId = response.getHeader(ApiErrorResponse.HEADER_NAME);
        assertThat(requestId).matches("req_[0-9a-f]{32}");
        assertThat(response.getContentAsString())
                .contains("\"request_id\":\"" + requestId + "\"")
                .contains("\"code\":\"AUTHENTICATION_REQUIRED\"");
    }
}
