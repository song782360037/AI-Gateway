package com.code.aigateway.core.service;

import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.core.capability.CapabilityChecker;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.core.model.StreamContext;
import com.code.aigateway.core.token.TokenEstimator;
import com.code.aigateway.sdk.model.UnifiedReasoningConfig;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.code.aigateway.sdk.model.UnifiedUsage;
import com.code.aigateway.sdk.model.ProtocolType;
import com.code.aigateway.core.protocol.ProtocolAdapter;
import com.code.aigateway.core.resilience.FailoverStrategy;
import com.code.aigateway.core.router.ModelRouter;
import com.code.aigateway.core.router.RouteResult;
import com.code.aigateway.core.stats.ActiveRequestTracker;
import com.code.aigateway.core.stats.RequestStatsCollector;
import com.code.aigateway.core.stats.RequestStatsContext;
import com.code.aigateway.provider.AbstractProviderClient;
import com.code.aigateway.provider.ProviderClient;
import com.code.aigateway.provider.ProviderClientFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 聊天网关核心服务
 * <p>
 * 协议无关的编排服务，负责：
 * <ul>
 *   <li>请求解析：委托 ProtocolAdapter 将原始请求转换为统一格式</li>
 *   <li>模型路由：根据模型别名获取全部候选路由</li>
 *   <li>能力检查：验证请求与目标模型的能力兼容性</li>
 *   <li>故障转移：通过 FailoverStrategy 依次尝试候选 Provider</li>
 *   <li>响应编码：委托 ProtocolAdapter 编码为协议特定格式</li>
 * </ul>
 * </p>
 */
@Service
public class ChatGatewayService extends AbstractGatewayService {

    private static final int MAX_CANCEL_TEXT_CAPTURE_CHARS = 512 * 1024;

    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private TokenEstimator tokenEstimator;

    public ChatGatewayService(ModelRouter modelRouter, CapabilityChecker capabilityChecker,
                               ProviderClientFactory providerClientFactory,
                               RequestStatsCollector requestStatsCollector,
                               FailoverStrategy failoverStrategy,
                               ActiveRequestTracker activeRequestTracker,
                               ObjectMapper objectMapper) {
        super(modelRouter, capabilityChecker, providerClientFactory,
              requestStatsCollector, failoverStrategy, activeRequestTracker);
        this.objectMapper = objectMapper;
    }

    /**
     * 处理非流式聊天请求（含 usage 统计 + 故障转移）
     */
    public Mono<?> chatWithStats(Object rawRequest, ProtocolAdapter adapter, RequestStatsContext context) {
        return executeNonStreaming(rawRequest, adapter, context, ProviderClient::chat);
    }

    /**
     * 处理流式聊天请求（向后兼容入口：错误统一编码为流内错误事件）。
     */
    public Flux<?> streamChat(Object rawRequest, ProtocolAdapter adapter, RequestStatsContext context) {
        return streamChatInternal(rawRequest, adapter, context, false);
    }

    /**
     * 处理 HTTP 入口的流式聊天请求：
     * <ul>
     *   <li>首帧未发出前出错：不吞掉异常，向外传播以便 Controller 返回真实 HTTP 状态码与 Retry-After；</li>
     *   <li>首帧已发出后出错：编码为协议规范的流内错误事件（含 Anthropic event: error）；</li>
     *   <li>SSE 协议在长思考沉默期自动下发 {@code : keep-alive} 注释心跳防代理 524 断连；</li>
     *   <li>客户端中途断连且上游未回 usage 时，基于已下发文本本地估算 Token 兜底计费。</li>
     * </ul>
     */
    public Flux<ServerSentEvent<String>> streamChatForHttp(Object rawRequest, ProtocolAdapter adapter, RequestStatsContext context) {
        return streamChatInternal(rawRequest, adapter, context, true);
    }

    private Flux<ServerSentEvent<String>> streamChatInternal(Object rawRequest,
                                                             ProtocolAdapter adapter,
                                                             RequestStatsContext context,
                                                             boolean propagatePreStreamError) {
        UnifiedRequest unifiedRequest = adapter.parse(rawRequest);
        onPreRoute(unifiedRequest, context);
        applyActiveRequestInfo(unifiedRequest, context);
        List<RouteResult> candidates = resolveCandidates(unifiedRequest, context);
        String correlationId = context != null ? context.getCorrelationId() : null;

        String responseId = generateResponseId(adapter.getProtocolType());
        long created = Instant.now().getEpochSecond();
        AtomicReference<UnifiedUsage> finalUsageRef = new AtomicReference<>();
        AtomicReference<UnifiedStreamEvent> deferredEnd = new AtomicReference<>();
        AtomicBoolean downstreamFinished = new AtomicBoolean(false);
        AtomicBoolean firstFrameEmitted = new AtomicBoolean(false);
        StringBuilder emittedTextForCancelBilling = new StringBuilder();

        // StreamContext 必须在流链外创建，确保首 token 延迟统计标志跨事件共享
        String streamModel = context != null && context.getRouteResult() != null
                ? context.getRouteResult().getTargetModel() : "";
        StreamContext streamCtx = new StreamContext(responseId, created, streamModel, objectMapper);
        streamCtx.sdkContext().setIncludeChatUsage(unifiedRequest.isIncludeStreamUsage());

        AtomicReference<Throwable> streamErrorRef = new AtomicReference<>();

        Flux<ServerSentEvent<String>> mainStream = Flux.concat(
                    // 流起始事件（如 Anthropic 的 message_start）
                    adapter.initialStreamEvents(streamCtx),
                    // 主事件流：每个 UnifiedStreamEvent 可能产生 0~N 个 SSE 事件
                    failoverStrategy.executeStreamWithFailover(candidates, routeResult -> {
                        applyRouteContext(unifiedRequest, routeResult, correlationId, context);
                        if (context != null) {
                            applyFinalRouteContext(context, routeResult);
                        }
                        // failover 后同步更新 StreamContext 中的实际模型名
                        streamCtx.setModel(routeResult.getTargetModel());
                        ProviderClient client = providerClientFactory.getClient(routeResult.getProviderType());
                        AtomicBoolean terminalEventSeen = new AtomicBoolean(false);
                        return client.streamChat(unifiedRequest)
                                .doOnNext(event -> {
                                    if (isTerminalStreamEvent(event)) {
                                        terminalEventSeen.set(true);
                                    }
                                    captureEmittedText(event, emittedTextForCancelBilling);
                                })
                                .concatWith(Flux.defer(() -> terminalEventSeen.get() ? Flux.empty()
                                        : Flux.error(new GatewayException(ErrorCode.PROVIDER_ERROR,
                                                "Upstream stream closed before its terminal event"))));
                    }, correlationId, context)
                            .doOnNext(event -> {
                                if ((isTerminalStreamEvent(event) || "usage_only".equals(event.getType()))
                                        && event.getUsage() != null) {
                                    finalUsageRef.set(event.getUsage());
                                }
                            })
                            .concatMap(event -> {
                                if ((adapter.getProtocolType() == ProtocolType.OPENAI_RESPONSES || adapter.getProtocolType() == ProtocolType.GEMINI)
                                        && isTerminalStreamEvent(event)) {
                                    deferredEnd.set(event);
                                    return Flux.empty();
                                }
                                var encoded = adapter.encodeStreamEvent(event, streamCtx);
                                if (isTerminalStreamEvent(event) && adapter.getProtocolType() == ProtocolType.OPENAI_CHAT) {
                                    return encoded.doOnNext(frame -> downstreamFinished.set(true));
                                }
                                return encoded;
                            }),
                    Flux.defer(() -> {
                        UnifiedStreamEvent end = deferredEnd.get();
                        if (end == null) {
                            return Flux.empty();
                        }
                        end.setUsage(finalUsageRef.get());
                        var encoded = adapter.encodeStreamEvent(end, streamCtx);
                        if (adapter.getProtocolType() == ProtocolType.GEMINI) {
                            return encoded.doOnNext(frame -> downstreamFinished.set(true));
                        }
                        return encoded;
                    }),
                    // 流终止事件（如 OpenAI 的 [DONE]、Anthropic 的 message_stop）
                    Flux.defer(() -> adapter.terminalStreamEvents(streamCtx))
                )
                .doOnNext(frame -> {
                    firstFrameEmitted.set(true);
                    String name = frame.event();
                    if ("message_stop".equals(name) || "response.completed".equals(name)
                            || "response.incomplete".equals(name)) {
                        downstreamFinished.set(true);
                    }
                })
                .doOnError(ex -> {
                    requestStatsCollector.collectError(context, ex);
                    recordFailureFeedback(context, ex);
                })
                .onErrorResume(ex -> {
                    streamErrorRef.set(ex);
                    // HTTP 延迟提交模式且首帧尚未发出：向外传播异常，由 GlobalExceptionHandler 返回真实 HTTP 状态码
                    if (propagatePreStreamError && !firstFrameEmitted.get()) {
                        return Flux.error(ex);
                    }
                    streamCtx.sdkContext().setIncludeChatUsage(false);
                    var errorEvents = adapter.encodeStreamError(ex, streamCtx);
                    return adapter.getProtocolType() == ProtocolType.OPENAI_CHAT
                            ? errorEvents.concatWith(Flux.defer(() -> adapter.terminalStreamEvents(streamCtx)))
                            : errorEvents;
                })
                .doOnComplete(() -> {
                    if (context != null && streamCtx.getFirstTokenLatencyMs() >= 0) {
                        context.setFirstTokenLatencyMs(streamCtx.getFirstTokenLatencyMs());
                    }
                    if (streamErrorRef.get() == null) {
                        requestStatsCollector.collectStreamSuccess(context, finalUsageRef.get());
                        long latency = streamCtx.getFirstTokenLatencyMs() >= 0
                                ? streamCtx.getFirstTokenLatencyMs()
                                : (context != null ? context.elapsedMs() : 0L);
                        recordSuccessFeedback(unifiedRequest, context, finalUsageRef.get(), latency);
                    }
                })
                .doOnCancel(() -> {
                    if (context != null && streamCtx.getFirstTokenLatencyMs() >= 0) {
                        context.setFirstTokenLatencyMs(streamCtx.getFirstTokenLatencyMs());
                    }
                    if (streamErrorRef.get() == null) {
                        if (downstreamFinished.get()) {
                            requestStatsCollector.collectStreamSuccess(context, finalUsageRef.get());
                            long latency = streamCtx.getFirstTokenLatencyMs() >= 0
                                    ? streamCtx.getFirstTokenLatencyMs()
                                    : (context != null ? context.elapsedMs() : 0L);
                            recordSuccessFeedback(unifiedRequest, context, finalUsageRef.get(), latency);
                        } else {
                            UnifiedUsage cancelUsage = finalUsageRef.get();
                            if (cancelUsage == null) {
                                cancelUsage = estimateCancelFallbackUsage(
                                        unifiedRequest, streamCtx.getModel(), emittedTextForCancelBilling);
                            }
                            requestStatsCollector.collectStreamCancelled(context, cancelUsage);
                            recordTpmIfEnabled(context, cancelUsage);
                        }
                    }
                });

        // SSE 协议（非 Gemini NDJSON）启用长思考沉默期心跳注释帧，防止 Nginx/ALB/Cloudflare 524 切断连接
        int keepaliveSeconds = propagatePreStreamError && adapter.isSse() && gatewayProperties != null
                && gatewayProperties.getHttpClient() != null
                ? gatewayProperties.getHttpClient().getSseKeepaliveSeconds() : 0;
        if (keepaliveSeconds > 0) {
            Sinks.One<Void> doneSignal = Sinks.one();
            Flux<ServerSentEvent<String>> keepaliveFlux = Flux.interval(Duration.ofSeconds(keepaliveSeconds))
                    .map(tick -> {
                        firstFrameEmitted.set(true);
                        return ServerSentEvent.<String>builder().comment("keep-alive").build();
                    })
                    .takeUntilOther(doneSignal.asMono());
            return Flux.merge(
                    mainStream.doFinally(sig -> doneSignal.tryEmitEmpty()),
                    keepaliveFlux
            );
        }
        return mainStream;
    }

    private static String generateResponseId(ProtocolType protocol) {
        String id = UUID.randomUUID().toString();
        if (protocol == null) {
            return "chatcmpl-" + id;
        }
        return switch (protocol) {
            case ANTHROPIC -> "msg_" + id;
            case OPENAI_RESPONSES -> "resp_" + id;
            case GEMINI -> "gemini-" + id;
            default -> "chatcmpl-" + id;
        };
    }

    private static void captureEmittedText(UnifiedStreamEvent event, StringBuilder collector) {
        if (event == null || collector.length() >= MAX_CANCEL_TEXT_CAPTURE_CHARS) {
            return;
        }
        String chunk = null;
        if ("text_delta".equals(event.getType())) {
            chunk = event.getTextDelta();
        } else if ("thinking_delta".equals(event.getType())) {
            chunk = event.getThinkingDelta();
        } else if ("tool_call_delta".equals(event.getType())) {
            chunk = event.getArgumentsDelta();
        }
        if (chunk != null && !chunk.isEmpty()) {
            int remaining = MAX_CANCEL_TEXT_CAPTURE_CHARS - collector.length();
            collector.append(chunk.length() <= remaining ? chunk : chunk.substring(0, remaining));
        }
    }

    /** 流式客户端中途 Cancel 且上游未返回 usage 时，基于已下发文本与请求体进行本地 Token 估算兜底计费 */
    private UnifiedUsage estimateCancelFallbackUsage(UnifiedRequest request, String targetModel, StringBuilder emittedText) {
        if (tokenEstimator == null || emittedText.isEmpty()) {
            return null;
        }
        try {
            int outputTokens = tokenEstimator.estimateText(emittedText.toString(), targetModel);
            int inputTokens = tokenEstimator.estimate(request, targetModel);
            if (inputTokens <= 0 && outputTokens <= 0) {
                return null;
            }
            UnifiedUsage fallback = new UnifiedUsage();
            fallback.setInputTokens(inputTokens);
            fallback.setOutputTokens(outputTokens);
            fallback.setTotalTokens(inputTokens + outputTokens);
            return fallback;
        } catch (Exception ignored) {
            return null;
        }
    }

    // ==================== Chat 特有逻辑 ====================

    @Override
    protected void onPreRoute(UnifiedRequest unifiedRequest, RequestStatsContext context) {
        applyThinkingConfig(unifiedRequest, context);
    }

    @Override
    protected void applyRouteContext(UnifiedRequest unifiedRequest, RouteResult routeResult,
                                     String correlationId, RequestStatsContext context) {
        super.applyRouteContext(unifiedRequest, routeResult, correlationId, context);
        // 将 thinking 兼容模式写入 metadata，供 Provider Client 读取
        // 不写入 SDK 的 ProviderExecutionContext，保持 SDK 官方语义
        if (routeResult.getThinkingCompatMode() != null) {
            unifiedRequest.getInternalContext().put(AbstractProviderClient.META_THINKING_COMPAT_MODE, routeResult.getThinkingCompatMode());
        }
    }

    /**
     * 提取请求中的思考配置信息，写入统计上下文
     */
    private void applyThinkingConfig(UnifiedRequest unifiedRequest, RequestStatsContext context) {
        if (context == null || unifiedRequest == null || unifiedRequest.getGenerationConfig() == null) {
            return;
        }
        UnifiedReasoningConfig reasoning = unifiedRequest.getGenerationConfig().getReasoning();
        if (reasoning == null) {
            return;
        }
        // 记录客户端是否开启了思考（保留 null 语义：null 表示未知/未配置，false 表示明确关闭）
        context.setThinkingEnabled(reasoning.getEnabled());
        // 记录思考深度：优先记录 budgetTokens（直接存数值），其次记录 effort（直接存如 high/medium/low）
        if (reasoning.getBudgetTokens() != null) {
            context.setThinkingDepth(String.valueOf(reasoning.getBudgetTokens()));
        } else if (reasoning.getEffort() != null && !reasoning.getEffort().isBlank()) {
            context.setThinkingDepth(reasoning.getEffort());
        }
    }

    /**
     * 判断是否为 provider 的正常终止事件。
     */
    private boolean isTerminalStreamEvent(UnifiedStreamEvent event) {
        return "done".equals(event.getType());
    }
}
