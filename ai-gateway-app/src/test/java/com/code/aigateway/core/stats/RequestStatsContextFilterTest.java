package com.code.aigateway.core.stats;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 统计上下文过滤器的路径范围：网关转发路径与 Playground 需要上下文，其余管理后台路径不需要。
 */
class RequestStatsContextFilterTest {

    private final ActiveRequestTracker tracker = new ActiveRequestTracker();
    private final RequestStatsContextFilter filter = new RequestStatsContextFilter(tracker);

    private RequestStatsContext filterAndGet(String path) {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(HttpMethod.POST, path).build());
        AtomicReference<RequestStatsContext> seen = new AtomicReference<>();
        filter.filter(exchange, ex -> {
            seen.set(ex.getAttribute(RequestStatsContext.ATTRIBUTE_KEY));
            return Mono.empty();
        }).block();
        return seen.get();
    }

    @Test
    @DisplayName("网关转发路径创建统计上下文")
    void createsContextForGatewayPaths() {
        assertThat(filterAndGet("/v1/chat/completions")).isNotNull();
        assertThat(filterAndGet("/v1beta/models/gemini:generateContent")).isNotNull();
    }

    @Test
    @DisplayName("Playground 路径创建统计上下文并记录请求路径")
    void createsContextForPlayground() {
        RequestStatsContext context = filterAndGet("/admin/playground/stream");

        assertThat(context).isNotNull();
        assertThat(context.getRequestPath()).isEqualTo("/admin/playground/stream");
        assertThat(context.getHttpMethod()).isEqualTo("POST");
    }

    @Test
    @DisplayName("其余管理后台路径不创建统计上下文")
    void skipsOtherAdminPaths() {
        assertThat(filterAndGet("/admin/provider-config/list")).isNull();
        assertThat(filterAndGet("/admin/playground")).isNull();
        assertThat(filterAndGet("/actuator/health")).isNull();
    }
}
