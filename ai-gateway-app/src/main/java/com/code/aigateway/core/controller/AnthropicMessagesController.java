package com.code.aigateway.core.controller;

import com.code.aigateway.api.request.AnthropicMessagesRequest;
import com.code.aigateway.sdk.model.ProtocolType;
import com.code.aigateway.core.protocol.AnthropicProtocolAdapter;
import com.code.aigateway.core.protocol.ProtocolResolver;
import com.code.aigateway.core.service.ChatGatewayService;
import com.code.aigateway.core.stats.RequestStatsContext;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Anthropic Messages API 控制器
 * <p>
 * 提供 Anthropic Messages API 格式的端点（POST /v1/messages）。
 * </p>
 */
@RestController
@RequiredArgsConstructor
public class AnthropicMessagesController {

    private final ChatGatewayService chatGatewayService;
    private final AnthropicProtocolAdapter protocolAdapter;

    @PostMapping("/v1/messages")
    public Mono<ResponseEntity<?>> messages(@Valid @RequestBody AnthropicMessagesRequest request,
                                           ServerWebExchange exchange) {
        exchange.getAttributes().put(ProtocolResolver.PROTOCOL_ATTRIBUTE_KEY, ProtocolType.ANTHROPIC);

        RequestStatsContext context = exchange.getAttribute(RequestStatsContext.ATTRIBUTE_KEY);
        if (context != null) {
            context.setRequestInfo(request);
            captureProtocolHeaders(exchange, context);
        }

        if (Boolean.TRUE.equals(request.getStream())) {
            Flux<ServerSentEvent<String>> flux = chatGatewayService.streamChat(request, protocolAdapter, context)
                    .map(e -> (ServerSentEvent<String>) e);
            return Mono.just(ResponseEntity.ok()
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(flux));
        }

        return chatGatewayService.chatWithStats(request, protocolAdapter, context)
                .map(ResponseEntity::ok);
    }

    /**
     * 记录需要透传到 Anthropic 上游的协议头。
     * <p>beta 特性（1M 上下文、interleaved thinking、context editing 等）由 anthropic-beta 头声明，
     * 不透传时客户端声明的特性会静默失效。</p>
     */
    static void captureProtocolHeaders(ServerWebExchange exchange, RequestStatsContext context) {
        org.springframework.http.HttpHeaders headers = exchange.getRequest().getHeaders();
        for (String name : FORWARDED_HEADERS) {
            String value = headers.getFirst(name);
            if (value != null && !value.isBlank()) {
                context.setInboundHeader(name, value);
            }
        }
    }

    /** 允许透传的 Anthropic 协议头，认证类头（x-api-key、authorization）绝不透传。 */
    private static final String[] FORWARDED_HEADERS = {"anthropic-beta", "anthropic-version"};
}
