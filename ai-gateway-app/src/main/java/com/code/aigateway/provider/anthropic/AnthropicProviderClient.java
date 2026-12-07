package com.code.aigateway.provider.anthropic;

import com.code.aigateway.core.protocol.ToolSchemaSanitizer;
import com.code.aigateway.core.protocol.NativeHistoryRepair;
import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.core.capability.ReasoningSemanticMapper;
import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.core.resilience.CircuitBreakerManager;
import com.code.aigateway.core.stats.RequestStatsContext;
import com.code.aigateway.sdk.model.UnifiedMessage;
import com.code.aigateway.sdk.model.UnifiedOutput;
import com.code.aigateway.sdk.model.UnifiedPart;
import com.code.aigateway.sdk.model.UnifiedReasoningConfig;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedResponse;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.code.aigateway.sdk.model.UnifiedTool;
import com.code.aigateway.sdk.model.UnifiedToolCall;
import com.code.aigateway.sdk.model.UnifiedToolChoice;
import com.code.aigateway.sdk.model.UnifiedUsage;
import com.code.aigateway.provider.AbstractProviderClient;
import com.code.aigateway.provider.ProviderType;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Anthropic Messages API 提供商客户端
 * <p>
 * 适配 Anthropic Claude 系列模型的 Messages API（/v1/messages），
 * 支持流式/非流式、工具调用（含多轮）、错误处理与重试。
 * </p>
 *
 * @author sst
 */
@Component
@Slf4j
public class AnthropicProviderClient extends AbstractProviderClient {

    private static final String MESSAGES_PATH = "/v1/messages";
    private static final String COUNT_TOKENS_PATH = "/v1/messages/count_tokens";
    private static final String DEFAULT_ANTHROPIC_VERSION = "2023-06-01";
    private static final int DEFAULT_MAX_TOKENS = 4096;

    private final ReasoningSemanticMapper reasoningSemanticMapper;

    public AnthropicProviderClient(ReactorClientHttpConnector httpConnector,
                                   ObjectMapper objectMapper,
                                   GatewayProperties gatewayProperties,
                                   CircuitBreakerManager circuitBreakerManager,
                                   ReasoningSemanticMapper reasoningSemanticMapper) {
        super(httpConnector, objectMapper, gatewayProperties, circuitBreakerManager);
        this.reasoningSemanticMapper = reasoningSemanticMapper;
    }

    @Override
    public ProviderType getProviderType() {
        return ProviderType.ANTHROPIC;
    }

    @Override
    protected WebClient buildWebClient(ProviderRuntimeConfig config, String correlationId) {
        return buildWebClient(config, correlationId, null);
    }

    /**
     * 构建 WebClient，并透传客户端声明的 Anthropic 协议头（anthropic-beta / anthropic-version）。
     * <p>beta 特性由 anthropic-beta 头声明，不透传时客户端声明的 1M 上下文、interleaved thinking、
     * context editing 等能力会静默失效。认证类头绝不透传。</p>
     */
    private WebClient buildWebClient(ProviderRuntimeConfig config, String correlationId, UnifiedRequest request) {
        // Anthropic 使用 x-api-key header 而非 Bearer Token
        WebClient.Builder builder = providerWebClientBuilder(config);
        // 先设置自定义请求头（优先级最低）
        com.code.aigateway.common.util.CustomHeaderUtils.applyCustomHeaders(builder, config.customHeaders(), "Provider客户端");
        // 再设置认证头（优先级最高，不可被自定义头覆盖）；无需 Key 的 Provider 不发送认证头
        applyAuthHeader(builder, config.apiKey());
        builder.defaultHeader("anthropic-version", resolveApiVersion(request))
               .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
        if (correlationId != null && !correlationId.isBlank()) {
            builder.defaultHeader("X-Correlation-Id", correlationId);
        }
        String beta = inboundHeader(request, "anthropic-beta");
        // simplified 兼容模式面向第三方 Anthropic 兼容中转，不透传 anthropic-beta 防止未知特性头触发 400
        if (beta != null && !isSimplifiedThinkingMode(request)) {
            String sanitizedBeta = java.util.Arrays.stream(beta.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(java.util.stream.Collectors.joining(","));
            if (!sanitizedBeta.isEmpty()) {
                builder.defaultHeader("anthropic-beta", sanitizedBeta);
            }
        }
        return builder.build();
    }

    /** Anthropic 使用 x-api-key 请求头认证 */
    @Override
    protected void applyAuthHeader(WebClient.Builder builder, String apiKey) {
        if (apiKey != null && !apiKey.isBlank()) {
            builder.defaultHeader("x-api-key", apiKey);
        }
    }

    /** 读取入站协议头；无统计上下文（如内部调用）时返回 null。 */
    private String inboundHeader(UnifiedRequest request, String name) {
        RequestStatsContext statsContext = getStatsContext(request);
        return statsContext == null ? null : statsContext.getInboundHeader(name);
    }

    /**
     * 调用上游 Anthropic count_tokens 端点，返回精确的 input token 数。
     * <p>不计费、不触发推理，仅用于 token 预估；支持多 Key 降级与瞬态重试。</p>
     */
    public Mono<Integer> countTokens(UnifiedRequest request) {
        Map<String, Object> requestBody = buildCountTokensBody(request);
        String providerCode = resolveRuntimeConfig(request).providerName();
        Mono<Integer> call = withKeyDegradedRetry(request, config -> {
            Mono<JsonNode> responseMono = buildWebClient(config, extractCorrelationId(request), request)
                    .post()
                    .uri(COUNT_TOKENS_PATH)
                    .body(BodyInserters.fromValue(requestBody))
                    .retrieve()
                    .onStatus(status -> status.isError(), response -> mapErrorResponse(response, config))
                    .bodyToMono(JsonNode.class)
                    .timeout(Duration.ofSeconds(config.timeoutSeconds()));

            if (config.maxRetries() > 0) {
                responseMono = responseMono.retryWhen(buildRetrySpec(config, getStatsContext(request)));
            }

            return responseMono
                    .onErrorMap(this::mapTransportError)
                    .map(json -> json.path("input_tokens").asInt());
        });
        return withCircuitBreaker(providerCode, request.getModel(), call)
                .onErrorMap(this::mapTransportError);
    }

    @Override
    public Mono<UnifiedResponse> chat(UnifiedRequest request) {
        Map<String, Object> requestBody = buildRequestBody(request, false);
        String providerCode = resolveRuntimeConfig(request).providerName();
        Mono<UnifiedResponse> call = withKeyDegradedRetry(request, config -> {
            Mono<JsonNode> responseMono = buildWebClient(config, extractCorrelationId(request), request)
                    .post()
                    .uri(MESSAGES_PATH)
                    .body(BodyInserters.fromValue(requestBody))
                    .retrieve()
                    .onStatus(status -> status.isError(), response -> mapErrorResponse(response, config))
                    .bodyToMono(JsonNode.class)
                    .timeout(Duration.ofSeconds(config.timeoutSeconds()));

            if (config.maxRetries() > 0) {
                responseMono = responseMono.retryWhen(buildRetrySpec(config, getStatsContext(request)));
            }

            return responseMono
                    .onErrorMap(this::mapTransportError)
                    .map(this::parseResponse);
        });
        return withCircuitBreaker(providerCode, request.getModel(), call)
                .onErrorMap(this::mapTransportError);
    }

    @Override
    public Flux<UnifiedStreamEvent> streamChat(UnifiedRequest request) {
        Map<String, Object> requestBody = buildRequestBody(request, true);
        String providerCode = resolveRuntimeConfig(request).providerName();
        boolean nativeServerTools = request.anthropicServerToolParam() != null;
        AtomicBoolean firstTokenReceived = new AtomicBoolean(false);

        Flux<UnifiedStreamEvent> call = withStreamKeyDegradedRetry(request, config -> {
            // 每次 Key 重试使用全新的状态跟踪器，避免残留脏数据
            AnthropicStreamState state = new AnthropicStreamState();
            Flux<ServerSentEvent<String>> sseFlux = applyStreamTimeouts(
                    buildWebClient(config, extractCorrelationId(request), request)
                            .post()
                            .uri(MESSAGES_PATH)
                            .body(BodyInserters.fromValue(requestBody))
                            .retrieve()
                            .onStatus(status -> status.isError(), response -> mapErrorResponse(response, config))
                            .bodyToFlux(new ParameterizedTypeReference<ServerSentEvent<String>>() {}),
                    config);

            if (config.maxRetries() > 0) {
                sseFlux = sseFlux
                        .doOnNext(event -> firstTokenReceived.set(true))
                        .retryWhen(buildStreamRetrySpec(config, firstTokenReceived, getStatsContext(request)));
            }

            return sseFlux
                    .onErrorMap(this::mapTransportError)
                    .concatMap(event -> parseStreamEvent(event, state, nativeServerTools))
                    .doFinally(signal -> state.clear());
        }, firstTokenReceived);
        return withCircuitBreakerFlux(providerCode, request.getModel(), call)
                .onErrorMap(this::mapTransportError);
    }

    // ==================== 请求构建 ====================

    /**
     * 构建 Anthropic count_tokens 请求体。
     * <p>与 buildRequestBody 类似，但不含 max_tokens、stream、temperature 等生成参数。</p>
     */
    private Map<String, Object> buildCountTokensBody(UnifiedRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", request.getModel());

        if (request.getSystemPrompt() != null && !request.getSystemPrompt().isBlank()) {
            body.put("system", request.getSystemPrompt());
        }

        body.put("messages", buildMessages(request));

        // thinking 配置会影响 token 计数（extended thinking 占用 token 预算）
        if (request.getGenerationConfig() != null && request.getGenerationConfig().getReasoning() != null) {
            boolean simplified = isSimplifiedThinkingMode(request);
            Map<String, Object> thinking = reasoningSemanticMapper.toAnthropicThinking(
                    request.getGenerationConfig().getReasoning(), simplified);
            if (thinking != null && !thinking.isEmpty()) {
                body.put("thinking", thinking);
            }
        }

        if (request.getTools() != null && !request.getTools().isEmpty()) {
            body.put("tools", buildTools(request.getTools()));
        }

        replayNativeInput(request, body);
        return body;
    }

    /**
     * 构建 Anthropic Messages API 请求体
     */
    private Map<String, Object> buildRequestBody(UnifiedRequest request, boolean stream) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", request.getModel());
        body.put("stream", stream);

        // max_tokens 是 Anthropic 必填字段
        int maxTokens = DEFAULT_MAX_TOKENS;
        if (request.getGenerationConfig() != null && request.getGenerationConfig().getMaxOutputTokens() != null) {
            maxTokens = request.getGenerationConfig().getMaxOutputTokens();
        }
        body.put("max_tokens", maxTokens);

        // system prompt 单独传入；同时吸收对话开头的前导 developer/system 文本消息（现代 OpenAI SDK 常用 developer 角色）
        StringBuilder systemBuilder = new StringBuilder();
        if (request.getSystemPrompt() != null && !request.getSystemPrompt().isBlank()) {
            systemBuilder.append(request.getSystemPrompt());
        }
        if (request.getMessages() != null) {
            for (UnifiedMessage msg : request.getMessages()) {
                if (!"developer".equals(msg.getRole()) && !"system".equals(msg.getRole())) {
                    break;
                }
                String text = extractTextContent(msg);
                if (text != null && !text.isBlank()) {
                    if (!systemBuilder.isEmpty()) systemBuilder.append("\n\n");
                    systemBuilder.append(text);
                }
            }
        }
        if (!systemBuilder.isEmpty()) {
            body.put("system", systemBuilder.toString());
        }

        // 转换消息列表（角色映射 + 连续 tool_result 合并）
        body.put("messages", buildMessages(request));

        // 生成配置
        // 根据 thinkingCompatMode 决定是否使用简化模式：
        // 第三方 Anthropic 兼容 API（如 MiMo）不支持 budget_tokens、output_config 等扩展字段，
        // 收到不认识的字段会返回 400 Param Incorrect
        boolean simplified = isSimplifiedThinkingMode(request);
        boolean thinkingEnabled = false;
        Integer thinkingBudget = null;
        if (request.getGenerationConfig() != null) {
            if (request.getGenerationConfig().getTemperature() != null) {
                body.put("temperature", request.getGenerationConfig().getTemperature());
            }
            if (request.getGenerationConfig().getTopP() != null) {
                body.put("top_p", request.getGenerationConfig().getTopP());
            }
            if (request.getGenerationConfig().getTopK() != null) {
                body.put("top_k", request.getGenerationConfig().getTopK());
            }
            if (request.getGenerationConfig().getStopSequences() != null && !request.getGenerationConfig().getStopSequences().isEmpty()) {
                body.put("stop_sequences", request.getGenerationConfig().getStopSequences());
            }
            if (request.getGenerationConfig().getReasoning() != null) {
                Map<String, Object> thinking = reasoningSemanticMapper.toAnthropicThinking(
                        request.getGenerationConfig().getReasoning(), simplified);
                if (thinking != null && !thinking.isEmpty()) {
                    body.put("thinking", thinking);
                    thinkingEnabled = !"disabled".equals(thinking.get("type"));
                    if (thinking.get("budget_tokens") instanceof Number n) {
                        thinkingBudget = n.intValue();
                    }
                }
            }
        }
        // Anthropic 强约束：开启 thinking 时 max_tokens 必须严格大于 budget_tokens，
        // 且跨协议传来的 temperature(!=1) / top_k / 低值 top_p 会触发 400
        if (thinkingEnabled) {
            if (thinkingBudget != null && maxTokens <= thinkingBudget) {
                body.put("max_tokens", thinkingBudget + DEFAULT_MAX_TOKENS);
            }
            if (!"anthropic".equals(request.getRequestProtocol())) {
                Object temp = body.get("temperature");
                if (temp instanceof Number n && Math.abs(n.doubleValue() - 1.0) > 1e-6) {
                    body.remove("temperature");
                }
                body.remove("top_k");
                Object topP = body.get("top_p");
                if (topP instanceof Number n && n.doubleValue() < 0.95) {
                    body.remove("top_p");
                }
            }
        }

        // 工具定义：tool_choice=none 时不声明工具，保证任何上游都不会调用工具
        boolean toolsDisabled = request.getToolChoice() != null && "none".equals(request.getToolChoice().getType());
        if (!toolsDisabled && request.getTools() != null && !request.getTools().isEmpty()) {
            body.put("tools", buildTools(request.getTools()));
        }
        Boolean disableParallelFromGen = request.getGenerationConfig() != null
                && Boolean.FALSE.equals(request.getGenerationConfig().getParallelToolCalls())
                ? Boolean.TRUE : null;
        if (request.getToolChoice() != null) {
            Object toolChoice = buildToolChoice(request.getToolChoice(), disableParallelFromGen);
            if (toolChoice != null) {
                body.put("tool_choice", toolChoice);
            }
        } else if (Boolean.TRUE.equals(disableParallelFromGen) && !toolsDisabled
                && request.getTools() != null && !request.getTools().isEmpty()) {
            // 跨协议 OpenAI parallel_tool_calls=false 且未显式传 tool_choice 时，自动构造 auto + disable_parallel_tool_use
            Map<String, Object> autoNoParallel = new LinkedHashMap<>();
            autoNoParallel.put("type", "auto");
            autoNoParallel.put("disable_parallel_tool_use", true);
            body.put("tool_choice", autoNoParallel);
        }

        // output_config：format（Anthropic 官方扁平 JSON Schema 结构）+ effort（推理强度，位于请求顶层而非 thinking 内部）
        Map<String, Object> outputConfig = new LinkedHashMap<>();
        if (request.getResponseFormat() != null && "json_schema".equals(request.getResponseFormat().getType())) {
            Map<String, Object> formatInner = new LinkedHashMap<>();
            formatInner.put("type", "json_schema");
            if (request.getResponseFormat().getSchema() != null) {
                formatInner.put("schema", ToolSchemaSanitizer.sanitize(
                        request.getResponseFormat().getSchema(),
                        ToolSchemaSanitizer.Target.ANTHROPIC,
                        Boolean.TRUE.equals(request.getResponseFormat().getStrict())));
            }
            outputConfig.put("format", formatInner);
        }
        if (request.getGenerationConfig() != null) {
            String effort = reasoningSemanticMapper.toAnthropicEffort(request.getGenerationConfig().getReasoning(), simplified);
            if (effort != null) {
                outputConfig.put("effort", effort);
            }
        }
        // 同协议：客户端原始 output_config 中的其他选项（如 effort）优先
        if (!simplified && "anthropic".equals(request.getRequestProtocol()) && request.getNativeHistory() != null
                && request.getNativeHistory().get("output_config") instanceof Map<?, ?> nativeOutputConfig) {
            outputConfig.putAll(toStringMap(nativeOutputConfig));
        }
        if (!outputConfig.isEmpty()) {
            body.put("output_config", outputConfig);
        }
        replayNativeInput(request, body, simplified, toolsDisabled);
        return body;
    }

    /** 聊天与计数使用相同缓存断点；兼容模式只重写含思考块的消息。 */
    private void replayNativeInput(UnifiedRequest request, Map<String, Object> body) {
        replayNativeInput(request, body, isSimplifiedThinkingMode(request),
                request.getToolChoice() != null && "none".equals(request.getToolChoice().getType()));
    }

    private void replayNativeInput(UnifiedRequest request, Map<String, Object> body, boolean simplified, boolean toolsDisabled) {
        preserveNativeHistory(request, body, "anthropic", "cache_control", "system", "metadata",
                "service_tier", "context_management", "mcp_servers", "inference_geo");
        if (!toolsDisabled) {
            preserveNativeHistory(request, body, "anthropic", "tools");
        }
        if (!simplified || request.anthropicServerToolParam() != null) {
            // 同协议回放原始 messages，回放前修复孤儿 tool_result / 未应答 tool_use
            Object nativeMessages = nativeHistoryField(request, "anthropic", "messages");
            if (nativeMessages != null) {
                body.put("messages", NativeHistoryRepair.repairAnthropicMessages(nativeMessages));
            }
        }
        if (!simplified) {
            preserveNativeHistory(request, body, "anthropic", "thinking");
        }
    }

    /** 将 Map<?, ?> 转为 Map<String, Object>，忽略非 String 键。 */
    private static Map<String, Object> toStringMap(Map<?, ?> map) {
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((k, v) -> { if (k instanceof String key) result.put(key, v); });
        return result;
    }

    /**
     * 构建消息列表，处理角色映射和连续 tool_result 合并
     * <p>
     * Anthropic 要求 user/assistant 严格交替，连续的 tool_result 需合并到单条 user 消息中。
     * </p>
     */
    private List<Map<String, Object>> buildMessages(UnifiedRequest request) {
        if (request.getMessages() == null) {
            return List.of();
        }

        // 判断是否为简化思考模式（第三方 API 如 MiMo 不支持 thinking 块的 signature 等扩展字段）
        boolean simplifiedThinking = isSimplifiedThinkingMode(request);

        List<Map<String, Object>> messages = new ArrayList<>();
        boolean seenConversation = false;
        for (UnifiedMessage msg : request.getMessages()) {
            if (!seenConversation && ("developer".equals(msg.getRole()) || "system".equals(msg.getRole()))) {
                // 前导 developer/system 已吸收进顶层 system 字段
                continue;
            }
            seenConversation = true;
            switch (msg.getRole()) {
                case "user" -> appendMessage(messages, buildUserMessage(msg));
                case "system", "developer" -> appendMessage(messages, buildUserMessage(msg));
                case "assistant" -> appendMessage(messages, buildAssistantMessage(msg, simplifiedThinking));
                case "tool" -> {
                    // tool → user + tool_result content block（使用可变列表避免后续 repairToolPairing 合并时抛 UnsupportedOperationException）
                    Map<String, Object> toolResult = new LinkedHashMap<>();
                    toolResult.put("type", "tool_result");
                    toolResult.put("tool_use_id", msg.getToolCallId() != null ? msg.getToolCallId() : "");
                    toolResult.put("content", buildUserMessage(msg).get("content"));
                    if (msg.getToolResultError() != null) toolResult.put("is_error", msg.getToolResultError());

                    List<Object> toolBlocks = new ArrayList<>();
                    toolBlocks.add(toolResult);
                    appendMessage(messages, new LinkedHashMap<>(Map.of("role", "user", "content", toolBlocks)));
                }
                default -> log.warn("[Anthropic] 忽略不支持的角色: {}", msg.getRole());
            }
        }
        repairToolPairing(messages);
        return messages;
    }

    /** 被中断、没有结果回传的工具调用所使用的占位结果文本。 */
    private static final String INTERRUPTED_TOOL_RESULT =
            "Tool execution was interrupted before a result was produced.";

    /**
     * 修复 tool_use / tool_result 配对，避免上游因不完整的工具序列返回 400。
     * <ul>
     *   <li>丢弃没有对应 tool_use 的 tool_result（孤儿结果，常见于客户端截断历史）</li>
     *   <li>为没有 tool_result 的 tool_use 补一条 is_error 的占位结果（被中断的工具调用）</li>
     * </ul>
     * 占位结果会合并进紧随其后的 user 消息，保持 user/assistant 交替。未受影响的消息保持原始 wire 形式。
     */
    @SuppressWarnings("unchecked")
    private void repairToolPairing(List<Map<String, Object>> messages) {
        Set<String> openToolIds = new LinkedHashSet<>();
        List<Map<String, Object>> repaired = new ArrayList<>();
        boolean changed = false;
        for (Map<String, Object> message : messages) {
            String role = (String) message.get("role");
            if ("assistant".equals(role)) {
                changed |= flushPendingToolResults(repaired, openToolIds);
                if (message.get("content") instanceof List<?> blocks) {
                    for (Object block : blocks) {
                        if (block instanceof Map<?, ?> map && "tool_use".equals(map.get("type"))
                                && map.get("id") instanceof String id) {
                            openToolIds.add(id);
                        }
                    }
                }
            } else if ("user".equals(role) && message.get("content") instanceof List<?> original) {
                List<Object> kept = new ArrayList<>();
                boolean droppedOrphan = false;
                for (Object block : original) {
                    if (block instanceof Map<?, ?> map && "tool_result".equals(map.get("type"))) {
                        String id = map.get("tool_use_id") instanceof String value ? value : null;
                        if (id == null || !openToolIds.remove(id)) {
                            droppedOrphan = true;
                            continue;
                        }
                    }
                    kept.add(block);
                }
                if (droppedOrphan) {
                    changed = true;
                    if (kept.isEmpty()) {
                        continue;
                    }
                    repaired.add(Map.of("role", role, "content", kept));
                    continue;
                }
            }
            repaired.add(message);
        }
        changed |= flushPendingToolResults(repaired, openToolIds);
        if (changed) {
            messages.clear();
            messages.addAll(repaired);
        }
    }

    /** 为仍未收到结果的 tool_use 补占位 tool_result；返回是否改动了消息列表。 */
    @SuppressWarnings("unchecked")
    private boolean flushPendingToolResults(List<Map<String, Object>> messages, Set<String> openToolIds) {
        if (openToolIds.isEmpty()) {
            return false;
        }
        List<Object> results = new ArrayList<>();
        for (String id : openToolIds) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("type", "tool_result");
            result.put("tool_use_id", id);
            result.put("is_error", true);
            result.put("content", INTERRUPTED_TOOL_RESULT);
            results.add(result);
        }
        openToolIds.clear();
        // Anthropic 要求 user 消息中所有 tool_result 块必须位于 text/image 等普通内容块之前
        if (!messages.isEmpty() && "user".equals(messages.getLast().get("role"))) {
            List<Object> existing = new ArrayList<>();
            appendContent(existing, messages.getLast().get("content"));
            List<Object> merged = new ArrayList<>(existing.size() + results.size());
            int insertIdx = 0;
            while (insertIdx < existing.size()
                    && existing.get(insertIdx) instanceof Map<?, ?> m
                    && "tool_result".equals(m.get("type"))) {
                merged.add(existing.get(insertIdx++));
            }
            merged.addAll(results);
            while (insertIdx < existing.size()) {
                merged.add(existing.get(insertIdx++));
            }
            messages.set(messages.size() - 1, Map.of("role", "user", "content", merged));
        } else {
            messages.add(new LinkedHashMap<>(Map.of("role", "user", "content", results)));
        }
        return true;
    }

    /** Keep adjacent fragments of one turn together, including user text after tool results. */
    private void appendMessage(List<Map<String, Object>> messages, Map<String, Object> next) {
        if (messages.isEmpty() || !next.get("role").equals(messages.getLast().get("role"))) {
            messages.add(next);
            return;
        }
        List<Object> blocks = new ArrayList<>();
        appendContent(blocks, messages.getLast().get("content"));
        appendContent(blocks, next.get("content"));
        messages.set(messages.size() - 1, Map.of("role", next.get("role"), "content", blocks));
    }

    /** Convert a shorthand text message to a content block when merging turns. */
    private void appendContent(List<Object> blocks, Object content) {
        if (content instanceof List<?> list) blocks.addAll(list);
        else if (content instanceof String text && !text.isEmpty()) blocks.add(Map.of("type", "text", "text", text));
    }

    private Map<String, Object> buildUserMessage(UnifiedMessage msg) {
        if (msg.getParts() == null || msg.getParts().isEmpty()) {
            return Map.of("role", "user", "content", "");
        }

        // 检查是否只有文本内容且无 cache_control（走快速路径）
        boolean hasOnlyText = msg.getParts().stream().allMatch(p -> "text".equals(p.getType()));
        boolean anyCacheControl = msg.getParts().stream().anyMatch(AnthropicProviderClient::hasCacheControl);
        if (hasOnlyText && !anyCacheControl && msg.getParts().size() == 1) {
            return Map.of("role", "user", "content", extractTextContent(msg));
        }

        // 包含图片等非文本内容，构建 content 数组
        List<Object> content = new ArrayList<>();
        for (UnifiedPart part : msg.getParts()) {
            if ("text".equals(part.getType())) {
                String text = part.getText() != null ? part.getText() : "";
                if (!text.isEmpty()) {
                    Map<String, Object> block = new LinkedHashMap<>();
                    block.put("type", "text");
                    block.put("text", text);
                    attachCacheControl(block, part);
                    content.add(block);
                }
            } else if ("image".equals(part.getType())) {
                content.add(buildAnthropicImageBlock(part));
            } else if (UnifiedPart.TYPE_FILE.equals(part.getType())) {
                Map<String, Object> docBlock = buildAnthropicDocumentBlock(part);
                if (docBlock != null) {
                    content.add(docBlock);
                }
            }
        }

        // 单个文本块简化为字符串（带 cache_control 时保留对象形式）
        if (content.size() == 1 && content.getFirst() instanceof Map<?, ?> map
                && "text".equals(map.get("type")) && !map.containsKey("cache_control")) {
            return Map.of("role", "user", "content", map.get("text"));
        }
        return Map.of("role", "user", "content", content);
    }

    /** 构建 Anthropic document 内容块（PDF/纯文本文件跨协议传递） */
    private Map<String, Object> buildAnthropicDocumentBlock(UnifiedPart part) {
        Map<String, Object> source = new LinkedHashMap<>();
        String mime = part.getFileMimeType() != null ? part.getFileMimeType()
                : (part.getMimeType() != null ? part.getMimeType() : "application/pdf");
        if (part.getBase64Data() != null && !part.getBase64Data().isBlank()) {
            source.put("type", "base64");
            source.put("media_type", mime);
            source.put("data", part.getBase64Data());
        } else if (part.getFileUri() != null && !part.getFileUri().isBlank()) {
            source.put("type", "url");
            source.put("url", part.getFileUri());
        } else {
            return null;
        }
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "document");
        block.put("source", source);
        if (part.getFileName() != null && !part.getFileName().isBlank()) {
            block.put("title", part.getFileName());
        }
        attachCacheControl(block, part);
        return block;
    }

    /**
     * 构建 Anthropic 图片 content block
     * <p>
     * 格式：{type:"image", source:{type:"base64", media_type:"image/jpeg", data:"..."}}
     * 或：  {type:"image", source:{type:"url", url:"https://..."}}
     * </p>
     */
    private Map<String, Object> buildAnthropicImageBlock(UnifiedPart part) {
        Map<String, Object> source = new LinkedHashMap<>();
        if (part.getBase64Data() != null && !part.getBase64Data().isBlank()) {
            // base64 编码图片
            source.put("type", "base64");
            source.put("media_type", part.getMimeType() != null ? part.getMimeType() : "image/png");
            source.put("data", part.getBase64Data());
        } else if (part.getUrl() != null && !part.getUrl().isBlank()) {
            // URL 引用图片
            source.put("type", "url");
            source.put("url", part.getUrl());
        } else {
            throw new GatewayException(ErrorCode.INVALID_REQUEST, "image part is missing base64 data or url");
        }
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "image");
        block.put("source", source);
        attachCacheControl(block, part);
        return block;
    }

    /**
     * 判断 part 是否携带 cache_control 标记
     */
    private static boolean hasCacheControl(UnifiedPart part) {
        return part.getAttributes() != null
                && part.getAttributes().get("cache_control") instanceof Map<?, ?>;
    }

    /**
     * 将 part.attributes 中的 cache_control 回写到 content block
     * <p>用于在出站时还原 Anthropic prompt caching 提示</p>
     */
    @SuppressWarnings("unchecked")
    private static void attachCacheControl(Map<String, Object> block, UnifiedPart part) {
        if (part.getAttributes() == null) {
            return;
        }
        if (part.getAttributes().get("cache_control") instanceof Map<?, ?> cc) {
            block.put("cache_control", (Map<String, Object>) cc);
        }
    }

    /**
     * 构建 assistant 消息。
     * 如果包含 tool_calls，将其转换为 Anthropic 的 tool_use content block。
     * <p>
     * 简化思考模式下（simplified=true），第三方 API（如 MiMo）：
     * <ul>
     *   <li>保留 thinking 内容块（多轮工具调用必须回传，否则 400）</li>
     *   <li>去除 signature 字段（第三方 API 不认识此字段会 400）</li>
     *   <li>redacted_thinking 统一转为 thinking</li>
     * </ul>
     * </p>
     * <p>
     * 跨协议兼容：当客户端使用 OpenAI chat 格式请求（无 thinking 块概念），
     * assistant 消息含 tool_use 但缺少 thinking 块时，注入最小 thinking 块
     * 以兼容 DeepSeek 等要求 tool_use 必须伴随 thinking 块的 Provider。
     * </p>
     */
    private Map<String, Object> buildAssistantMessage(UnifiedMessage msg, boolean simplifiedThinking) {
        List<Object> content = new ArrayList<>();

        // 第一阶段：重建 text / thinking 块（保证在 tool_use 之前）
        boolean hasThinking = rebuildTextAndThinkingBlocks(content, msg, simplifiedThinking);

        // 跨协议兼容：注入最小 thinking 占位块（当存在 tool_calls 但缺少 thinking 时）。
        // 仅在简化兼容模式下注入：官方 Anthropic 会拒绝没有有效 signature 的 thinking 块，
        // 而 OpenAI/Gemini 客户端的历史里不可能携带 Anthropic 签名，注入只会导致 400。
        boolean hasToolCalls = msg.getToolCalls() != null && !msg.getToolCalls().isEmpty();
        if (simplifiedThinking) {
            injectThinkingIfRequired(content, hasToolCalls, hasThinking);
        }

        // 第二阶段：tool_calls → tool_use content blocks（保证在 text/thinking 之后）
        buildToolUseBlocks(content, msg);

        return buildSimplifiedAssistantMessage(content);
    }

    /**
     * 重建 text / thinking 块，返回是否包含 thinking 块
     * <p>
     * 简化思考模式下，统一将 redacted_thinking 转换为 thinking 类型，去除 signature 字段；
     * 完整模式下保留原始类型和 signature。
     * </p>
     */
    private boolean rebuildTextAndThinkingBlocks(List<Object> content, UnifiedMessage msg, boolean simplifiedThinking) {
        boolean hasThinking = false;
        if (msg.getParts() == null) {
            return hasThinking;
        }

        // 第一遍：thinking 与服务端工具块（Anthropic 要求 thinking 在前，且 *_tool_result 必须紧随对应的 server_tool_use）
        for (UnifiedPart part : msg.getParts()) {
            if (isServerToolPart(part)) {
                // 服务端工具块（来自 Anthropic 历史或 Responses 的 web_search_call）：attributes 即原始块，原样回放
                if (part.getAttributes() != null) {
                    content.add(new LinkedHashMap<>(part.getAttributes()));
                }
            } else if ("thinking".equals(part.getType())) {
                hasThinking = true;
                content.add(buildThinkingBlock(part, simplifiedThinking));
            }
        }
        // 第二遍：文本块
        for (UnifiedPart part : msg.getParts()) {
            if ("text".equals(part.getType()) && part.getText() != null && !part.getText().isEmpty()) {
                Map<String, Object> block = new LinkedHashMap<>();
                block.put("type", "text");
                block.put("text", part.getText());
                attachCacheControl(block, part);
                content.add(block);
            }
        }
        return hasThinking;
    }

    private static boolean isServerToolPart(UnifiedPart part) {
        return UnifiedPart.TYPE_SERVER_TOOL_USE.equals(part.getType())
                || UnifiedPart.TYPE_WEB_SEARCH_TOOL_RESULT.equals(part.getType())
                || UnifiedPart.TYPE_CODE_EXECUTION_TOOL_RESULT.equals(part.getType());
    }

    /**
     * 构建单个 thinking content block
     * <p>
     * 简化模式：统一用 "thinking" 类型，去除 signature（第三方 API 如 MiMo 不支持）<br>
     * 完整模式：恢复原始类型（redacted_thinking → redacted_thinking），保留 signature
     * </p>
     */
    private Map<String, Object> buildThinkingBlock(UnifiedPart part, boolean simplifiedThinking) {
        Map<String, Object> thinking = new LinkedHashMap<>();

        // 简化模式：统一用 "thinking" 类型，去除 signature
        // 完整模式：恢复原始类型（redacted_thinking → redacted_thinking），保留 signature
        if (simplifiedThinking) {
            thinking.put("type", "thinking");
        } else {
            String originalType = part.getAttributes() != null
                    && "redacted_thinking".equals(part.getAttributes().get("anthropic_type"))
                    ? "redacted_thinking" : "thinking";
            thinking.put("type", originalType);
            if ("redacted_thinking".equals(originalType) && part.getAttributes().get("data") instanceof String data) {
                thinking.put("data", data);
                return thinking;
            }
        }

        thinking.put("thinking", part.getText() != null ? part.getText() : "");

        // 完整模式下保留 signature 字段
        if (!simplifiedThinking
                && part.getAttributes() != null
                && part.getAttributes().get("signature") instanceof String sig) {
            thinking.put("signature", sig);
        }

        attachCacheControl(thinking, part);
        return thinking;
    }

    /**
     * 跨协议兼容：当存在 tool_calls 但缺少 thinking 块时，注入最小 thinking 占位块
     * <p>
     * 使用空字符串作为 thinking 内容，因为：<br>
     * 1. 空字符串是最小化的有效值，不会影响 Provider 处理<br>
     * 2. 某些 Provider（如 DeepSeek）要求 thinking 块必须存在，但不要求非空<br>
     * 3. 避免使用 null 或特殊占位符可能导致的序列化问题
     * </p>
     */
    private void injectThinkingIfRequired(List<Object> content, boolean hasToolCalls, boolean hasThinking) {
        if (hasToolCalls && !hasThinking) {
            // OpenAI 格式无 thinking 块，但 Anthropic 兼容 Provider 要求
            // tool_use 前必须有 thinking 块，注入最小占位块
            Map<String, Object> placeholder = new LinkedHashMap<>();
            placeholder.put("type", "thinking");
            placeholder.put("thinking", "");
            content.add(placeholder);
        }
    }

    /**
     * 构建 tool_calls → tool_use content blocks
     */
    private void buildToolUseBlocks(List<Object> content, UnifiedMessage msg) {
        if (msg.getToolCalls() == null || msg.getToolCalls().isEmpty()) {
            return;
        }

        for (UnifiedToolCall tc : msg.getToolCalls()) {
            Map<String, Object> toolUse = new LinkedHashMap<>();
            toolUse.put("type", "tool_use");
            toolUse.put("id", tc.getId() != null ? tc.getId() : "");
            toolUse.put("name", tc.getToolName());
            // Anthropic 的 input 是 object 而非 JSON string
            toolUse.put("input", parseJsonArgs(tc.getArgumentsJson()));
            content.add(toolUse);
        }
    }

    /**
     * 构建简化的 assistant 消息格式
     * <p>
     * 如果只有单个 text 块，简化为字符串格式；否则保持 content 数组格式
     * </p>
     */
    private Map<String, Object> buildSimplifiedAssistantMessage(List<Object> content) {
        // 防御性检查：content 为空时返回空数组，避免序列化为 null
        if (content.isEmpty()) {
            return Map.of("role", "assistant", "content", List.of());
        }
        if (content.size() == 1 && content.getFirst() instanceof Map<?, ?> map
                && "text".equals(map.get("type")) && !map.containsKey("cache_control")) {
            // 纯文本且无 cache_control 时用字符串简化
            return Map.of("role", "assistant", "content", map.get("text"));
        }
        return Map.of("role", "assistant", "content", content);
    }

    /**
     * 构建工具定义（Anthropic 用 input_schema 而非 parameters）
     */
    private List<Map<String, Object>> buildTools(List<UnifiedTool> tools) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (UnifiedTool tool : tools) {
            // 内置工具：按 Anthropic 协议格式输出
            if ("server_web_search".equals(tool.getToolCategory())) {
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("type", "web_search_20250305");
                t.put("name", "web_search");
                result.add(t);
                continue;
            }
            if ("server_code_execution".equals(tool.getToolCategory())) {
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("type", "code_execution_20250522");
                t.put("name", "code_execution");
                result.add(t);
                continue;
            }

            // 自定义 function 工具
            Map<String, Object> toolDef = new LinkedHashMap<>();
            toolDef.put("name", tool.getName());
            if (tool.getDescription() != null) {
                toolDef.put("description", tool.getDescription());
            }
            if (tool.getInputSchema() != null) {
                toolDef.put("input_schema", ToolSchemaSanitizer.sanitize(
                        tool.getInputSchema(), ToolSchemaSanitizer.Target.ANTHROPIC, Boolean.TRUE.equals(tool.getStrict())));
            }
            if (tool.getStrict() != null) {
                toolDef.put("strict", tool.getStrict());
            }
            if (tool.getAllowedCallers() != null && !tool.getAllowedCallers().isEmpty()) {
                toolDef.put("allowed_callers", tool.getAllowedCallers());
            }
            if (tool.getDeferLoading() != null) {
                toolDef.put("defer_loading", tool.getDeferLoading());
            }
            result.add(toolDef);
        }
        return result;
    }

    /**
     * 构建 tool_choice（Anthropic 格式）
     * <p>
     * auto → {"type":"auto"}, required → {"type":"any"}, specific → {"type":"tool","name":...}
     * </p>
     */
    private Object buildToolChoice(UnifiedToolChoice choice, Boolean fallbackDisableParallel) {
        if (choice.getType() == null) {
            return null;
        }
        Boolean disableParallel = choice.getDisableParallelToolUse() != null
                ? choice.getDisableParallelToolUse() : fallbackDisableParallel;
        return switch (choice.getType()) {
            case "auto" -> {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("type", "auto");
                if (disableParallel != null) {
                    result.put("disable_parallel_tool_use", disableParallel);
                }
                yield result;
            }
            case "required" -> {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("type", "any");
                if (disableParallel != null) {
                    result.put("disable_parallel_tool_use", disableParallel);
                }
                yield result;
            }
            case "specific" -> {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("type", "tool");
                result.put("name", choice.getToolName());
                if (disableParallel != null) {
                    result.put("disable_parallel_tool_use", disableParallel);
                }
                yield result;
            }
            default -> null;
        };
    }

    // ==================== 响应解析 ====================

    /**
     * 解析非流式响应
     */
    private UnifiedResponse parseResponse(JsonNode json) {
        if ("error".equals(textOrNull(json.get("type")))) {
            JsonNode error = json.path("error");
            if (isContextLengthError(error)) {
                throw upstreamEventError(error, "context length exceeded");
            }
            String msg = error.path("message").asText("unknown error");
            throw new GatewayException(ErrorCode.PROVIDER_ERROR, "Anthropic error: " + msg);
        }

        List<UnifiedToolCall> toolCalls = new ArrayList<>();
        List<UnifiedPart> thinkingParts = new ArrayList<>();
        List<UnifiedPart> serverToolParts = new ArrayList<>();
        StringBuilder textBuilder = new StringBuilder();
        JsonNode contentArray = json.path("content");

        if (contentArray.isArray()) {
            for (int i = 0; i < contentArray.size(); i++) {
                JsonNode block = contentArray.get(i);
                String blockType = block.path("type").asText();
                if ("text".equals(blockType)) {
                    textBuilder.append(block.path("text").asText());
                } else if ("thinking".equals(blockType) || "redacted_thinking".equals(blockType)) {
                    UnifiedPart thinkingPart = new UnifiedPart();
                    thinkingPart.setType("thinking");
                    thinkingPart.setText(block.has("thinking") ? block.path("thinking").asText() : block.path("text").asText());
                    Map<String, Object> attributes = new LinkedHashMap<>();
                    attributes.put("anthropic_type", blockType);
                    if (block.has("data")) attributes.put("data", block.path("data").asText());
                    if (block.has("signature")) {
                        attributes.put("signature", block.path("signature").asText());
                    }
                    thinkingPart.setAttributes(attributes);
                    thinkingParts.add(thinkingPart);
                } else if ("tool_use".equals(blockType)) {
                    UnifiedToolCall call = new UnifiedToolCall();
                    call.setId(textOrNull(block.get("id")));
                    call.setType("function");
                    call.setToolName(block.path("name").asText());
                    // Anthropic input 是 object，序列化为 JSON string
                    call.setArgumentsJson(upstreamArguments(block.get("input"), false,
                            !com.code.aigateway.sdk.protocol.GenerationLimits.isIncomplete(mapFinishReason(textOrNull(json.get("stop_reason")))),
                            "content[" + i + "].input"));
                    toolCalls.add(call);
                } else if (UnifiedPart.TYPE_SERVER_TOOL_USE.equals(blockType)
                        || UnifiedPart.TYPE_WEB_SEARCH_TOOL_RESULT.equals(blockType)
                        || UnifiedPart.TYPE_CODE_EXECUTION_TOOL_RESULT.equals(blockType)) {
                    // 服务器端工具 content block：保留原始数据，存入 UnifiedPart
                    UnifiedPart serverToolPart = new UnifiedPart();
                    serverToolPart.setType(blockType);
                    Map<String, Object> blockMap = objectMapper.convertValue(block, new TypeReference<Map<String, Object>>() {});
                    serverToolPart.setAttributes(blockMap);
                    serverToolParts.add(serverToolPart);
                }
            }
        }

        UnifiedOutput output = new UnifiedOutput();
        output.setRole("assistant");
        List<UnifiedPart> outputParts = new ArrayList<>();
        if (!textBuilder.isEmpty()) {
            UnifiedPart part = new UnifiedPart();
            part.setType("text");
            part.setText(textBuilder.toString());
            outputParts.add(part);
        }
        outputParts.addAll(thinkingParts);
        outputParts.addAll(serverToolParts);
        output.setParts(outputParts);
        output.setToolCalls(toolCalls.isEmpty() ? null : toolCalls);

        UnifiedResponse response = new UnifiedResponse();
        response.setId(textOrNull(json.get("id")));
        response.setModel(textOrNull(json.get("model")));
        response.setProvider("anthropic");
        response.setNativePayload(json);
        response.setCreated(longOrNull(json.get("created_at")));
        response.setFinishReason(mapFinishReason(textOrNull(json.get("stop_reason"))));
        // 解析 stop_sequence（当 stop_reason=stop_sequence 时，Anthropic 返回匹配的序列文本）
        String stopSeq = textOrNull(json.get("stop_sequence"));
        if (stopSeq != null) {
            response.setStopSequence(stopSeq);
        }
        response.setUsage(parseAnthropicUsage(json.get("usage")));
        response.setOutputs(List.of(output));
        return response;
    }

    /**
     * 解析流式 SSE 事件（6 种 Anthropic event type）
     */
    private Flux<UnifiedStreamEvent> parseStreamEvent(ServerSentEvent<String> event, AnthropicStreamState state,
                                                       boolean nativeServerTools) {
        String data = event.data();
        if (data == null || data.isBlank()) {
            return Flux.empty();
        }

        JsonNode json;
        try {
            json = objectMapper.readTree(data);
        } catch (JsonProcessingException e) {
            return Flux.error(new GatewayException(ErrorCode.STREAM_PARSE_ERROR, "failed to parse Anthropic stream chunk"));
        }

        String eventType = textOrNull(json.get("type"));
        if (eventType == null) {
            return Flux.empty();
        }
        if (nativeServerTools && !"error".equals(eventType)) {
            Flux<UnifiedStreamEvent> nativeFrames = switch (eventType) {
                case "message_start" -> handleStart(json, state);
                case "message_delta" -> {
                    handleMessageDelta(json, state);
                    yield Flux.just(new UnifiedStreamEvent());
                }
                case "message_stop" -> finishStream(state);
                default -> Flux.just(new UnifiedStreamEvent());
            };
            return nativeFrames.doOnNext(frame -> {
                if (frame.getType() == null) frame.setType("anthropic_native");
                frame.setMetadata(Map.of("anthropic_event", eventType, "anthropic_data", data));
            });
        }

        return switch (eventType) {
            case "message_start" -> handleStart(json, state);
            case "content_block_start" -> handleContentBlockStart(json, state);
            case "content_block_delta" -> handleContentBlockDelta(json, state);
            case "content_block_stop" -> handleContentBlockStop(json, state);
            case "message_delta" -> handleMessageDelta(json, state);
            case "message_stop" -> finishStream(state);
            case "ping" -> Flux.empty();
            case "error" -> Flux.error(upstreamEventError(json.path("error"), "Anthropic stream error"));
            default -> Flux.empty();
        };
    }

    /** 将已收到停止原因的流标记为完整结束。 */
    private Flux<UnifiedStreamEvent> finishStream(AnthropicStreamState state) {
        UnifiedStreamEvent end = state.pendingEnd;
        state.pendingEnd = null;
        if (end != null && (!state.toolIds.isEmpty() || state.currentServerToolBlock != null)
                && !com.code.aigateway.sdk.protocol.GenerationLimits.isIncomplete(end.getFinishReason())) {
            return Flux.error(new GatewayException(ErrorCode.STREAM_PARSE_ERROR, "Anthropic tool block was not closed"));
        }
        return end == null ? Flux.error(new GatewayException(ErrorCode.STREAM_PARSE_ERROR,
                "Anthropic stream ended without stop_reason")) : Flux.just(end);
    }

    /** message_start: 捕获消息 ID 和初始 usage，发射 usage_only 事件供协议适配器生成 message_start */
    private Flux<UnifiedStreamEvent> handleStart(JsonNode json, AnthropicStreamState state) {
        JsonNode message = json.path("message");
        state.messageId = textOrNull(message.get("id"));
        mergeAnthropicUsage(state, message.get("usage"));
        // 发射 usage_only 事件，携带初始 usage（input_tokens + cache_read_input_tokens + cache_creation_input_tokens）
        // 协议适配器据此在首个事件前生成 message_start，确保 usage 字段出现在正确位置
        UnifiedUsage usage = new UnifiedUsage();
        usage.setInputTokens(state.inputTokens);
        usage.setOutputTokens(state.outputTokens != null ? state.outputTokens : 0);
        usage.setCachedInputTokens(state.cachedInputTokens);
        usage.setCacheCreationInputTokens(state.cacheCreationInputTokens);
        usage.setCacheCreation5mInputTokens(state.cacheCreation5mInputTokens);
        usage.setCacheCreation1hInputTokens(state.cacheCreation1hInputTokens);
        usage.setRawInputTokens(state.rawInputTokens);
        if (state.totalTokens != null) {
            usage.setTotalTokens(state.totalTokens);
        }
        UnifiedStreamEvent event = new UnifiedStreamEvent();
        event.setType(UnifiedStreamEvent.TYPE_USAGE_ONLY);
        event.setUsage(usage);
        return Flux.just(event);
    }

    /** content_block_start: tool_use / server_tool_use 等块开始时发射对应事件 */
    private Flux<UnifiedStreamEvent> handleContentBlockStart(JsonNode json, AnthropicStreamState state) {
        int index = json.path("index").asInt();
        JsonNode block = json.path("content_block");
        String blockType = block.path("type").asText();

        if ("redacted_thinking".equals(blockType)) {
            UnifiedStreamEvent e = new UnifiedStreamEvent();
            e.setType(UnifiedStreamEvent.TYPE_CONTENT_BLOCK);
            e.setOutputIndex(index);
            e.setContentBlock(objectMapper.convertValue(block, new TypeReference<Map<String, Object>>() {}));
            return Flux.just(e);
        }
        if ("tool_use".equals(blockType)) {
            String id = textOrNull(block.get("id"));
            state.openTool(index, id);
            UnifiedStreamEvent start = UnifiedStreamEvent.toolCall(id, block.path("name").asText(), index);
            JsonNode initial = block.path("input");
            if (!initial.isMissingNode() && !initial.isObject()) {
                return Flux.error(new GatewayException(ErrorCode.STREAM_PARSE_ERROR, "content_block.input must be an object"));
            }
            if (initial.isObject() && initial.isEmpty()) state.explicitEmptyInputs.add(index);
            if (initial.isObject() && !initial.isEmpty()) {
                UnifiedStreamEvent args = UnifiedStreamEvent.toolCallDelta(index, initial.toString());
                args.setToolCallId(id);
                return Flux.just(start, args);
            }
            return Flux.just(start);
        }

        // 服务器端工具 content block：捕获完整 block 数据，待 content_block_stop 时一次性透传
        // 设计取舍：server_tool_use 的 input_json_delta 和 web_search_tool_result 的 text_delta
        // 不再分多个事件发射，而是在 content_block_stop 时聚合为单个 content_block 事件，
        // 由 Adapter 编码为 content_block_start + content_block_stop 对。下游客户端可拿到完整数据，
        // 代价是丢失 server_tool_use 块内部的流式增量语义（此类块通常很短，影响可忽略）。
        if (UnifiedPart.TYPE_SERVER_TOOL_USE.equals(blockType)
                || UnifiedPart.TYPE_WEB_SEARCH_TOOL_RESULT.equals(blockType)
                || UnifiedPart.TYPE_CODE_EXECUTION_TOOL_RESULT.equals(blockType)) {
            state.openServer(index, objectMapper.convertValue(block, new TypeReference<Map<String, Object>>() {}));
        }
        return Flux.empty();
    }

    /** content_block_delta: 文本增量或工具参数增量 */
    private Flux<UnifiedStreamEvent> handleContentBlockDelta(JsonNode json, AnthropicStreamState state) {
        int index = json.path("index").asInt();
        JsonNode delta = json.path("delta");
        String deltaType = delta.path("type").asText();

        // 服务器端工具 block 的 delta（input_json_delta / text_delta in result）：
        // 不向前转发，统一在 content_block_stop 时聚合为完整 block 输出
        if (index == state.currentServerToolIndex && state.currentServerToolBlock != null) {
            if ("input_json_delta".equals(deltaType)) state.appendServer(delta.path("partial_json").asText(""), true);
            if ("text_delta".equals(deltaType)) state.appendServer(delta.path("text").asText(""), false);
            return Flux.empty();
        }

        if ("text_delta".equals(deltaType)) {
            UnifiedStreamEvent e = new UnifiedStreamEvent();
            e.setType("text_delta");
            e.setOutputIndex(index);
            e.setTextDelta(delta.path("text").asText());
            return Flux.just(e);
        }

        if ("thinking_delta".equals(deltaType)) {
            UnifiedStreamEvent e = new UnifiedStreamEvent();
            e.setType("thinking_delta");
            e.setOutputIndex(index);
            e.setThinkingDelta(delta.path("thinking").asText());
            return Flux.just(e);
        }

        if ("input_json_delta".equals(deltaType)) {
            String partial = delta.path("partial_json").asText();
            String id = state.toolIds.get(index);
            if (id == null) return Flux.error(new GatewayException(ErrorCode.STREAM_PARSE_ERROR, "Unmatched Anthropic tool argument delta"));
            if (!partial.isEmpty()) state.explicitEmptyInputs.remove(index);

            UnifiedStreamEvent e = new UnifiedStreamEvent();
            e.setType("tool_call_delta");
            e.setOutputIndex(index);
            e.setToolCallId(id);
            e.setArgumentsDelta(partial);
            return Flux.just(e);
        }
        if ("signature_delta".equals(deltaType)) {
            UnifiedStreamEvent e = new UnifiedStreamEvent();
            e.setType("signature_delta");
            e.setOutputIndex(index);
            e.setContentBlock(Map.of("type", deltaType, "signature", delta.path("signature").asText()));
            return Flux.just(e);
        }
        return Flux.empty();
    }

    /** content_block_stop: tool_use / server_tool_use 块结束时发射对应结束事件 */
    private Flux<UnifiedStreamEvent> handleContentBlockStop(JsonNode json, AnthropicStreamState state) {
        int index = json.path("index").asInt();
        String id = state.closeTool(index);
        if (id != null) {
            if (state.explicitEmptyInputs.remove(index)) {
                UnifiedStreamEvent empty = UnifiedStreamEvent.toolCallDelta(index, "{}");
                empty.setToolCallId(id);
                return Flux.just(empty);
            }
            return Flux.empty();
        }
        // 服务器端工具 block：发射聚合后的完整 block 事件，并重置状态
        if (index == state.currentServerToolIndex && state.currentServerToolBlock != null) {
            UnifiedStreamEvent e = new UnifiedStreamEvent();
            e.setType(UnifiedStreamEvent.TYPE_CONTENT_BLOCK);
            e.setOutputIndex(index);
            e.setContentBlock(state.closeServer());
            return Flux.just(e);
        }
        return Flux.empty();
    }

    /** Keep the final reason and usage until the upstream confirms message_stop. */
    private Flux<UnifiedStreamEvent> handleMessageDelta(JsonNode json, AnthropicStreamState state) {
        JsonNode delta = json.path("delta");
        JsonNode usageNode = json.path("usage");
        mergeAnthropicUsage(state, usageNode);

        UnifiedUsage usage = new UnifiedUsage();
        usage.setInputTokens(state.inputTokens);
        usage.setOutputTokens(state.outputTokens);
        usage.setCachedInputTokens(state.cachedInputTokens);
        usage.setCacheCreationInputTokens(state.cacheCreationInputTokens);
        usage.setCacheCreation5mInputTokens(state.cacheCreation5mInputTokens);
        usage.setCacheCreation1hInputTokens(state.cacheCreation1hInputTokens);
        usage.setRawInputTokens(state.rawInputTokens);
        if (state.totalTokens != null) {
            usage.setTotalTokens(state.totalTokens);
        } else if (usage.getInputTokens() != null && usage.getOutputTokens() != null) {
            usage.setTotalTokens(usage.getInputTokens() + usage.getOutputTokens());
        }

        UnifiedStreamEvent e = new UnifiedStreamEvent();
        e.setType("done");
        e.setFinishReason(mapFinishReason(textOrNull(delta.get("stop_reason"))));
        // 透传 stop_sequence（当 stop_reason=stop_sequence 时，Anthropic 在 delta 中返回匹配的序列文本）
        String stopSeq = textOrNull(delta.get("stop_sequence"));
        if (stopSeq != null) {
            e.setStopSequence(stopSeq);
        }
        e.setUsage(usage);
        if (e.getFinishReason() != null) state.pendingEnd = e;
        return Flux.empty();
    }

    // ==================== 工具方法 ====================

    private String resolveApiVersion(UnifiedRequest request) {
        // 优先使用客户端声明的 anthropic-version（透传），否则使用默认值
        String inbound = inboundHeader(request, "anthropic-version");
        return inbound != null ? inbound : DEFAULT_ANTHROPIC_VERSION;
    }

    /** Anthropic stop_reason → 统一 finishReason */
    private String mapFinishReason(String stopReason) {
        if (stopReason == null) return null;
        return switch (stopReason) {
            case "end_turn" -> "stop";
            case "max_tokens" -> "length";
            case "tool_use" -> "tool_calls";
            // stop_sequence 保持原样透传到 Unified，由 AnthropicProtocolAdapter.mapStopReason
            // 的原生值透传分支正确还原为 stop_sequence。若映射为 stop，同协议链路会丢失语义
            //（stop → end_turn）。跨协议时 stop_sequence 为非标准值，由下游 adapter 兜底处理。
            case "stop_sequence" -> "stop_sequence";
            default -> stopReason;
        };
    }

    /**
     * 解析 Anthropic usage（input_tokens / output_tokens / cache_read_input_tokens / cache_creation_input_tokens）。
     * <p>Anthropic 的 input_tokens 不含缓存部分，归一化为总输入 Token 以统一语义。</p>
     */
    private UnifiedUsage parseAnthropicUsage(JsonNode usageNode) {
        if (usageNode == null || usageNode.isNull() || usageNode.isMissingNode()) {
            return null;
        }
        UnifiedUsage usage = new UnifiedUsage();
        usage.setInputTokens(readIntField(usageNode, "input_tokens"));
        usage.setOutputTokens(readIntField(usageNode, "output_tokens"));
        Integer cacheReadTokens = readIntField(usageNode, "cache_read_input_tokens");
        if (cacheReadTokens != null) {
            usage.setCachedInputTokens(cacheReadTokens);
        }
        Integer cacheCreationTokens = readIntField(usageNode, "cache_creation_input_tokens");
        if (cacheCreationTokens != null) {
            usage.setCacheCreationInputTokens(cacheCreationTokens);
        }
        JsonNode cacheCreationDetail = usageNode.get("cache_creation");
        if (cacheCreationDetail != null && cacheCreationDetail.isObject()) {
            Integer ephemeral5m = readIntField(cacheCreationDetail, "ephemeral_5m_input_tokens");
            Integer ephemeral1h = readIntField(cacheCreationDetail, "ephemeral_1h_input_tokens");
            if (ephemeral5m != null) usage.setCacheCreation5mInputTokens(ephemeral5m);
            if (ephemeral1h != null) usage.setCacheCreation1hInputTokens(ephemeral1h);
        }
        // 保存原始值供协议编码还原，然后归一化为总量
        usage.setRawInputTokens(usage.getInputTokens());
        normalizeAnthropicInputTokens(usage);
        return usage;
    }

    /**
     * 合并流式 Anthropic usage，兼容输入 token 与缓存字段可能在不同事件分批到达的情况。
     * <p>始终以 {@code state.rawInputTokens} 保存 Anthropic 净输入值，每次重新计算归一化总量
     * {@code state.inputTokens = rawInputTokens + cacheRead + cacheCreation}，彻底杜绝双重累加。</p>
     */
    private void mergeAnthropicUsage(AnthropicStreamState state, JsonNode usageNode) {
        if (usageNode == null || usageNode.isNull() || usageNode.isMissingNode()) {
            return;
        }
        Integer inputTokens = readIntField(usageNode, "input_tokens");
        Integer outputTokens = readIntField(usageNode, "output_tokens");
        Integer totalTokens = readIntField(usageNode, "total_tokens");
        Integer cacheReadTokens = readIntField(usageNode, "cache_read_input_tokens");
        Integer cacheCreationTokens = readIntField(usageNode, "cache_creation_input_tokens");

        if (inputTokens != null) {
            state.rawInputTokens = inputTokens;
        }
        if (outputTokens != null) {
            state.outputTokens = outputTokens;
        }
        if (cacheReadTokens != null) {
            state.cachedInputTokens = cacheReadTokens;
        }
        if (cacheCreationTokens != null) {
            state.cacheCreationInputTokens = cacheCreationTokens;
        }
        JsonNode cacheCreationDetail = usageNode.get("cache_creation");
        if (cacheCreationDetail != null && cacheCreationDetail.isObject()) {
            Integer ephemeral5m = readIntField(cacheCreationDetail, "ephemeral_5m_input_tokens");
            Integer ephemeral1h = readIntField(cacheCreationDetail, "ephemeral_1h_input_tokens");
            if (ephemeral5m != null) state.cacheCreation5mInputTokens = ephemeral5m;
            if (ephemeral1h != null) state.cacheCreation1hInputTokens = ephemeral1h;
        }

        int cachedTotal = nullToZero(state.cachedInputTokens) + nullToZero(state.cacheCreationInputTokens);
        if (state.rawInputTokens != null) {
            state.inputTokens = state.rawInputTokens + cachedTotal;
        }
        if (state.inputTokens != null && state.outputTokens != null) {
            state.totalTokens = state.inputTokens + state.outputTokens;
        } else if (totalTokens != null) {
            state.totalTokens = totalTokens + cachedTotal;
        }
    }

    /**
     * 归一化 Anthropic inputTokens：将缓存读取和写入 Token 合并到 inputTokens，
     * 使 UnifiedUsage.inputTokens 语义与 OpenAI 一致（总量而非净量）。
     * <p>同时重新计算 totalTokens。</p>
     */
    private void normalizeAnthropicInputTokens(UnifiedUsage usage) {
        int cachedTotal = nullToZero(usage.getCachedInputTokens()) + nullToZero(usage.getCacheCreationInputTokens());
        if (usage.getInputTokens() != null && cachedTotal > 0) {
            usage.setInputTokens(usage.getInputTokens() + cachedTotal);
        }
        if (usage.getInputTokens() != null && usage.getOutputTokens() != null) {
            usage.setTotalTokens(usage.getInputTokens() + usage.getOutputTokens());
        }
    }

    private static int nullToZero(Integer value) {
        return value != null ? value : 0;
    }

}
