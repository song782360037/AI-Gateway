package com.code.aigateway.provider.gemini;

import com.code.aigateway.core.protocol.ToolSchemaSanitizer;
import com.code.aigateway.core.protocol.NativeHistoryRepair;
import com.code.aigateway.infra.http.RemoteImageInliner;
import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.core.capability.ReasoningSemanticMapper;
import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.core.resilience.CircuitBreakerManager;
import com.code.aigateway.sdk.model.UnifiedMessage;
import com.code.aigateway.sdk.model.UnifiedOutput;
import com.code.aigateway.sdk.model.UnifiedPart;
import com.code.aigateway.sdk.model.UnifiedReasoningConfig;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedResponse;
import com.code.aigateway.sdk.model.UnifiedResponseFormat;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.code.aigateway.sdk.model.UnifiedTool;
import com.code.aigateway.sdk.model.UnifiedToolCall;
import com.code.aigateway.sdk.model.UnifiedToolChoice;
import com.code.aigateway.sdk.model.UnifiedUsage;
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
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Google Gemini 提供商客户端
 * <p>
 * 适配 Gemini generateContent / streamGenerateContent API，
 * 支持流式/非流式、工具调用（含多轮）、错误处理与重试。
 * </p>
 * <p>
 * 关键差异：
 * <ul>
 *   <li>流式响应是 JSON 流而非 SSE</li>
 *   <li>API key 通过 x-goog-api-key 请求头传递</li>
 *   <li>assistant 角色在 Gemini 中叫 "model"</li>
 *   <li>functionCall.args 是 Object 而非 JSON string</li>
 *   <li>端点含模型名 /models/{model}:generateContent</li>
 * </ul>
 * </p>
 *
 * @author sst
 */
@Component
@Slf4j
public class GeminiProviderClient extends AbstractProviderClient {

    private final ReasoningSemanticMapper reasoningSemanticMapper;
    /** 跨协议 http 图片内联器；为 null 时退化为 fileData 引用 */
    private final RemoteImageInliner remoteImageInliner;

    public GeminiProviderClient(ReactorClientHttpConnector httpConnector,
                                ObjectMapper objectMapper,
                                GatewayProperties gatewayProperties,
                                CircuitBreakerManager circuitBreakerManager,
                                ReasoningSemanticMapper reasoningSemanticMapper) {
        this(httpConnector, objectMapper, gatewayProperties, circuitBreakerManager, reasoningSemanticMapper, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GeminiProviderClient(ReactorClientHttpConnector httpConnector,
                                ObjectMapper objectMapper,
                                GatewayProperties gatewayProperties,
                                CircuitBreakerManager circuitBreakerManager,
                                ReasoningSemanticMapper reasoningSemanticMapper,
                                RemoteImageInliner remoteImageInliner) {
        super(httpConnector, objectMapper, gatewayProperties, circuitBreakerManager);
        this.reasoningSemanticMapper = reasoningSemanticMapper;
        this.remoteImageInliner = remoteImageInliner;
    }

    @Override
    public ProviderType getProviderType() {
        return ProviderType.GEMINI;
    }

    /**
     * Gemini 使用 x-goog-api-key 请求头认证，不使用 Bearer Token。
     */
    @Override
    protected WebClient buildWebClient(ProviderRuntimeConfig config, String correlationId) {
        WebClient.Builder builder = providerWebClientBuilder(config);
        // 先设置自定义请求头（优先级最低）
        com.code.aigateway.common.util.CustomHeaderUtils.applyCustomHeaders(builder, config.customHeaders(), "Provider客户端");
        // 再设置认证头（优先级最高，不可被自定义头覆盖）；无需 Key 的 Provider 不发送认证头
        applyAuthHeader(builder, config.apiKey());
        if (correlationId != null && !correlationId.isBlank()) {
            builder.defaultHeader("X-Correlation-Id", correlationId);
        }
        return builder.build();
    }

    /** Gemini 使用 x-goog-api-key 请求头认证 */
    @Override
    protected void applyAuthHeader(WebClient.Builder builder, String apiKey) {
        if (apiKey != null && !apiKey.isBlank()) {
            builder.defaultHeader("x-goog-api-key", apiKey);
        }
    }

    @Override
    public Mono<UnifiedResponse> chat(UnifiedRequest request) {
        String uri = buildUri(request.getModel(), false);
        String providerCode = resolveRuntimeConfig(request).providerName();
        Mono<UnifiedResponse> call = inlineRemoteImages(request).flatMap(inlineImages -> {
            Map<String, Object> requestBody = buildRequestBody(request, inlineImages);
            return withKeyDegradedRetry(request, config -> {
                Mono<JsonNode> responseMono = buildWebClient(config, extractCorrelationId(request))
                        .post()
                        .uri(uri)
                        .contentType(MediaType.APPLICATION_JSON)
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
                        .map(json -> parseResponse(json, request.getModel()));
            });
        });
        return withCircuitBreaker(providerCode, request.getModel(), call)
                .onErrorMap(this::mapTransportError);
    }

    @Override
    public Flux<UnifiedStreamEvent> streamChat(UnifiedRequest request) {
        String uri = buildUri(request.getModel(), true);
        String providerCode = resolveRuntimeConfig(request).providerName();
        AtomicBoolean firstTokenReceived = new AtomicBoolean(false);

        Flux<UnifiedStreamEvent> call = inlineRemoteImages(request).flatMapMany(inlineImages -> {
            Map<String, Object> requestBody = buildRequestBody(request, inlineImages);
            return withStreamKeyDegradedRetry(request, config -> {
                AtomicInteger nextToolIndex = new AtomicInteger();
                // Gemini 流式通过 ?alt=sse 返回 SSE 格式数据
                Flux<ServerSentEvent<String>> sseFlux = applyStreamTimeouts(
                        buildWebClient(config, extractCorrelationId(request))
                                .post()
                                .uri(uri)
                                .contentType(MediaType.APPLICATION_JSON)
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
                        .filter(event -> event.data() != null && !event.data().isBlank())
                        .concatMap(event -> parseStreamChunks(event.data(), nextToolIndex));
            }, firstTokenReceived);
        });
        return withCircuitBreakerFlux(providerCode, request.getModel(), call)
                .onErrorMap(this::mapTransportError);
    }

    /**
     * 跨协议请求（OpenAI/Anthropic 客户端）中的 http(s) 图片 URL：Gemini 的 fileUri 只接受 Gemini Files API
     * 或公开可访问的文件，这里预先拉取并内联为 base64。Gemini 原生请求保持 fileUri 不变。
     */
    private Mono<Map<String, RemoteImageInliner.InlinedImage>> inlineRemoteImages(UnifiedRequest request) {
        if (remoteImageInliner == null || "gemini".equals(request.getRequestProtocol()) || request.getMessages() == null) {
            return Mono.just(Map.of());
        }
        List<String> urls = request.getMessages().stream()
                .filter(msg -> msg.getParts() != null)
                .flatMap(msg -> msg.getParts().stream())
                .filter(part -> "image".equals(part.getType()) && part.getUrl() != null && part.getBase64Data() == null)
                .map(UnifiedPart::getUrl)
                .filter(url -> url.startsWith("http://") || url.startsWith("https://"))
                .distinct()
                .toList();
        Mono<Map<String, RemoteImageInliner.InlinedImage>> mono = remoteImageInliner.inlineWithMime(urls);
        if (mono != null) {
            return mono;
        }
        // 兼容仅 stub 了 inline(Collection) 的测试替身
        Mono<Map<String, String>> legacy = remoteImageInliner.inline(urls);
        if (legacy == null) {
            return Mono.just(Map.of());
        }
        return legacy.map(map -> {
            Map<String, RemoteImageInliner.InlinedImage> converted = new LinkedHashMap<>();
            map.forEach((k, v) -> converted.put(k, new RemoteImageInliner.InlinedImage(v, null)));
            return converted;
        });
    }

    // ==================== 请求构建 ====================

    /**
     * 构建 Gemini API URI（仅含 model 和 action，API key 通过请求头传递）
     */
    private String buildUri(String model, boolean stream) {
        String action = stream ? ":streamGenerateContent?alt=sse" : ":generateContent";
        return "/v1beta/models/" + model + action;
    }

    private Map<String, Object> buildRequestBody(UnifiedRequest request,
                                                 Map<String, RemoteImageInliner.InlinedImage> inlineImages) {
        Map<String, Object> body = new LinkedHashMap<>();

        // system instruction（合并前导 developer/system 文本消息，兼容现代 OpenAI SDK）
        StringBuilder sysBuilder = new StringBuilder();
        if (request.getSystemPrompt() != null && !request.getSystemPrompt().isBlank()) {
            sysBuilder.append(request.getSystemPrompt());
        }
        if (request.getMessages() != null) {
            for (UnifiedMessage msg : request.getMessages()) {
                if (!"developer".equals(msg.getRole()) && !"system".equals(msg.getRole())) {
                    break;
                }
                String text = extractTextContent(msg);
                if (text != null && !text.isBlank()) {
                    if (!sysBuilder.isEmpty()) sysBuilder.append("\n\n");
                    sysBuilder.append(text);
                }
            }
        }
        if (!sysBuilder.isEmpty()) {
            body.put("systemInstruction", Map.of(
                    "parts", List.of(Map.of("text", sysBuilder.toString()))
            ));
        }

        // 转换消息列表（同协议时回放客户端原始 contents，回放前做工具配对修复与签名占位补齐）
        Object nativeContents = nativeHistoryField(request, "gemini", "contents");
        body.put("contents", nativeContents != null
                ? NativeHistoryRepair.repairGeminiContents(nativeContents,
                        requiresThoughtSignature(request.getModel()), SKIP_THOUGHT_SIGNATURE)
                : buildContents(request, inlineImages));

        // 生成配置
        Map<String, Object> genConfig = buildGenerationConfig(request);
        if (!genConfig.isEmpty()) {
            body.put("generationConfig", genConfig);
        }

        // 工具定义
        if (request.getTools() != null && !request.getTools().isEmpty()) {
            Map<String, Object> toolsMap = buildTools(request.getTools());
            if (!toolsMap.isEmpty()) {
                body.put("tools", toolsMap.entrySet().stream()
                        .map(entry -> Map.of(entry.getKey(), entry.getValue())).toList());
            }
        }
        if (request.getToolChoice() != null) {
            Map<String, Object> toolConfig = buildToolConfig(request.getToolChoice());
            if (toolConfig != null) {
                body.put("toolConfig", toolConfig);
            }
        }
        if (request.getMetadata() != null) {
            if (request.getMetadata().get("safetySettings") instanceof List<?> safetyList && !safetyList.isEmpty()) {
                body.put("safetySettings", safetyList);
            }
        }
        // 同协议：tools / toolConfig / generationConfig 含大量网关未建模的原生选项（urlContext、speechConfig、
        // responseModalities 等），直接回放客户端原始值，避免重建丢失
        //（contents 已在上方按协议回放或重建，不再重复回放）
        preserveNativeHistory(request, body, "gemini", "systemInstruction",
                "tools", "toolConfig", "generationConfig", "labels");
        return body;
    }

    /** 被中断、没有结果回传的工具调用所使用的占位错误文本。 */
    private static final String INTERRUPTED_TOOL_RESULT =
            "Tool execution was interrupted before a result was produced.";

    /** Gemini 对无法提供真实签名的历史 functionCall 接受的占位 thoughtSignature。 */
    static final String SKIP_THOUGHT_SIGNATURE = "skip_thought_signature_validator";

    /** Gemini 3 起要求 functionCall part 携带 thoughtSignature，否则返回 MISSING_THOUGHT_SIGNATURE。 */
    static boolean requiresThoughtSignature(String model) {
        return modelVersionAtLeast(model, 3, 0);
    }

    /** 解析模型名中的 Gemini 主次版本号（如 gemini-2.5-flash → 2.5），无法识别时视为旧版本。 */
    static boolean modelVersionAtLeast(String model, int major, int minor) {
        if (model == null) {
            return false;
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("(?i)gemini-+(\\d+)(?:\\.(\\d+))?").matcher(model);
        if (!matcher.find()) {
            return false;
        }
        int actualMajor = Integer.parseInt(matcher.group(1));
        int actualMinor = matcher.group(2) == null ? 0 : Integer.parseInt(matcher.group(2));
        return actualMajor > major || actualMajor == major && actualMinor >= minor;
    }

    /**
     * 构建消息内容列表。
     * Gemini 用 "model" 而非 "assistant"，"function" 而非 "tool"。
     * <p>
     * 同时修复工具配对：孤儿 functionResponse（没有对应 functionCall）直接丢弃，
     * 未收到结果的 functionCall 补一条 error 占位 functionResponse，避免上游 400。
     * </p>
     */
    private List<Map<String, Object>> buildContents(UnifiedRequest request,
                                                    Map<String, RemoteImageInliner.InlinedImage> inlineImages) {
        if (request.getMessages() == null) {
            return List.of();
        }
        boolean nativeInput = "gemini".equals(request.getRequestProtocol());
        boolean signatureRequired = requiresThoughtSignature(request.getModel());

        List<Map<String, Object>> contents = new ArrayList<>();
        // 当前 assistant 轮次中尚未收到结果的调用：id -> name
        Map<String, String> unansweredCalls = new LinkedHashMap<>();
        List<Map<String, Object>> results = null;
        boolean seenConversation = false;
        for (UnifiedMessage msg : request.getMessages()) {
            if (!seenConversation && ("developer".equals(msg.getRole()) || "system".equals(msg.getRole()))) {
                continue;
            }
            seenConversation = true;
            if (!"tool".equals(msg.getRole())) {
                results = null;
                flushUnansweredToolCalls(contents, unansweredCalls);
            }
            switch (msg.getRole()) {
                case "user" -> appendContentTurn(contents, buildContentBlock("user", msg, signatureRequired, inlineImages));
                // 中段 system / developer 转为行内 user 文本块，避免污染顶层 systemInstruction 破坏 Prefix Cache
                case "system", "developer" -> appendContentTurn(contents, buildContentBlock("user", msg, signatureRequired, inlineImages));
                case "assistant" -> {
                    appendContentTurn(contents, buildContentBlock("model", msg, signatureRequired, inlineImages));
                    if (msg.getToolCalls() != null) {
                        for (UnifiedToolCall call : msg.getToolCalls()) {
                            if (call.getId() != null) unansweredCalls.put(call.getId(), call.getToolName());
                        }
                    }
                }
                case "tool" -> {
                    boolean knownCall = msg.getToolCallId() != null && unansweredCalls.containsKey(msg.getToolCallId());
                    String name = knownCall
                            ? (msg.getToolName() != null ? msg.getToolName() : unansweredCalls.get(msg.getToolCallId()))
                            : null;
                    if (name == null || name.isBlank()) {
                        log.warn("[Gemini] 丢弃没有对应 functionCall 的工具结果: toolCallId={}", msg.getToolCallId());
                        continue;
                    }
                    unansweredCalls.remove(msg.getToolCallId());
                    if (results == null) {
                        results = new ArrayList<>();
                        appendContentTurn(contents, new LinkedHashMap<>(Map.of("role", "user", "parts", results)));
                    }
                    results.add(buildFunctionResponse(msg, name, nativeInput, inlineImages));
                }
                default -> log.warn("[Gemini] 忽略不支持的角色: {}", msg.getRole());
            }
        }
        flushUnansweredToolCalls(contents, unansweredCalls);
        return contents;
    }

    /** 合并连续同角色的 turn，满足 Gemini 对 user/model 严格交替的约束 */
    @SuppressWarnings("unchecked")
    private void appendContentTurn(List<Map<String, Object>> contents, Map<String, Object> next) {
        if (!contents.isEmpty() && Objects.equals(contents.getLast().get("role"), next.get("role"))) {
            Object existingParts = contents.getLast().get("parts");
            Object nextParts = next.get("parts");
            if (existingParts instanceof List<?> existingList && nextParts instanceof List<?> nextList) {
                List<Object> merged = new ArrayList<>(existingList);
                merged.addAll(nextList);
                Map<String, Object> updated = new LinkedHashMap<>(contents.getLast());
                updated.put("parts", merged);
                contents.set(contents.size() - 1, updated);
                return;
            }
        }
        contents.add(next);
    }

    /** 为仍未收到结果的 functionCall 补占位 functionResponse。 */
    private void flushUnansweredToolCalls(List<Map<String, Object>> contents, Map<String, String> unansweredCalls) {
        if (unansweredCalls.isEmpty()) {
            return;
        }
        List<Map<String, Object>> parts = new ArrayList<>();
        for (Map.Entry<String, String> call : unansweredCalls.entrySet()) {
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", call.getValue());
            function.put("id", call.getKey());
            function.put("response", Map.of("error", INTERRUPTED_TOOL_RESULT));
            parts.add(Map.of("functionResponse", function));
        }
        unansweredCalls.clear();
        appendContentTurn(contents, new LinkedHashMap<>(Map.of("role", "user", "parts", parts)));
    }

    /**
     * 构建普通内容块（user/model 角色）
     */
    private Map<String, Object> buildContentBlock(String role, UnifiedMessage msg, boolean signatureRequired,
                                                 Map<String, RemoteImageInliner.InlinedImage> inlineImages) {
        List<Map<String, Object>> parts = new ArrayList<>();

        // 文本内容
        if (msg.getParts() != null) {
            for (UnifiedPart part : msg.getParts()) {
                if ("text".equals(part.getType()) && part.getText() != null && !part.getText().isEmpty()) {
                    parts.add(Map.of("text", part.getText()));
                }
                if ("thinking".equals(part.getType())) {
                    // 只回放带签名的 thought part：跨协议的思考文本没有 thoughtSignature，
                    // Gemini 3 会拒绝无签名的 thought part，且它对模型也没有价值
                    String signature = part.getAttributes() == null ? null
                            : (String) part.getAttributes().getOrDefault("thoughtSignature", part.getAttributes().get("thought_signature"));
                    if (signature == null) {
                        continue;
                    }
                    Map<String, Object> thought = new LinkedHashMap<>();
                    thought.put("thought", true);
                    thought.put("text", part.getText() == null ? "" : part.getText());
                    thought.put("thoughtSignature", signature);
                    parts.add(thought);
                }
                if ("image".equals(part.getType())) {
                    parts.add(buildImagePart(part, inlineImages));
                }
                if (UnifiedPart.TYPE_FILE.equals(part.getType())) {
                    Map<String, Object> filePart = buildFilePart(part);
                    if (filePart != null) {
                        parts.add(filePart);
                    }
                }
            }
        }

        // assistant 的 tool_calls → functionCall parts
        if (msg.getToolCalls() != null) {
            for (UnifiedToolCall tc : msg.getToolCalls()) {
                Map<String, Object> functionCall = new LinkedHashMap<>();
                functionCall.put("name", tc.getToolName());
                functionCall.put("args", parseJsonArgs(tc.getArgumentsJson()));
                if (tc.getId() != null) functionCall.put("id", tc.getId());
                Map<String, Object> part = new LinkedHashMap<>();
                part.put("functionCall", functionCall);
                if (tc.getThoughtSignature() != null) {
                    part.put("thoughtSignature", tc.getThoughtSignature());
                } else if (signatureRequired) {
                    // OpenAI/Anthropic 客户端的历史没有 Gemini 签名，使用官方接受的占位值跳过校验
                    part.put("thoughtSignature", SKIP_THOUGHT_SIGNATURE);
                }
                parts.add(part);
            }
        }

        if (parts.isEmpty()) {
            // Gemini 要求 parts 非空
            parts.add(Map.of("text", ""));
        }
        return Map.of("role", role, "parts", parts);
    }

    /**
     * 构建 functionResponse 块（tool 角色映射）
     */
    private Map<String, Object> buildFunctionResponse(UnifiedMessage msg, String name, boolean nativeInput,
                                                    Map<String, RemoteImageInliner.InlinedImage> inlineImages) {
        String text = extractTextContent(msg);
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", name);
        if (msg.getToolCallId() != null) function.put("id", msg.getToolCallId());
        String resultKey = Boolean.TRUE.equals(msg.getToolResultError()) ? "error" : "result";
        function.put("response", nativeInput ? parseJsonArgs(text) : Map.of(resultKey, text == null ? "" : text));
        if (msg.getParts() != null) {
            List<Map<String, Object>> media = msg.getParts().stream().filter(part -> "image".equals(part.getType()))
                    .map(part -> buildImagePart(part, inlineImages)).toList();
            if (!media.isEmpty()) function.put("parts", media);
        }
        return Map.of("functionResponse", function);
    }

    private Map<String, Object> buildImagePart(UnifiedPart part,
                                               Map<String, RemoteImageInliner.InlinedImage> inlineImages) {
        if (part.getBase64Data() == null || part.getBase64Data().isBlank()) {
            // 远程图片已预拉取成功时按内联数据发送，优先使用拉取响应的真实 Content-Type
            RemoteImageInliner.InlinedImage inlined = part.getUrl() == null ? null : inlineImages.get(part.getUrl());
            if (inlined != null) {
                String mime = inlined.mimeType() != null && !inlined.mimeType().isBlank()
                        ? inlined.mimeType()
                        : (part.getMimeType() == null ? "image/png" : part.getMimeType());
                return Map.of(
                        "inlineData", Map.of(
                                "mimeType", mime,
                                "data", inlined.base64()
                        )
                );
            }
        }
        if (part.getBase64Data() != null && !part.getBase64Data().isBlank()) {
            // base64 内联图片 → inlineData
            String mimeType = part.getMimeType() == null ? "image/png" : part.getMimeType();
            return Map.of(
                    "inlineData", Map.of(
                            "mimeType", mimeType,
                            "data", part.getBase64Data()
                    )
            );
        }
        // URL 图片 → fileData（Gemini 使用 fileUri 引用外部文件）
        if (part.getUrl() != null && !part.getUrl().isBlank()) {
            String mimeType = part.getMimeType() == null ? "image/png" : part.getMimeType();
            return Map.of(
                    "fileData", Map.of(
                            "mimeType", mimeType,
                            "fileUri", part.getUrl()
                    )
            );
        }
        return Map.of("text", "");
    }

    /** 构建 Gemini 多模态文件 part（PDF/音频/视频等） */
    private Map<String, Object> buildFilePart(UnifiedPart part) {
        String mime = part.getFileMimeType() != null ? part.getFileMimeType()
                : (part.getMimeType() != null ? part.getMimeType() : "application/pdf");
        if (part.getBase64Data() != null && !part.getBase64Data().isBlank()) {
            return Map.of("inlineData", Map.of("mimeType", mime, "data", part.getBase64Data()));
        }
        String uri = part.getFileUri() != null ? part.getFileUri() : part.getUrl();
        if (uri != null && !uri.isBlank()) {
            return Map.of("fileData", Map.of("mimeType", mime, "fileUri", uri));
        }
        return null;
    }

    private Map<String, Object> buildGenerationConfig(UnifiedRequest request) {
        Map<String, Object> config = new LinkedHashMap<>();
        if (request.getGenerationConfig() != null) {
            if (request.getGenerationConfig().getTemperature() != null) {
                config.put("temperature", request.getGenerationConfig().getTemperature());
            }
            if (request.getGenerationConfig().getTopP() != null) {
                config.put("topP", request.getGenerationConfig().getTopP());
            }
            if (request.getGenerationConfig().getTopK() != null) {
                config.put("topK", request.getGenerationConfig().getTopK());
            }
            if (request.getGenerationConfig().getMaxOutputTokens() != null) {
                config.put("maxOutputTokens", request.getGenerationConfig().getMaxOutputTokens());
            }
            if (request.getGenerationConfig().getStopSequences() != null && !request.getGenerationConfig().getStopSequences().isEmpty()) {
                config.put("stopSequences", request.getGenerationConfig().getStopSequences());
            }
            // thinking 参数映射到 Gemini thinking_config
            UnifiedReasoningConfig reasoning = request.getGenerationConfig().getReasoning();
            if (reasoning != null) {
                Map<String, Object> geminiThinkingConfig = reasoningSemanticMapper.toGeminiThinkingConfig(reasoning);
                if (geminiThinkingConfig != null && !geminiThinkingConfig.isEmpty()) {
                    config.put("thinkingConfig", geminiThinkingConfig);
                }
            }
            // 结构化输出：Gemini 入站放在 generationConfig.responseFormat，其他协议放在 request.responseFormat
            UnifiedResponseFormat responseFormat = request.getGenerationConfig().getResponseFormat() != null
                    ? request.getGenerationConfig().getResponseFormat() : request.getResponseFormat();
            if (responseFormat != null) {
                String responseType = responseFormat.getType();
                if ("json_object".equals(responseType)) {
                    config.put("responseMimeType", "application/json");
                } else if ("json_schema".equals(responseType)) {
                    config.put("responseMimeType", "application/json");
                    if (responseFormat.getSchema() != null) {
                        // Gemini 2.5+ 的 responseJsonSchema 接受标准 JSON Schema；更早的模型只认识
                        // OpenAPI 子集的 responseSchema，且会拒绝未知字段
                        boolean supportsJsonSchema = modelVersionAtLeast(request.getModel(), 2, 5);
                        Map<String, Object> schema = supportsJsonSchema
                                ? responseFormat.getSchema()
                                : ToolSchemaSanitizer.sanitize(responseFormat.getSchema(), ToolSchemaSanitizer.Target.GEMINI);
                        config.put(supportsJsonSchema ? "responseJsonSchema" : "responseSchema", schema);
                    }
                }
            }
            if (request.getGenerationConfig().getSeed() != null) {
                config.put("seed", request.getGenerationConfig().getSeed());
            }
            if (request.getGenerationConfig().getFrequencyPenalty() != null) {
                config.put("frequencyPenalty", request.getGenerationConfig().getFrequencyPenalty());
            }
            if (request.getGenerationConfig().getPresencePenalty() != null) {
                config.put("presencePenalty", request.getGenerationConfig().getPresencePenalty());
            }
            if (request.getGenerationConfig().getN() != null) {
                config.put("candidateCount", request.getGenerationConfig().getN());
            }
        }
        return config;
    }

    /**
     * 构建工具定义（Gemini 用 functionDeclarations 而非 tools，支持内置工具）
     */
    private Map<String, Object> buildTools(List<UnifiedTool> tools) {
        Map<String, Object> toolsMap = new LinkedHashMap<>();
        List<UnifiedTool> customTools = new ArrayList<>();
        boolean hasGoogleSearch = false;
        boolean hasCodeExecution = false;
        boolean hasRetrieval = false;
        for (UnifiedTool tool : tools) {
            if ("server_web_search".equals(tool.getToolCategory()) || "google_search".equals(tool.getType())) {
                hasGoogleSearch = true;
            } else if ("server_code_execution".equals(tool.getToolCategory()) || "code_execution".equals(tool.getType())) {
                hasCodeExecution = true;
            } else if ("retrieval".equals(tool.getType())) {
                hasRetrieval = true;
            } else if (tool.getName() != null && !tool.getName().isBlank()
                    && (tool.getToolCategory() == null || "custom".equals(tool.getToolCategory()))) {
                customTools.add(tool);
            } else {
                // 未知内置工具或无名声明：跳过而不下发给 Gemini，避免触发 400
                log.warn("[Gemini] 跳过未知工具类别: name={}, category={}, type={}",
                        tool.getName(), tool.getToolCategory(), tool.getType());
            }
        }
        if (!customTools.isEmpty()) {
            List<Map<String, Object>> declarations = new ArrayList<>();
            for (UnifiedTool tool : customTools) {
                Map<String, Object> func = new LinkedHashMap<>();
                func.put("name", tool.getName());
                if (tool.getDescription() != null) {
                    func.put("description", tool.getDescription());
                }
                if (tool.getInputSchema() != null) {
                    func.put("parameters", ToolSchemaSanitizer.sanitize(tool.getInputSchema(), ToolSchemaSanitizer.Target.GEMINI));
                }
                declarations.add(func);
            }
            toolsMap.put("functionDeclarations", declarations);
        }
        if (hasGoogleSearch) {
            toolsMap.put("googleSearch", Map.of());
        }
        if (hasCodeExecution) {
            toolsMap.put("codeExecution", Map.of());
        }
        if (hasRetrieval) {
            toolsMap.put("retrieval", Map.of());
        }
        return toolsMap;
    }

    /**
     * 构建 toolConfig（Gemini 的工具选择配置）
     */
    private Map<String, Object> buildToolConfig(UnifiedToolChoice choice) {
        if (choice.getType() == null) {
            return null;
        }
        String mode = switch (choice.getType()) {
            case "auto" -> "AUTO";
            case "none" -> "NONE";
            case "required" -> "ANY";
            case "specific" -> "ANY";
            default -> null;
        };
        if (mode == null) {
            return null;
        }

        Map<String, Object> config = new LinkedHashMap<>();
        config.put("mode", mode);
        if ("specific".equals(choice.getType()) && choice.getToolName() != null) {
            config.put("allowedFunctionNames", List.of(choice.getToolName()));
        }
        return Map.of("functionCallingConfig", config);
    }

    // ==================== 响应解析 ====================

    /**
     * 解析非流式响应
     */
    private UnifiedResponse parseResponse(JsonNode json, String requestModel) {
        JsonNode error = json.get("error");
        if (error != null && !error.isNull()) {
            if (isContextLengthError(error)) throw upstreamEventError(error, "context length exceeded");
            throw new GatewayException(ErrorCode.PROVIDER_ERROR,
                    "Gemini error: " + error.path("message").asText("unknown"));
        }

        JsonNode candidates = json.path("candidates");
        if (!candidates.isArray() || candidates.isEmpty()) {
            // 可能被安全过滤
            JsonNode promptFeedback = json.get("promptFeedback");
            if (promptFeedback != null) {
                throw new GatewayException(ErrorCode.PROVIDER_ERROR,
                        "Gemini prompt blocked: " + promptFeedback.path("blockReason").asText("unknown"));
            }
            throw new GatewayException(ErrorCode.PROVIDER_ERROR, "Gemini response: no candidates");
        }

        // Validate further candidates as well because native replay retains their tool calls.
        for (int candidateIndex = 1; candidateIndex < candidates.size(); candidateIndex++) {
            JsonNode candidate = candidates.get(candidateIndex);
            JsonNode parts = candidate.path("content").path("parts");
            for (int i = 0; parts.isArray() && i < parts.size(); i++) {
                JsonNode fc = parts.get(i).get("functionCall");
                if (fc != null) functionArguments(fc, candidate,
                        "candidates[" + candidateIndex + "].content.parts[" + i + "].functionCall.args");
            }
        }
        UnifiedResponse result = parseCandidate(candidates.get(0), json, requestModel);
        result.setNativePayload(json);
        return result;
    }

    /**
     * 解析单个 candidate
     */
    private UnifiedResponse parseCandidate(JsonNode candidate, JsonNode fullJson, String requestModel) {
        List<UnifiedToolCall> toolCalls = new ArrayList<>();
        List<UnifiedPart> thinkingParts = new ArrayList<>();
        StringBuilder textBuilder = new StringBuilder();

        JsonNode parts = candidate.path("content").path("parts");
        if (parts.isArray()) {
            for (int i = 0; i < parts.size(); i++) {
                JsonNode part = parts.get(i);
                // 跳过 thought 标记的思考内容（单独处理）
                boolean isThought = part.path("thought").asBoolean(false);
                if (isThought) {
                    UnifiedPart thinkingPart = new UnifiedPart();
                    thinkingPart.setType("thinking");
                    thinkingPart.setText(part.has("text") ? part.get("text").asText() : "");
                    JsonNode signature = part.has("thoughtSignature") ? part.get("thoughtSignature") : part.get("thought_signature");
                    if (signature != null && signature.isTextual()) {
                        thinkingPart.setAttributes(Map.of("thoughtSignature", signature.asText()));
                    }
                    thinkingParts.add(thinkingPart);
                    continue;
                }
                if (part.has("text") && !isThought) {
                    textBuilder.append(part.get("text").asText());
                }
                if (part.has("functionCall")) {
                    JsonNode fc = part.get("functionCall");
                    UnifiedToolCall call = new UnifiedToolCall();
                    call.setId(fc.path("id").asText("call_" + UUID.randomUUID()));
                    call.setThoughtSignature(textOrNull(part.get("thoughtSignature")));
                    call.setType("function");
                    call.setToolName(fc.path("name").asText());
                    call.setArgumentsJson(functionArguments(fc, candidate,
                            "candidates[0].content.parts[" + i + "].functionCall.args"));
                    toolCalls.add(call);
                }
            }
        }

        // 构建 output parts：thinking + text
        List<UnifiedPart> outputParts = new ArrayList<>();
        outputParts.addAll(thinkingParts);
        if (!textBuilder.isEmpty()) {
            UnifiedPart textPart = new UnifiedPart();
            textPart.setType("text");
            textPart.setText(textBuilder.toString());
            outputParts.add(textPart);
        }

        UnifiedOutput output = new UnifiedOutput();
        output.setRole("assistant");
        output.setParts(outputParts.isEmpty() && !toolCalls.isEmpty() ? List.of() : outputParts);
        output.setToolCalls(toolCalls.isEmpty() ? null : toolCalls);

        // 解析 candidate 级别的扩展元数据（safetyRatings/citationMetadata/groundingMetadata 等）
        // 这些字段在跨协议转换时不应丢失，存入 metadata 供 Adapter 层输出
        Map<String, Object> candidateMeta = parseCandidateMetadata(candidate);
        if (!candidateMeta.isEmpty()) {
            output.setMetadata(candidateMeta);
        }

        String finishReason = mapFinishReason(textOrNull(candidate.get("finishReason")));

        UnifiedResponse response = new UnifiedResponse();
        response.setId("gemini-" + UUID.randomUUID().toString().substring(0, 8));
        response.setModel(textOrNull(fullJson.get("modelVersion")) != null
                ? fullJson.get("modelVersion").asText() : requestModel);
        response.setProvider("gemini");
        response.setCreated(null);
        response.setFinishReason("stop".equals(finishReason) && !toolCalls.isEmpty() ? "tool_calls" : finishReason);
        response.setUsage(parseGeminiUsage(fullJson.get("usageMetadata")));
        response.setOutputs(List.of(output));

        // 解析响应级别的扩展元数据（responseId/promptFeedback）
        Map<String, Object> responseMeta = parseResponseMetadata(fullJson);
        if (!responseMeta.isEmpty()) {
            response.setMetadata(responseMeta);
        }

        return response;
    }

    /** Gemini permits an omitted Struct for a zero-argument function. */
    private String functionArguments(JsonNode call, JsonNode candidate, String path) {
        JsonNode args = call.isObject() && !call.has("args") ? objectMapper.createObjectNode() : call.get("args");
        return upstreamArguments(args, false,
                !com.code.aigateway.sdk.protocol.GenerationLimits.isIncomplete(candidate.path("finishReason").asText()), path);
    }

    /**
     * 解析流式 JSON chunk。
     * Gemini 流式可能返回多个 JSON 对象拼接，或 JSON 数组。
     */
    private Flux<UnifiedStreamEvent> parseStreamChunks(String chunk, AtomicInteger nextToolIndex) {
        if (chunk == null || chunk.isBlank()) {
            return Flux.empty();
        }

        // 处理可能的 JSON 数组（Gemini 有时把多个 chunk 放在数组里）
        String trimmed = chunk.trim();
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            // 去掉数组外层括号，拆分内部对象
            return parseJsonArray(trimmed, nextToolIndex);
        }

        // 单个 JSON 对象
        return parseSingleChunk(trimmed, nextToolIndex);
    }

    private Flux<UnifiedStreamEvent> parseJsonArray(String jsonArray, AtomicInteger nextToolIndex) {
        try {
            JsonNode array = objectMapper.readTree(jsonArray);
            List<UnifiedStreamEvent> events = new ArrayList<>();
            if (array.isArray()) {
                for (JsonNode item : array) {
                    events.addAll(extractStreamEvents(item, nextToolIndex));
                }
            }
            return Flux.fromIterable(events);
        } catch (JsonProcessingException e) {
            return Flux.error(new GatewayException(ErrorCode.STREAM_PARSE_ERROR, "invalid Gemini stream array"));
        }
    }

    private Flux<UnifiedStreamEvent> parseSingleChunk(String json, AtomicInteger nextToolIndex) {
        try {
            JsonNode node = objectMapper.readTree(json);
            return Flux.fromIterable(extractStreamEvents(node, nextToolIndex));
        } catch (JsonProcessingException e) {
            return Flux.error(new GatewayException(ErrorCode.STREAM_PARSE_ERROR,
                    "failed to parse Gemini stream chunk"));
        }
    }

    /**
     * 从单个 Gemini 流式 chunk 中提取事件
     */
    private List<UnifiedStreamEvent> extractStreamEvents(JsonNode chunk, AtomicInteger nextToolIndex) {
        if (chunk.hasNonNull("error")) throw upstreamEventError(chunk.path("error"), "Gemini stream error");
        List<UnifiedStreamEvent> events = new ArrayList<>();

        JsonNode candidates = chunk.path("candidates");
        if (!candidates.isArray() || candidates.isEmpty()) {
            // 仅含 promptFeedback.blockReason（提示词被安全策略拦截）或延迟到达的 usageMetadata
            JsonNode promptFeedback = chunk.get("promptFeedback");
            if (promptFeedback != null && promptFeedback.hasNonNull("blockReason")) {
                UnifiedStreamEvent blocked = new UnifiedStreamEvent();
                blocked.setType("done");
                blocked.setFinishReason("content_filter");
                blocked.setUsage(parseGeminiUsage(chunk.get("usageMetadata")));
                events.add(blocked);
                return events;
            }
            UnifiedUsage trailingUsage = parseGeminiUsage(chunk.get("usageMetadata"));
            if (trailingUsage != null) {
                UnifiedStreamEvent usageEvent = new UnifiedStreamEvent();
                usageEvent.setType("usage_only");
                usageEvent.setUsage(trailingUsage);
                events.add(usageEvent);
            }
            return events;
        }

        JsonNode candidate = candidates.get(0);
        JsonNode parts = candidate.path("content").path("parts");
        String finishReason = mapFinishReason(textOrNull(candidate.get("finishReason")));

        if (parts.isArray()) {
            int partIndex = 0;
            for (JsonNode part : parts) {
                boolean isThought = part.path("thought").asBoolean(false);

                // 思考增量（thought flag 为 true 的 text part）
                if (nonEmptyText(part.get("text")) && isThought) {
                    UnifiedStreamEvent e = new UnifiedStreamEvent();
                    e.setType("thinking_delta");
                    e.setOutputIndex(partIndex);
                    e.setThinkingDelta(part.get("text").asText());
                    events.add(e);
                }
                // 普通文本增量（空串不构成增量，避免跨协议编码时反复重开内容块）
                else if (nonEmptyText(part.get("text")) && !isThought) {
                    UnifiedStreamEvent e = new UnifiedStreamEvent();
                    e.setType("text_delta");
                    e.setOutputIndex(partIndex);
                    e.setTextDelta(part.get("text").asText());
                    events.add(e);
                }

                // 函数调用
                if (part.has("functionCall")) {
                    JsonNode fc = part.get("functionCall");
                    String callId = fc.path("id").asText("call_" + UUID.randomUUID());
                    int slot = nextToolIndex.getAndIncrement();

                    // tool_call 开始
                    UnifiedStreamEvent begin = new UnifiedStreamEvent();
                    begin.setType("tool_call");
                    begin.setOutputIndex(slot);
                    String thoughtSig = textOrNull(part.get("thoughtSignature"));
                    if (thoughtSig == null) {
                        thoughtSig = textOrNull(part.get("thought_signature"));
                    }
                    if (thoughtSig != null) {
                        begin.setMetadata(Map.of("thoughtSignature", thoughtSig));
                    }
                    begin.setToolCallId(callId);
                    begin.setToolName(fc.path("name").asText());
                    events.add(begin);

                    // 参数（Gemini 一次性发送完整参数）
                    UnifiedStreamEvent args = new UnifiedStreamEvent();
                    args.setType("tool_call_delta");
                    args.setOutputIndex(slot);
                    args.setToolCallId(callId);
                    args.setArgumentsDelta(functionArguments(fc, candidate, "functionCall.args"));
                    events.add(args);
                }
                partIndex++;
            }
        }

        // finish_reason
        if (finishReason != null) {
            JsonNode usageNode = chunk.get("usageMetadata");
            UnifiedStreamEvent done = new UnifiedStreamEvent();
            done.setType("done");
            done.setFinishReason("stop".equals(finishReason) && nextToolIndex.get() > 0 ? "tool_calls" : finishReason);
            done.setUsage(parseGeminiUsage(usageNode));
            // 透传 candidate 级别 metadata（safetyRatings/citationMetadata 等），
            // 由 Adapter 在最终 chunk 输出，避免流式场景丢失安全/引用信号
            Map<String, Object> candidateMeta = parseCandidateMetadata(candidate);
            if (!candidateMeta.isEmpty()) {
                done.setMetadata(candidateMeta);
            }
            events.add(done);
        }

        return events;
    }

    // ==================== 工具方法 ====================

    /**
     * Gemini finishReason → 统一 finishReason 映射。
     * <p>
     * 补全 2024-2025 新增 finishReason 的映射，避免异常状态原样透传到 Unified
     * 后被其他协议的 encode 吞掉（如 Gemini encode 的 default→STOP）。
     * default 保留原样透传以兼容未来新增值。
     * </p>
     */
    private String mapFinishReason(String reason) {
        if (reason == null) return null;
        return switch (reason) {
            // 正常结束
            case "STOP" -> "stop";
            case "MAX_TOKENS" -> "length";
            case "FUNCTION_CALL" -> "tool_calls";
            // 安全/内容过滤类
            case "SAFETY", "RECITATION", "LANGUAGE", "BLOCKLIST",
                 "PROHIBITED_CONTENT", "SPII",
                 "IMAGE_SAFETY", "IMAGE_PROHIBITED_CONTENT",
                 "NO_IMAGE", "IMAGE_RECITATION" -> "content_filter";
            case "MALFORMED_FUNCTION_CALL", "UNEXPECTED_TOOL_CALL" -> "error";
            // 工具调用次数超限（类似长度限制）
            case "TOO_MANY_TOOL_CALLS" -> "length";
            // 响应异常类
            case "MALFORMED_RESPONSE", "MISSING_THOUGHT_SIGNATURE" -> "error";
            // 通用兜底（Gemini 表示"其他原因"，通常为正常结束的其他情况）
            case "OTHER" -> "stop";
            // 未知值原样透传，由上层 encode 处理
            default -> reason;
        };
    }

    /**
     * 解析 candidate 级别的扩展元数据。
     * <p>包括 safetyRatings、citationMetadata、groundingMetadata、groundingAttributions、
     * urlContextMetadata、avgLogprobs、logprobsResult、tokenCount、finishMessage、index。
     * 这些字段在跨协议转换时不应丢失，存入 UnifiedOutput.metadata 供 Adapter 层输出。</p>
     * <p><b>注意：</b>此列表为白名单，Gemini 后续新增的 candidate 字段（如 mediaModality 等）
     * 不会自动透传。如需支持新字段，请同步更新此列表。</p>
     */
    private Map<String, Object> parseCandidateMetadata(JsonNode candidate) {
        Map<String, Object> meta = new LinkedHashMap<>();
        // 白名单：仅透传已知的安全/引用/grounding/logprobs 等结构化字段。
        // Gemini 新增字段需手动加入此列表才会透传，避免意外泄露未结构化字段。
        String[] fields = {
                "safetyRatings", "citationMetadata", "groundingMetadata",
                "groundingAttributions", "urlContextMetadata", "avgLogprobs",
                "logprobsResult", "tokenCount", "finishMessage", "index"
        };
        for (String field : fields) {
            JsonNode node = candidate.get(field);
            if (node != null && !node.isNull() && !node.isMissingNode()) {
                meta.put(field, objectMapper.convertValue(node, Object.class));
            }
        }
        return meta;
    }

    /**
     * 解析响应级别的扩展元数据。
     * <p>包括 responseId、promptFeedback。modelVersion 已用于设置 UnifiedResponse.model。</p>
     */
    private Map<String, Object> parseResponseMetadata(JsonNode fullJson) {
        Map<String, Object> meta = new LinkedHashMap<>();
        String[] fields = {"responseId", "promptFeedback"};
        for (String field : fields) {
            JsonNode node = fullJson.get(field);
            if (node != null && !node.isNull() && !node.isMissingNode()) {
                meta.put(field, objectMapper.convertValue(node, Object.class));
            }
        }
        return meta;
    }

    /** 解析 Gemini usage（promptTokenCount / candidatesTokenCount / totalTokenCount / cachedContentTokenCount） */
    private UnifiedUsage parseGeminiUsage(JsonNode usageNode) {
        if (usageNode == null || usageNode.isNull() || usageNode.isMissingNode()) {
            return null;
        }
        UnifiedUsage usage = new UnifiedUsage();
        usage.setInputTokens(usageNode.path("promptTokenCount").isMissingNode()
                ? null : usageNode.path("promptTokenCount").asInt());
        usage.setOutputTokens(usageNode.path("candidatesTokenCount").isMissingNode()
                ? null : usageNode.path("candidatesTokenCount").asInt());
        usage.setTotalTokens(usageNode.path("totalTokenCount").isMissingNode()
                ? null : usageNode.path("totalTokenCount").asInt());
        // 解析缓存命中 Token：Gemini API 返回 cachedContentTokenCount 表示缓存内容的 token 数
        JsonNode cachedNode = usageNode.path("cachedContentTokenCount");
        if (!cachedNode.isMissingNode() && !cachedNode.isNull()) {
            usage.setCachedInputTokens(cachedNode.asInt());
        }
        if (usageNode.has("thoughtsTokenCount") && !usageNode.get("thoughtsTokenCount").isNull()) {
            usage.setReasoningTokens(usageNode.get("thoughtsTokenCount").asInt());
        }
        return usage;
    }

}
