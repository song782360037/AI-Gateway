package com.code.aigateway.provider.openai;

import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.core.capability.ReasoningSemanticMapper;
import com.code.aigateway.core.protocol.NativeHistoryRepair;
import com.code.aigateway.core.resilience.CircuitBreakerManager;
import com.code.aigateway.sdk.model.UnifiedMessage;
import com.code.aigateway.sdk.model.UnifiedGenerationConfig;
import com.code.aigateway.sdk.model.UnifiedOutput;
import com.code.aigateway.sdk.model.UnifiedPart;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedResponse;
import com.code.aigateway.sdk.model.UnifiedResponseFormat;
import com.code.aigateway.sdk.model.UnifiedReasoningConfig;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.code.aigateway.sdk.model.UnifiedTool;
import com.code.aigateway.sdk.model.UnifiedToolCall;
import com.code.aigateway.sdk.model.UnifiedToolChoice;
import com.code.aigateway.sdk.model.UnifiedUsage;
import com.code.aigateway.sdk.protocol.StreamRetentionBudget;
import com.code.aigateway.sdk.protocol.ToolCallSlots;
import com.code.aigateway.provider.AbstractProviderClient;
import com.code.aigateway.provider.ProviderType;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * OpenAI Chat Completions 提供商客户端
 * <p>
 * 负责把统一请求模型转换为 OpenAI Chat Completions 兼容请求，
 * 并将上游响应重新映射为统一响应模型。
 * </p>
 *
 * @author sst
 */
@Component
@Slf4j
public class OpenAiProviderClient extends AbstractProviderClient {

    private static final String CHAT_COMPLETIONS_PATH = "/v1/chat/completions";
    private static final String EMBEDDINGS_PATH = "/v1/embeddings";
    private static final String RERANK_PATH = "/v1/rerank";

    private final ReasoningSemanticMapper reasoningSemanticMapper;

    public OpenAiProviderClient(ReactorClientHttpConnector httpConnector,
                                ObjectMapper objectMapper,
                                GatewayProperties gatewayProperties,
                                CircuitBreakerManager circuitBreakerManager,
                                ReasoningSemanticMapper reasoningSemanticMapper) {
        super(httpConnector, objectMapper, gatewayProperties, circuitBreakerManager);
        this.reasoningSemanticMapper = reasoningSemanticMapper;
    }

    @Override
    public ProviderType getProviderType() {
        return ProviderType.OPENAI;
    }

    @Override
    public Mono<UnifiedResponse> chat(UnifiedRequest request) {
        Map<String, Object> requestBody = buildRequestBody(request, false);
        String providerCode = resolveRuntimeConfig(request).providerName();
        Mono<UnifiedResponse> call = withKeyDegradedRetry(request, config -> {
            Mono<JsonNode> responseMono = buildWebClient(config, extractCorrelationId(request))
                    .post()
                    .uri(CHAT_COMPLETIONS_PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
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
                    .map(this::parseChatResponse);
        });
        return withCircuitBreaker(providerCode, request.getModel(), call)
                .onErrorMap(this::mapTransportError);
    }

    @Override
    public Flux<UnifiedStreamEvent> streamChat(UnifiedRequest request) {
        Map<String, Object> requestBody = buildRequestBody(request, true);
        String providerCode = resolveRuntimeConfig(request).providerName();
        AtomicBoolean firstTokenReceived = new AtomicBoolean(false);

        Flux<UnifiedStreamEvent> call = withStreamKeyDegradedRetry(request, config -> {
            // 每次 Key 重试使用全新的状态，避免残留脏数据
            StreamState state = new StreamState();
            Flux<ServerSentEvent<String>> sseFlux = applyStreamTimeouts(
                    buildWebClient(config, extractCorrelationId(request))
                            .post()
                            .uri(CHAT_COMPLETIONS_PATH)
                            .contentType(MediaType.APPLICATION_JSON)
                            .accept(MediaType.TEXT_EVENT_STREAM)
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
                    .concatMap(event -> parseStreamEvent(event, state));
        }, firstTokenReceived);
        return withCircuitBreakerFlux(providerCode, request.getModel(), call)
                .onErrorMap(this::mapTransportError);
    }

    // ==================== Embedding ====================

    @Override
    public Mono<UnifiedResponse> embedding(UnifiedRequest request) {
        Map<String, Object> requestBody = buildEmbeddingRequestBody(request);
        String providerCode = resolveRuntimeConfig(request).providerName();
        Mono<UnifiedResponse> call = withKeyDegradedRetry(request, config -> {
            Mono<JsonNode> responseMono = buildWebClient(config, extractCorrelationId(request))
                    .post()
                    .uri(EMBEDDINGS_PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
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
                    .map(this::parseEmbeddingResponse);
        });
        return withCircuitBreaker(providerCode, request.getModel(), call)
                .onErrorMap(this::mapTransportError);
    }

    private Map<String, Object> buildEmbeddingRequestBody(UnifiedRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", request.getModel());
        // 验证必填字段
        if (request.getEmbeddingInput() == null) {
            throw new GatewayException(ErrorCode.INVALID_REQUEST, "embedding input is required");
        }
        body.put("input", request.getEmbeddingInput());
        if (request.getEmbeddingDimensions() != null) {
            body.put("dimensions", request.getEmbeddingDimensions());
        }
        if (request.getEmbeddingEncodingFormat() != null) {
            body.put("encoding_format", request.getEmbeddingEncodingFormat());
        }
        return body;
    }

    private UnifiedResponse parseEmbeddingResponse(JsonNode json) {
        UnifiedResponse response = new UnifiedResponse();
        response.setId(textOrNull(json.get("id")));
        response.setModel(textOrNull(json.get("model")));
        response.setProvider("openai");

        // 解析 usage
        response.setUsage(parseUsage(json.get("usage")));

        // 解析 embedding data
        JsonNode dataNode = json.get("data");
        if (dataNode != null && dataNode.isArray()) {
            List<UnifiedResponse.EmbeddingData> embeddingDataList = new ArrayList<>();
            for (JsonNode item : dataNode) {
                UnifiedResponse.EmbeddingData embeddingData = new UnifiedResponse.EmbeddingData();
                embeddingData.setIndex(item.has("index") ? item.get("index").asInt() : 0);
                // embedding 可以是 double[] 或 base64 String
                JsonNode embeddingNode = item.get("embedding");
                if (embeddingNode != null && embeddingNode.isArray()) {
                    double[] doubles = new double[embeddingNode.size()];
                    for (int i = 0; i < embeddingNode.size(); i++) {
                        doubles[i] = embeddingNode.get(i).asDouble();
                    }
                    embeddingData.setEmbedding(new UnifiedResponse.EmbeddingValue.FloatArray(doubles));
                } else if (embeddingNode != null && embeddingNode.isTextual()) {
                    embeddingData.setEmbedding(new UnifiedResponse.EmbeddingValue.Base64String(embeddingNode.asText()));
                }
                embeddingDataList.add(embeddingData);
            }
            response.setEmbeddingData(embeddingDataList);
        }

        return response;
    }

    // ==================== Rerank ====================

    @Override
    public Mono<UnifiedResponse> rerank(UnifiedRequest request) {
        Map<String, Object> requestBody = buildRerankRequestBody(request);
        String providerCode = resolveRuntimeConfig(request).providerName();
        Mono<UnifiedResponse> call = withKeyDegradedRetry(request, config -> {
            Mono<JsonNode> responseMono = buildWebClient(config, extractCorrelationId(request))
                    .post()
                    .uri(RERANK_PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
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
                    .map(this::parseRerankResponse);
        });
        return withCircuitBreaker(providerCode, request.getModel(), call)
                .onErrorMap(this::mapTransportError);
    }

    private Map<String, Object> buildRerankRequestBody(UnifiedRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", request.getModel());
        // 验证必填字段
        if (request.getRerankQuery() == null) {
            throw new GatewayException(ErrorCode.INVALID_REQUEST, "rerank query is required");
        }
        body.put("query", request.getRerankQuery());
        if (request.getRerankDocuments() == null || request.getRerankDocuments().isEmpty()) {
            throw new GatewayException(ErrorCode.INVALID_REQUEST, "rerank documents is required and must not be empty");
        }
        body.put("documents", request.getRerankDocuments());
        if (request.getRerankTopN() != null) {
            body.put("top_n", request.getRerankTopN());
        }
        if (request.getRerankReturnDocuments() != null) {
            body.put("return_documents", request.getRerankReturnDocuments());
        }
        return body;
    }

    private UnifiedResponse parseRerankResponse(JsonNode json) {
        UnifiedResponse response = new UnifiedResponse();
        response.setId(textOrNull(json.get("id")));
        response.setModel(textOrNull(json.get("model")));
        response.setProvider("openai");

        // 解析 usage（格式可能为 { total_tokens, prompt_tokens }）
        response.setUsage(parseUsage(json.get("usage")));

        // 解析 results
        JsonNode resultsNode = json.get("results");
        if (resultsNode != null && resultsNode.isArray()) {
            List<UnifiedResponse.RerankResult> rerankResults = new ArrayList<>();
            for (JsonNode item : resultsNode) {
                UnifiedResponse.RerankResult result = new UnifiedResponse.RerankResult();
                result.setIndex(item.has("index") ? item.get("index").asInt() : 0);
                if (item.has("relevance_score")) {
                    result.setRelevanceScore(item.get("relevance_score").asDouble());
                }
                // document 可能是对象 { "text": "..." } 或字符串
                JsonNode docNode = item.get("document");
                if (docNode != null && !docNode.isNull()) {
                    if (docNode.isObject() && docNode.has("text")) {
                        result.setDocument(docNode.get("text").asText());
                    } else if (docNode.isTextual()) {
                        result.setDocument(docNode.asText());
                    }
                }
                rerankResults.add(result);
            }
            response.setRerankResults(rerankResults);
        }

        return response;
    }

    // ==================== 请求构建 ====================

    private Map<String, Object> buildRequestBody(UnifiedRequest request, boolean stream) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", request.getModel());
        // 同协议时直接回放客户端原始 messages（回放前做工具配对修复），跳过重建
        Object nativeMessages = nativeHistoryField(request, "openai-chat", "messages");
        body.put("messages", nativeMessages != null
                ? NativeHistoryRepair.repairChatMessages(nativeMessages)
                : buildMessages(request));
        body.put("stream", stream);

        // 流式请求时要求上游返回 usage 统计
        if (stream) {
            body.put("stream_options", Map.of("include_usage", true));
        }

        if (request.getGenerationConfig() != null) {
            if (request.getGenerationConfig().getTemperature() != null) {
                body.put("temperature", request.getGenerationConfig().getTemperature());
            }
            if (request.getGenerationConfig().getTopP() != null) {
                body.put("top_p", request.getGenerationConfig().getTopP());
            }
            if (request.getGenerationConfig().getMaxOutputTokens() != null) {
                // 沿用客户端声明最大输出 token 时的参数名：o 系列 / GPT-5 拒绝 max_tokens，
                // 而部分第三方兼容上游只认识 max_tokens
                Object param = request.getGenerationConfig().getMetadata() != null
                        ? request.getGenerationConfig().getMetadata().get(UnifiedGenerationConfig.MAX_TOKENS_PARAM_KEY)
                        : null;
                body.put(param instanceof String name ? name : "max_tokens", request.getGenerationConfig().getMaxOutputTokens());
            }
            if (request.getGenerationConfig().getStopSequences() != null && !request.getGenerationConfig().getStopSequences().isEmpty()) {
                body.put("stop", request.getGenerationConfig().getStopSequences());
            }
            // 频率/存在惩罚
            if (request.getGenerationConfig().getFrequencyPenalty() != null) {
                body.put("frequency_penalty", request.getGenerationConfig().getFrequencyPenalty());
            }
            if (request.getGenerationConfig().getPresencePenalty() != null) {
                body.put("presence_penalty", request.getGenerationConfig().getPresencePenalty());
            }
            // 随机种子 / 用户标识 / 候选数量
            if (request.getGenerationConfig().getSeed() != null) {
                body.put("seed", request.getGenerationConfig().getSeed());
            }
            if (request.getGenerationConfig().getUser() != null && !request.getGenerationConfig().getUser().isBlank()) {
                body.put("user", request.getGenerationConfig().getUser());
            }
            if (request.getGenerationConfig().getN() != null) {
                body.put("n", request.getGenerationConfig().getN());
            }
            // logprobs
            if (request.getGenerationConfig().getLogprobs() != null) {
                body.put("logprobs", request.getGenerationConfig().getLogprobs());
            }
            if (request.getGenerationConfig().getTopLogprobs() != null) {
                body.put("top_logprobs", request.getGenerationConfig().getTopLogprobs());
            }
            // 并行工具调用（直接来源）
            if (request.getGenerationConfig().getParallelToolCalls() != null) {
                body.put("parallel_tool_calls", request.getGenerationConfig().getParallelToolCalls());
            }
            // reasoning 参数输出：OpenAI Chat 标准仅支持 reasoning_effort，不输出 thinking 对象
            if (request.getGenerationConfig().getReasoning() != null) {
                UnifiedReasoningConfig reasoning = request.getGenerationConfig().getReasoning();
                String reasoningEffort = reasoningSemanticMapper.toOpenAiEffort(reasoning);
                if (reasoningEffort != null && !reasoningEffort.isBlank()) {
                    body.put("reasoning_effort", reasoningEffort);
                }
            }
        }

        if (request.getTools() != null && !request.getTools().isEmpty()) {
            body.put("tools", buildTools(request.getTools()));
            log.info("[OpenAI-Request] model={}, stream={}, 转发 tools 数量={}, toolChoice={}, messages数={}",
                    request.getModel(), stream, request.getTools().size(), request.getToolChoice(),
                    request.getMessages() != null ? request.getMessages().size() : 0);
        } else if (log.isDebugEnabled()) {
            log.debug("[OpenAI-Request] model={}, stream={}, 未检测到 tools", request.getModel(), stream);
        }
        if (request.getToolChoice() != null) {
            body.put("tool_choice", buildToolChoice(request.getToolChoice()));
            // 跨协议兼容：Anthropic disable_parallel_tool_use=true 映射为 OpenAI parallel_tool_calls=false
            // 仅在用户未显式设置 parallelToolCalls 时回填，避免覆盖显式配置
            if (request.getGenerationConfig() != null
                    && request.getGenerationConfig().getParallelToolCalls() == null
                    && Boolean.TRUE.equals(request.getToolChoice().getDisableParallelToolUse())) {
                body.put("parallel_tool_calls", false);
            }
        }
        if (request.getResponseFormat() != null) {
            body.put("response_format", buildResponseFormat(request.getResponseFormat()));
        }
        // 同协议：网关没有统一表示的 OpenAI 专有参数原样回放，避免重建丢失
        //（messages 已在上方按协议回放或重建，不再重复回放）
        preserveNativeHistory(request, body, "openai-chat", "store", "service_tier", "prompt_cache_key",
                "safety_identifier", "logit_bias", "prediction", "web_search_options", "audio", "modalities",
                "verbosity", "metadata");
        return body;
    }

    private List<Map<String, Object>> buildMessages(UnifiedRequest request) {
        List<Map<String, Object>> messages = new ArrayList<>();
        if (request.getSystemPrompt() != null && !request.getSystemPrompt().isBlank()) {
            messages.add(Map.of("role", "system", "content", request.getSystemPrompt()));
        }
        if (request.getMessages() == null) {
            return messages;
        }

        // OpenAI Chat 的 tool 消息只能是文本：其中的图片按 tool_call_id 暂存，配对修复后挪到紧随的 user 消息
        Map<String, List<UnifiedPart>> toolImages = new LinkedHashMap<>();
        for (UnifiedMessage msg : request.getMessages()) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("role", msg.getRole());
            if (msg.getToolCallId() != null) {
                map.put("tool_call_id", msg.getToolCallId());
            }
            if (msg.getToolCalls() != null && !msg.getToolCalls().isEmpty()) {
                map.put("tool_calls", buildToolCalls(msg.getToolCalls()));
            }

            if ("tool".equals(msg.getRole())) {
                map.put("content", buildToolContent(msg, toolImages));
            } else {
                // 分离 thinking 和其他内容，thinking 转为 reasoning_content 回传上游
                ThinkingExtraction extraction = extractThinking(msg.getParts());
                map.put("content", extraction.content);
                if (extraction.reasoningContent != null && "assistant".equals(msg.getRole())) {
                    map.put("reasoning_content", extraction.reasoningContent);
                }
            }

            messages.add(map);
        }
        repairToolPairing(messages);
        hoistToolResultImages(messages, toolImages);
        return messages;
    }

    /** tool 消息里的图片被挪到紧随的 user 消息时，留在 tool 消息中的关联说明。 */
    private static final String TOOL_RESULT_IMAGE_NOTE = NativeHistoryRepair.TOOL_RESULT_IMAGE_NOTE;

    /** tool 消息里的文件被挪到紧随的 user 消息时，留在 tool 消息中的关联说明。 */
    private static final String TOOL_RESULT_FILE_NOTE = NativeHistoryRepair.TOOL_RESULT_FILE_NOTE;

    /**
     * 构建 tool 消息的文本内容；图片与文件不能放在 OpenAI Chat 的 tool 消息里，按 tool_call_id 暂存待挪移。
     */
    private String buildToolContent(UnifiedMessage msg, Map<String, List<UnifiedPart>> toolImages) {
        // OpenAI Chat 的 tool 消息没有 is_error 字段，以文本说明保留错误语义
        StringBuilder text = new StringBuilder(Boolean.TRUE.equals(msg.getToolResultError()) ? TOOL_RESULT_ERROR_NOTE : "");
        List<UnifiedPart> media = new ArrayList<>();
        if (msg.getParts() != null) {
            for (UnifiedPart part : msg.getParts()) {
                if ("image".equals(part.getType()) || UnifiedPart.TYPE_FILE.equals(part.getType())) {
                    media.add(part);
                } else if ("text".equals(part.getType())) {
                    if (part.getText() != null && !part.getText().isEmpty()) {
                        if (!text.isEmpty()) {
                            text.append("\n");
                        }
                        text.append(part.getText());
                    }
                } else {
                    throw new GatewayException(ErrorCode.INVALID_REQUEST, "unsupported message part type: " + part.getType());
                }
            }
        }
        if (!media.isEmpty() && msg.getToolCallId() != null) {
            toolImages.put(msg.getToolCallId(), media);
            if (!text.isEmpty()) {
                text.append("\n");
            }
            text.append(allImages(media) ? TOOL_RESULT_IMAGE_NOTE : TOOL_RESULT_FILE_NOTE);
        }
        return text.toString();
    }

    private static boolean allImages(List<UnifiedPart> media) {
        return media.stream().allMatch(part -> "image".equals(part.getType()));
    }

    /**
     * 将 tool 消息中的图片挪到紧随该轮所有 tool 消息之后的 user 消息。
     * <p>
     * OpenAI Chat 的 tool 消息只能携带文本，而视觉模型需要看到截图类工具返回的图片；
     * 若紧跟的本就是 user 消息（如 Anthropic 同轮的文本），合并进去避免连续两条 user 消息。
     * 没有对应 tool_call 而被 {@link #repairToolPairing} 丢弃的 tool 消息，其图片一并丢弃。
     * </p>
     */
    private void hoistToolResultImages(List<Map<String, Object>> messages, Map<String, List<UnifiedPart>> toolImages) {
        if (toolImages.isEmpty()) {
            return;
        }
        List<Map<String, Object>> result = new ArrayList<>();
        List<String> runWithImages = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            Map<String, Object> message = messages.get(i);
            result.add(message);
            if (!"tool".equals(message.get("role"))) {
                continue;
            }
            if (message.get("tool_call_id") instanceof String id && toolImages.containsKey(id)) {
                runWithImages.add(id);
            }
            boolean runEnds = i + 1 >= messages.size() || !"tool".equals(messages.get(i + 1).get("role"));
            if (!runEnds || runWithImages.isEmpty()) {
                continue;
            }
            List<Object> parts = buildHoistedImageParts(runWithImages, toolImages);
            Map<String, Object> next = i + 1 < messages.size() ? messages.get(i + 1) : null;
            if (next != null && "user".equals(next.get("role"))) {
                mergeIntoUserMessage(next, parts);
            } else {
                Map<String, Object> user = new LinkedHashMap<>();
                user.put("role", "user");
                user.put("content", parts);
                result.add(user);
            }
            runWithImages.clear();
        }
        messages.clear();
        messages.addAll(result);
    }

    /** 每个 tool_call 一条带 tool_call_id 的说明，后跟其图片/文件，便于模型把附件与工具结果对应。 */
    private List<Object> buildHoistedImageParts(List<String> toolCallIds, Map<String, List<UnifiedPart>> toolImages) {
        List<Object> parts = new ArrayList<>();
        for (String toolCallId : toolCallIds) {
            List<UnifiedPart> media = toolImages.get(toolCallId);
            parts.add(Map.of("type", "text", "text", hoistedMediaNote(toolCallId, media)));
            for (UnifiedPart item : media) {
                parts.add("image".equals(item.getType()) ? buildImagePart(item) : buildFilePart(item));
            }
        }
        return parts;
    }

    private static String hoistedMediaNote(String toolCallId, List<UnifiedPart> media) {
        boolean anyImages = media.stream().anyMatch(part -> "image".equals(part.getType()));
        return NativeHistoryRepair.mediaNote(toolCallId, media.size(), allImages(media), anyImages);
    }

    private void mergeIntoUserMessage(Map<String, Object> user, List<Object> leadingParts) {
        List<Object> merged = new ArrayList<>(leadingParts);
        if (user.get("content") instanceof List<?> existing) {
            merged.addAll(existing);
        } else if (user.get("content") instanceof String text && !text.isEmpty()) {
            merged.add(Map.of("type", "text", "text", text));
        }
        user.put("content", merged);
    }

    /** 被中断、没有结果回传的工具调用所使用的占位结果文本。 */
    private static final String INTERRUPTED_TOOL_RESULT = NativeHistoryRepair.INTERRUPTED_TOOL_RESULT;

    /** Anthropic is_error 的 tool_result 在 OpenAI 协议中没有对应字段，以该文本说明保留其语义。 */
    static final String TOOL_RESULT_ERROR_NOTE = "[Tool execution failed]";

    /** 为纯文本的工具结果加上错误说明；供 Responses 上游的 function_call_output 复用。 */
    static String withToolResultErrorNote(String text) {
        return text == null || text.isEmpty() ? TOOL_RESULT_ERROR_NOTE : TOOL_RESULT_ERROR_NOTE + "\n" + text;
    }

    /**
     * 修复 tool_calls / tool 消息配对，避免上游因不完整的工具序列返回 400。
     * <ul>
     *   <li>丢弃没有对应 tool_call 的 tool 消息（孤儿结果，常见于客户端截断历史）</li>
     *   <li>为没有 tool 消息的 tool_call 补一条占位结果（被中断的工具调用）</li>
     * </ul>
     */
    private void repairToolPairing(List<Map<String, Object>> messages) {
        Map<String, String> openCallIds = new LinkedHashMap<>();
        List<Map<String, Object>> repaired = new ArrayList<>();
        for (Map<String, Object> message : messages) {
            String role = String.valueOf(message.get("role"));
            if (!"tool".equals(role)) {
                // tool 消息必须紧跟带 tool_calls 的 assistant 消息，占位结果要在下一条非 tool 消息之前补齐
                flushPendingToolResults(repaired, openCallIds);
            }
            if ("assistant".equals(role)) {
                if (message.get("tool_calls") instanceof List<?> calls) {
                    for (Object call : calls) {
                        if (call instanceof Map<?, ?> map && map.get("id") instanceof String id) {
                            openCallIds.put(id, map.get("function") instanceof Map<?, ?> fn ? String.valueOf(fn.get("name")) : "");
                        }
                    }
                }
            } else if ("tool".equals(role)) {
                if (!(message.get("tool_call_id") instanceof String id) || !openCallIds.containsKey(id)) {
                    log.warn("[OpenAI] 丢弃没有对应 tool_call 的工具结果: toolCallId={}", message.get("tool_call_id"));
                    continue;
                }
                openCallIds.remove(id);
            }
            repaired.add(message);
        }
        flushPendingToolResults(repaired, openCallIds);
        messages.clear();
        messages.addAll(repaired);
    }

    /** 为仍未收到结果的 tool_call 补占位 tool 消息。 */
    private void flushPendingToolResults(List<Map<String, Object>> messages, Map<String, String> openCallIds) {
        for (Map.Entry<String, String> call : openCallIds.entrySet()) {
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("role", "tool");
            tool.put("tool_call_id", call.getKey());
            tool.put("content", INTERRUPTED_TOOL_RESULT);
            messages.add(tool);
        }
        openCallIds.clear();
    }

    /**
     * 从 parts 中分离 thinking 内容和正常 content。
     * thinking 部分合并为 reasoning_content 字符串，其余部分构建为 OpenAI Chat content。
     */
    private ThinkingExtraction extractThinking(List<UnifiedPart> parts) {
        ThinkingExtraction result = new ThinkingExtraction();
        if (parts == null || parts.isEmpty()) {
            result.content = "";
            return result;
        }

        // 分离 thinking 和 supported parts
        StringBuilder reasoning = new StringBuilder();
        List<UnifiedPart> supported = new ArrayList<>();
        for (UnifiedPart part : parts) {
            if ("thinking".equals(part.getType())) {
                if (part.getText() != null && !part.getText().isEmpty()) {
                    if (!reasoning.isEmpty()) {
                        reasoning.append("\n");
                    }
                    reasoning.append(part.getText());
                }
                continue;
            }
            supported.add(part);
        }

        // thinking 内容
        result.reasoningContent = reasoning.isEmpty() ? null : reasoning.toString();

        // 正常 content
        if (supported.isEmpty()) {
            result.content = "";
        } else if (supported.size() == 1 && "text".equals(supported.get(0).getType())) {
            result.content = supported.get(0).getText() == null ? "" : supported.get(0).getText();
        } else {
            List<Map<String, Object>> content = new ArrayList<>();
            for (UnifiedPart part : supported) {
                if ("text".equals(part.getType())) {
                    content.add(Map.of("type", "text", "text", part.getText() == null ? "" : part.getText()));
                } else if ("image".equals(part.getType())) {
                    content.add(buildImagePart(part));
                } else if (UnifiedPart.TYPE_FILE.equals(part.getType())) {
                    content.add(buildFilePart(part));
                } else {
                    throw new GatewayException(ErrorCode.INVALID_REQUEST, "unsupported message part type: " + part.getType());
                }
            }
            result.content = content;
        }
        return result;
    }

    /** OpenAI Chat 多模态图片 part：{type:"image_url", image_url:{url, detail?}} */
    private Map<String, Object> buildImagePart(UnifiedPart part) {
        Map<String, Object> imageUrl = new LinkedHashMap<>();
        imageUrl.put("url", resolveImageUrl(part));
        if (part.getAttributes() != null && part.getAttributes().get("detail") != null) {
            imageUrl.put("detail", part.getAttributes().get("detail"));
        }
        return Map.of("type", "image_url", "image_url", imageUrl);
    }

    /**
     * OpenAI Chat 的音频/文件 part：音频还原为 {@code input_audio}，其余还原为 {@code file}。
     * <p>入站 {@code input_audio} 与 {@code file} 都归一为 {@link UnifiedPart#TYPE_FILE}，
     * 这里按 MIME 前缀区分，避免音频输入与 PDF 输入在 Chat 上游路径上被拒。</p>
     */
    private Map<String, Object> buildFilePart(UnifiedPart part) {
        String mime = part.getFileMimeType() != null ? part.getFileMimeType() : part.getMimeType();
        if (mime != null && mime.startsWith("audio/")) {
            Map<String, Object> audio = new LinkedHashMap<>();
            audio.put("data", part.getBase64Data() != null ? part.getBase64Data() : "");
            audio.put("format", mime.substring("audio/".length()));
            return Map.of("type", "input_audio", "input_audio", audio);
        }
        Map<String, Object> file = new LinkedHashMap<>();
        if (part.getFileName() != null) {
            file.put("filename", part.getFileName());
        }
        if (part.getBase64Data() != null) {
            file.put("file_data", mime != null
                    ? "data:" + mime + ";base64," + part.getBase64Data()
                    : part.getBase64Data());
        }
        if (part.getFileUri() != null) {
            file.put("file_id", part.getFileUri());
        }
        return Map.of("type", "file", "file", file);
    }

    /** thinking 提取结果 */
    private static class ThinkingExtraction {
        Object content;
        String reasoningContent;
    }

    private List<Map<String, Object>> buildTools(List<UnifiedTool> tools) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (UnifiedTool tool : tools) {
            // OpenAI Chat Completions 仅支持具名 function 工具，跳过来自 Responses/Anthropic/Gemini 的无名服务端内置工具
            if (tool.getName() == null || tool.getName().isBlank()
                    || (tool.getToolCategory() != null && tool.getToolCategory().startsWith("server_"))) {
                log.debug("[OpenAI] 跳过非 function 工具: name={}, category={}, type={}",
                        tool.getName(), tool.getToolCategory(), tool.getType());
                continue;
            }
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", tool.getName());
            if (tool.getDescription() != null) {
                function.put("description", tool.getDescription());
            }
            if (tool.getInputSchema() != null) {
                function.put("parameters", tool.getInputSchema());
            }
            if (tool.getStrict() != null) {
                function.put("strict", tool.getStrict());
            }
            result.add(Map.of(
                    "type", "function",
                    "function", function
            ));
        }
        return result;
    }

    private Object buildToolChoice(UnifiedToolChoice toolChoice) {
        if (toolChoice.getType() == null) {
            return null;
        }
        if (!"specific".equals(toolChoice.getType())) {
            return toolChoice.getType();
        }
        // 使用 LinkedHashMap 避免 Map.of 在 toolName 为 null 时抛 NPE
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", toolChoice.getToolName() != null ? toolChoice.getToolName() : "");
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("type", "function");
        map.put("function", function);
        return map;
    }

    private Map<String, Object> buildResponseFormat(UnifiedResponseFormat format) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("type", format.getType());
        if (!"json_schema".equals(format.getType())) {
            return map;
        }
        Map<String, Object> jsonSchema = new LinkedHashMap<>();
        jsonSchema.put("name", format.getName());
        if (format.getDescription() != null) {
            jsonSchema.put("description", format.getDescription());
        }
        if (format.getStrict() != null) {
            jsonSchema.put("strict", format.getStrict());
        }
        jsonSchema.put("schema", format.getSchema());
        map.put("json_schema", jsonSchema);
        return map;
    }

    private List<Map<String, Object>> buildToolCalls(List<UnifiedToolCall> toolCalls) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (UnifiedToolCall tc : toolCalls) {
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", tc.getToolName() != null ? tc.getToolName() : "");
            function.put("arguments", tc.getArgumentsJson());

            Map<String, Object> map = new LinkedHashMap<>();
            map.put("id", tc.getId() != null ? tc.getId() : "");
            map.put("type", tc.getType() != null ? tc.getType() : "function");
            map.put("function", function);
            result.add(map);
        }
        return result;
    }

    private String resolveImageUrl(UnifiedPart part) {
        if (part.getUrl() != null && !part.getUrl().isBlank()) {
            return part.getUrl();
        }
        if (part.getBase64Data() != null && !part.getBase64Data().isBlank()) {
            String mimeType = part.getMimeType() == null || part.getMimeType().isBlank()
                    ? "application/octet-stream" : part.getMimeType();
            return "data:" + mimeType + ";base64," + part.getBase64Data();
        }
        throw new GatewayException(ErrorCode.INVALID_REQUEST, "image part is missing url or base64 data");
    }

    // ==================== 响应解析 ====================

    private UnifiedResponse parseChatResponse(JsonNode json) {
        if (json.hasNonNull("error") && isContextLengthError(json.get("error"))) {
            throw upstreamEventError(json.get("error"), "context length exceeded");
        }
        JsonNode choices = json.get("choices");
        if (choices == null || !choices.isArray() || choices.isEmpty()) {
            throw new GatewayException(ErrorCode.PROVIDER_ERROR, "invalid upstream response: choices is empty");
        }

        // Native Chat replay retains additional choices even when the unified response uses the first.
        for (int choiceIndex = 1; choiceIndex < choices.size(); choiceIndex++) {
            JsonNode choice = choices.get(choiceIndex);
            JsonNode calls = choice.path("message").path("tool_calls");
            for (int i = 0; calls.isArray() && i < calls.size(); i++) {
                upstreamArguments(calls.get(i).path("function").get("arguments"), true,
                        !com.code.aigateway.sdk.protocol.GenerationLimits.isIncomplete(choice.path("finish_reason").asText()),
                        "choices[" + choiceIndex + "].message.tool_calls[" + i + "].function.arguments");
            }
        }
        JsonNode firstChoice = choices.get(0);
        JsonNode message = firstChoice.get("message");
        if (message == null || message.isNull() || !message.isObject()) {
            throw new GatewayException(ErrorCode.PROVIDER_ERROR, "invalid upstream response: message is missing");
        }

        // 解析 tool_calls（如果存在）
        List<UnifiedToolCall> toolCalls = null;
        if (message.has("tool_calls") && message.get("tool_calls").isArray()) {
            toolCalls = new ArrayList<>();
            for (JsonNode tc : message.get("tool_calls")) {
                UnifiedToolCall call = new UnifiedToolCall();
                call.setId(textOrNull(tc.get("id")));
                call.setType(textOrNull(tc.get("type")));
                call.setToolName(tc.path("function").path("name").asText());
                call.setArgumentsJson(upstreamArguments(tc.path("function").get("arguments"), true,
                        !com.code.aigateway.sdk.protocol.GenerationLimits.isIncomplete(firstChoice.path("finish_reason").asText()),
                        "choices[0].message.tool_calls[" + toolCalls.size() + "].function.arguments"));
                toolCalls.add(call);
            }
        }

        // 构建 output parts：thinking + text
        List<UnifiedPart> outputParts = new ArrayList<>();

        // reasoning_content（推理模型的思考过程）
        JsonNode reasoningNode = message.get("reasoning_content");
        if (reasoningNode != null && !reasoningNode.isNull() && !reasoningNode.asText().isEmpty()) {
            UnifiedPart thinkingPart = new UnifiedPart();
            thinkingPart.setType("thinking");
            thinkingPart.setText(reasoningNode.asText());
            outputParts.add(thinkingPart);
        }

        // 仅在 content 非空时添加文本 part，与 GeminiProviderClient 行为保持一致
        JsonNode contentNode = message.get("content");
        String contentText = (contentNode == null || contentNode.isNull()) ? null : contentNode.asText();
        if (contentText != null && !contentText.isEmpty()) {
            UnifiedPart part = new UnifiedPart();
            part.setType("text");
            part.setText(contentText);
            outputParts.add(part);
        }

        UnifiedOutput output = new UnifiedOutput();
        output.setRole(message.path("role").asText("assistant"));
        output.setParts(outputParts.isEmpty() && toolCalls != null && !toolCalls.isEmpty() ? List.of() : outputParts);
        output.setToolCalls(toolCalls);

        // 解析 logprobs（当请求 logprobs=true 时，上游在 choices[0].logprobs 返回）
        // 修复：原代码解析了 logprobs 请求但未解析响应，导致数据丢失
        JsonNode logprobsNode = firstChoice.get("logprobs");
        if (logprobsNode != null && !logprobsNode.isNull() && !logprobsNode.isMissingNode()) {
            output.setLogprobs(objectMapper.convertValue(logprobsNode, Object.class));
        }

        UnifiedResponse response = new UnifiedResponse();
        response.setId(textOrNull(json.get("id")));
        response.setModel(textOrNull(json.get("model")));
        response.setProvider("openai");
        response.setCreated(longOrNull(json.get("created")));
        response.setNativePayload(json);
        response.setFinishReason(textOrNull(firstChoice.get("finish_reason")));
        response.setServiceTier(textOrNull(json.get("service_tier")));
        response.setSystemFingerprint(textOrNull(json.get("system_fingerprint")));
        JsonNode usageNode = json.get("usage");
        response.setUsage(parseUsage(usageNode));
        if (usageNode != null && response.getUsage() != null
                && usageNode.has("completion_tokens_details")) {
            JsonNode details = usageNode.get("completion_tokens_details");
            if (details.has("reasoning_tokens") && !details.get("reasoning_tokens").isNull()) {
                if (response.getUsage() != null) {
                    response.getUsage().setReasoningTokens(details.get("reasoning_tokens").asInt());
                }
            }
        }
        response.setOutputs(List.of(output));
        return response;
    }

    /**
     * 解析流式 SSE 事件
     * <p>
     * OpenAI 开启 stream_options.include_usage 后，最终 usage 数据
     * 在一个 choices=[] 的独立 chunk 中返回，需要提取为 "usage_only" 事件
     * 供统计层采集，不会输出给客户端。
     * </p>
     */
    private Flux<UnifiedStreamEvent> parseStreamEvent(ServerSentEvent<String> event, StreamState state) {
        String data = event.data();
        if (data == null || data.isBlank() || "[DONE]".equals(data.trim())) {
            return Flux.empty();
        }

        JsonNode chunk;
        try {
            chunk = objectMapper.readTree(data);
        } catch (JsonProcessingException e) {
            return Flux.error(new GatewayException(ErrorCode.STREAM_PARSE_ERROR, "failed to parse upstream stream chunk"));
        }

        if (chunk.hasNonNull("error")) {
            JsonNode error = chunk.path("error");
            if (isContextLengthError(error)) {
                return Flux.error(upstreamEventError(error, "context length exceeded"));
            }
            String errMsg = error.isTextual() ? error.asText()
                    : error.path("message").asText("provider stream failed");
            return Flux.error(new GatewayException(ErrorCode.PROVIDER_ERROR, errMsg));
        }

        JsonNode usageNode = chunk.get("usage");
        JsonNode choices = chunk.path("choices");

        // OpenAI 启用 stream_options.include_usage 时，最终 chunk 为 choices:[] + usage
        // 需要提取 usage 为 "usage_only" 事件，供统计层采集
        if (!choices.isArray() || choices.isEmpty()) {
            if (usageNode != null && !usageNode.isNull() && !usageNode.isMissingNode()) {
                state.pendingUsage = parseOpenAiUsage(usageNode);
                UnifiedStreamEvent usageEvent = new UnifiedStreamEvent();
                usageEvent.setType("usage_only");
                usageEvent.setUsage(state.pendingUsage);
                return Flux.just(usageEvent);
            }
            return Flux.empty();
        }

        List<UnifiedStreamEvent> events = new ArrayList<>();
        for (JsonNode choice : choices) {
            int index = choice.has("index") ? choice.get("index").asInt() : 0;
            JsonNode delta = choice.path("delta");

            // 解析 reasoning_content delta（推理模型思考过程）
            // 部分上游（DeepSeek 经中转）在思考阶段的每个 chunk 同时携带 content:""，
            // 空串不能作为 delta 发出，否则跨协议编码时会反复关闭/重开内容块
            if (nonEmptyText(delta.get("reasoning_content"))) {
                UnifiedStreamEvent thinkingEvent = new UnifiedStreamEvent();
                thinkingEvent.setType("thinking_delta");
                thinkingEvent.setChoiceIndex(index);
                thinkingEvent.setOutputIndex(index);
                thinkingEvent.setThinkingDelta(delta.get("reasoning_content").asText());
                events.add(thinkingEvent);
            }

            // 解析文本 delta
            if (nonEmptyText(delta.get("content"))) {
                UnifiedStreamEvent textEvent = new UnifiedStreamEvent();
                textEvent.setType("text_delta");
                textEvent.setChoiceIndex(index);
                textEvent.setOutputIndex(index);
                textEvent.setTextDelta(delta.get("content").asText());
                events.add(textEvent);
            }

            // 解析 tool_calls delta
            if (delta.has("tool_calls") && delta.get("tool_calls").isArray()) {
                for (JsonNode tcDelta : delta.get("tool_calls")) {
                    Integer inputIndex = toolSlot(tcDelta.get("index"));
                    String callId = textOrNull(tcDelta.get("id"));
                    JsonNode fn = tcDelta.path("function");

                    // tool_call 开始（含非空 name 和 id）
                    // 注意：DeepSeek 等上游在参数增量 chunk 中可能发送 name:""，
                    // 需检查 name 非空，避免将增量误判为新的 tool_call 开始
                    String toolName = fn.has("name") ? fn.path("name").asText() : "";
                    if (!toolName.isEmpty()) {
                        int toolIndex = state.slots(index).open(null, callId, inputIndex);
                        log.info("[OpenAI-Stream] 检测到 tool_call 开始: toolIndex={}, id={}, name={}",
                                toolIndex, textOrNull(tcDelta.get("id")), toolName);
                        UnifiedStreamEvent tcEvent = new UnifiedStreamEvent();
                        tcEvent.setType("tool_call");
                        tcEvent.setChoiceIndex(index);
                        tcEvent.setOutputIndex(toolIndex);
                        tcEvent.setToolCallId(textOrNull(tcDelta.get("id")));
                        tcEvent.setToolName(toolName);
                        events.add(tcEvent);

                        // 部分上游在首个 chunk 同时携带非空 arguments，需一并输出
                        if (fn.has("arguments") && !fn.path("arguments").asText().isEmpty()) {
                            UnifiedStreamEvent argEvent = new UnifiedStreamEvent();
                            argEvent.setType("tool_call_delta");
                            argEvent.setChoiceIndex(index);
                            argEvent.setOutputIndex(toolIndex);
                            argEvent.setToolCallId(textOrNull(tcDelta.get("id")));
                            argEvent.setArgumentsDelta(fn.path("arguments").asText());
                            events.add(argEvent);
                        }
                    }
                    // tool_call 参数增量（后续 chunk，无 name 或 name 为空）
                    else if (fn.has("arguments")) {
                        UnifiedStreamEvent tcEvent = new UnifiedStreamEvent();
                        tcEvent.setType("tool_call_delta");
                        tcEvent.setChoiceIndex(index);
                        tcEvent.setOutputIndex(state.slots(index).resolve(null, callId, inputIndex));
                        tcEvent.setToolCallId(callId);
                        tcEvent.setArgumentsDelta(fn.path("arguments").asText());
                        events.add(tcEvent);
                    }
                }
            }

            // finish_reason：优先使用当前 chunk 的 usage，回退到 usage-only chunk 捕获的 pendingUsage
            JsonNode finishNode = choice.get("finish_reason");
            if (finishNode != null && !finishNode.isNull()) {
                UnifiedStreamEvent doneEvent = new UnifiedStreamEvent();
                doneEvent.setType("done");
                doneEvent.setChoiceIndex(index);
                doneEvent.setOutputIndex(index);
                doneEvent.setFinishReason(finishNode.asText());
                // 当前 chunk 的 usage 可能为 null（标准 OpenAI 行为），回退到已捕获的 pendingUsage
                UnifiedUsage usage = parseOpenAiUsage(usageNode);
                doneEvent.setUsage(usage != null ? usage : state.pendingUsage);
                // 解析 logprobs（当请求 logprobs=true 时，上游在携带 finish_reason 的 chunk 中返回 choices[0].logprobs）
                JsonNode logprobsNode = choice.get("logprobs");
                if (logprobsNode != null && !logprobsNode.isNull() && !logprobsNode.isMissingNode()) {
                    doneEvent.setLogprobs(objectMapper.convertValue(logprobsNode, Object.class));
                }
                events.add(doneEvent);
            }
        }
        return Flux.fromIterable(events);
    }

    /** 解析 OpenAI usage（含 completion_tokens_details.reasoning_tokens，流式与非流式共用） */
    private UnifiedUsage parseOpenAiUsage(JsonNode usageNode) {
        UnifiedUsage usage = parseUsage(usageNode);
        if (usageNode != null && usage != null && usageNode.has("completion_tokens_details")) {
            JsonNode details = usageNode.get("completion_tokens_details");
            if (details.has("reasoning_tokens") && !details.get("reasoning_tokens").isNull()) {
                usage.setReasoningTokens(details.get("reasoning_tokens").asInt());
            }
        }
        return usage;
    }

    /**
     * 流式解析状态：捕获 usage-only chunk 的 usage 数据供后续使用
     */
    private static class StreamState {
        private final StreamRetentionBudget budget = new StreamRetentionBudget();
        private final Map<Integer, ToolCallSlots> choices = new java.util.HashMap<>();

        /** Chat tool slots are relative to one choice. */
        ToolCallSlots slots(int choice) {
            return choices.computeIfAbsent(choice, ignored -> {
                budget.reserveEntry();
                return new ToolCallSlots(budget);
            });
        }
        /** 从 usage-only chunk（choices:[]）捕获的 usage */
        UnifiedUsage pendingUsage;
    }
}
