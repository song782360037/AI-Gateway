package com.code.aigateway.admin.controller;

import com.code.aigateway.common.result.R;
import com.code.aigateway.core.protocol.OpenAiChatProtocolAdapter;
import com.code.aigateway.core.service.ChatGatewayService;
import com.code.aigateway.core.stats.RequestStatsContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Playground 接口切片测试：验证 SSE 透传、归因事件与 R 包装。
 */
class AdminPlaygroundControllerTest {

    private ChatGatewayService chatGatewayService;
    private WebTestClient webTestClient;

    @BeforeEach
    void setUp() {
        chatGatewayService = mock(ChatGatewayService.class);
        AdminPlaygroundController controller = new AdminPlaygroundController(
                chatGatewayService, mock(OpenAiChatProtocolAdapter.class), new ObjectMapper());

        // 模拟 RequestStatsContextFilter 已创建统计上下文
        webTestClient = WebTestClient.bindToController(controller)
                .webFilter((exchange, chain) -> {
                    RequestStatsContext context = new RequestStatsContext();
                    context.setCorrelationId("req-playground-1");
                    context.setStartTimeMs(System.currentTimeMillis());
                    exchange.getAttributes().put(RequestStatsContext.ATTRIBUTE_KEY, context);
                    return chain.filter(exchange);
                })
                .build();
    }

    @Test
    @DisplayName("流式：透传网关 SSE 事件，并在末尾追加归因事件")
    void stream_appendsMetaEvent() {
        when(chatGatewayService.streamChat(any(), any(), any())).thenAnswer(invocation -> {
            RequestStatsContext ctx = invocation.getArgument(2);
            ctx.setFinalProviderCode("openai-main");
            ctx.setFinalProviderType("OPENAI");
            ctx.setFinalTargetModel("gpt-4o-mini");
            ctx.setProviderApiKeyMasked("sk-abcdef***wxyz");
            return Flux.just(
                    ServerSentEvent.builder("{\"choices\":[{\"delta\":{\"content\":\"Hi\"}}]}").build(),
                    ServerSentEvent.builder("[DONE]").build());
        });

        String body = webTestClient.post()
                .uri("/admin/playground/stream")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"model\":\"gpt-4o-mini\","
                        + "\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}],\"stream\":true}")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        assertThat(body)
                .contains("data:{\"choices\":[{\"delta\":{\"content\":\"Hi\"}}]}")
                .contains("data:[DONE]")
                .contains("event:" + AdminPlaygroundController.META_EVENT)
                .contains("\"requestId\":\"req-playground-1\"")
                .contains("\"providerCode\":\"openai-main\"")
                .contains("\"targetModel\":\"gpt-4o-mini\"")
                .contains("\"providerApiKeyMasked\":\"sk-abcdef***wxyz\"");
        // 归因事件必须是最后一个事件
        assertThat(body.indexOf("event:" + AdminPlaygroundController.META_EVENT))
                .isGreaterThan(body.indexOf("data:[DONE]"));

        // 统计上下文被绑定到请求 DTO
        ArgumentCaptor<RequestStatsContext> captor = ArgumentCaptor.forClass(RequestStatsContext.class);
        verify(chatGatewayService).streamChat(any(), any(), captor.capture());
        assertThat(captor.getValue().getRequestInfo()).isNotNull();
    }

    @Test
    @DisplayName("流式：路由阶段同步抛出的异常透传给异常处理器")
    void stream_propagatesSynchronousError() {
        when(chatGatewayService.streamChat(any(), any(), any()))
                .thenThrow(new IllegalStateException("no route"));

        webTestClient.post()
                .uri("/admin/playground/stream")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"model\":\"missing\","
                        + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"stream\":true}")
                .exchange()
                .expectStatus().is5xxServerError();
    }

    @Test
    @DisplayName("非流式：返回 R 包装的响应体与归因信息")
    void chat_wrapsResponseWithMeta() {
        when(chatGatewayService.chatWithStats(any(), any(), any())).thenAnswer(invocation -> {
            RequestStatsContext ctx = invocation.getArgument(2);
            ctx.setFinalProviderCode("anthropic-main");
            ctx.setFinalTargetModel("claude-sonnet-4");
            return Mono.just(Map.of("id", "chatcmpl-1"));
        });

        R<Map<String, Object>> rsp = webTestClient.post()
                .uri("/admin/playground/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"model\":\"claude\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}")
                .exchange()
                .expectStatus().isOk()
                .expectBody(new ParameterizedTypeReference<R<Map<String, Object>>>() { })
                .returnResult()
                .getResponseBody();

        assertThat(rsp).isNotNull();
        assertThat(rsp.isSuccess()).isTrue();
        assertThat(rsp.getData().get("response")).isEqualTo(Map.of("id", "chatcmpl-1"));

        @SuppressWarnings("unchecked")
        Map<String, Object> meta = (Map<String, Object>) rsp.getData().get("meta");
        assertThat(meta.get("requestId")).isEqualTo("req-playground-1");
        assertThat(meta.get("providerCode")).isEqualTo("anthropic-main");
        assertThat(meta.get("targetModel")).isEqualTo("claude-sonnet-4");
        assertThat(meta.get("durationMs")).isNotNull();
    }
}
