package com.code.aigateway.admin.controller;

import com.code.aigateway.admin.model.rsp.PlaygroundChatRsp;
import com.code.aigateway.admin.model.rsp.PlaygroundMetaRsp;
import com.code.aigateway.api.request.OpenAiChatCompletionRequest;
import com.code.aigateway.common.result.R;
import com.code.aigateway.core.filter.CorrelationIdWebFilter;
import com.code.aigateway.core.protocol.OpenAiChatProtocolAdapter;
import com.code.aigateway.core.protocol.ProtocolResolver;
import com.code.aigateway.core.service.ChatGatewayService;
import com.code.aigateway.core.stats.RequestStatsContext;
import com.code.aigateway.sdk.model.ProtocolType;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 管理后台 Playground：以 Admin 会话身份走与 {@code /v1/chat/completions} 相同的网关链路
 * （解析 → 路由 → 能力校验 → Provider 调用 → 编码），用于验证路由配置。
 * <p>
 * 请求不关联 API Key（后台只保存哈希），因此不做 Key 鉴权、限流与额度扣减；
 * 仍会写入 request_log（requestPath 为 /admin/playground/**），可在请求日志与链路抽屉中查看。
 * 鉴权、CSRF 由 Admin 侧过滤器统一处理。
 * </p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/admin/playground")
public class AdminPlaygroundController {

    /** 流结束时追加的归因事件名（非标准事件，前端单独处理） */
    public static final String META_EVENT = "x-gateway-meta";

    private final ChatGatewayService chatGatewayService;
    private final OpenAiChatProtocolAdapter protocolAdapter;
    private final ObjectMapper objectMapper;

    /**
     * 流式聊天：SSE 格式，与 {@code /v1/chat/completions} 的流式输出一致，结束后追加一个归因事件。
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> stream(@Valid @RequestBody OpenAiChatCompletionRequest request,
                                                ServerWebExchange exchange) {
        RequestStatsContext context = prepare(request, exchange);

        Flux<ServerSentEvent<String>> stream = Flux
                .defer(() -> chatGatewayService.streamChat(request, protocolAdapter, context))
                .map(e -> (ServerSentEvent<String>) e);

        // 统计在 streamChat 的 doFinally 中采集，此处 concat 到流末尾时计数已终态
        return Flux.concat(stream, Flux.defer(() -> Flux.just(metaEvent(context, exchange))));
    }

    /**
     * 非流式聊天：返回网关编码后的响应体与归因信息。
     */
    @PostMapping("/chat")
    public Mono<R<PlaygroundChatRsp>> chat(@Valid @RequestBody OpenAiChatCompletionRequest request,
                                           ServerWebExchange exchange) {
        RequestStatsContext context = prepare(request, exchange);
        return chatGatewayService.chatWithStats(request, protocolAdapter, context)
                .map(response -> R.ok(new PlaygroundChatRsp(response,
                        PlaygroundMetaRsp.from(context, resolveRequestId(context, exchange)))));
    }

    private RequestStatsContext prepare(OpenAiChatCompletionRequest request, ServerWebExchange exchange) {
        // 供 GlobalExceptionHandler 按调用方协议（OpenAI Chat）渲染错误
        exchange.getAttributes().put(ProtocolResolver.PROTOCOL_ATTRIBUTE_KEY, ProtocolType.OPENAI_CHAT);
        RequestStatsContext context = exchange.getAttribute(RequestStatsContext.ATTRIBUTE_KEY);
        if (context != null) {
            context.setRequestInfo(request);
        }
        return context;
    }

    private ServerSentEvent<String> metaEvent(RequestStatsContext context, ServerWebExchange exchange) {
        PlaygroundMetaRsp meta = PlaygroundMetaRsp.from(context, resolveRequestId(context, exchange));
        String payload;
        try {
            payload = objectMapper.writeValueAsString(meta);
        } catch (JsonProcessingException e) {
            log.warn("[Playground] 归因信息序列化失败, requestId={}", meta.getRequestId(), e);
            payload = "{\"requestId\":\"" + meta.getRequestId() + "\"}";
        }
        return ServerSentEvent.<String>builder(payload).event(META_EVENT).build();
    }

    private String resolveRequestId(RequestStatsContext context, ServerWebExchange exchange) {
        if (context != null && context.getCorrelationId() != null) {
            return context.getCorrelationId();
        }
        return exchange.getAttribute(CorrelationIdWebFilter.CORRELATION_ID_ATTR);
    }
}
