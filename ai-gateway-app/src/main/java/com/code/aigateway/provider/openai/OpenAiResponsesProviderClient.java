package com.code.aigateway.provider.openai;

import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.core.capability.ReasoningSemanticMapper;
import com.code.aigateway.core.protocol.NativeHistoryRepair;
import com.code.aigateway.core.resilience.CircuitBreakerManager;
import com.code.aigateway.sdk.model.UnifiedMessage;
import com.code.aigateway.sdk.model.UnifiedOutput;
import com.code.aigateway.sdk.model.UnifiedPart;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedResponse;
import com.code.aigateway.sdk.model.UnifiedResponseFormat;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.code.aigateway.sdk.model.UnifiedReasoningConfig;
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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * OpenAI Responses API 提供商客户端
 * <p>
 * 适配 OpenAI 新格式 /v1/responses 端点，
 * 支持流式/非流式、工具调用（含多轮）、错误处理与重试。
 * </p>
 * <p>
 * 关键差异（与 Chat Completions 相比）：
 * <ul>
 *   <li>messages → input（不同的消息结构）</li>
 *   <li>system prompt → instructions 字段</li>
 *   <li>function_call 用 call_id 而非 tool_call_id</li>
 *   <li>流式 event type 用点分命名如 response.output_text.delta</li>
 *   <li>max_tokens → max_output_tokens</li>
 * </ul>
 * </p>
 *
 * @author sst
 */
@Component
@Slf4j
public class OpenAiResponsesProviderClient extends AbstractProviderClient {

    private static final String RESPONSES_PATH = "/v1/responses";

    private final ReasoningSemanticMapper reasoningSemanticMapper;

    public OpenAiResponsesProviderClient(ReactorClientHttpConnector httpConnector,
                                         ObjectMapper objectMapper,
                                         GatewayProperties gatewayProperties,
                                         CircuitBreakerManager circuitBreakerManager,
                                         ReasoningSemanticMapper reasoningSemanticMapper) {
        super(httpConnector, objectMapper, gatewayProperties, circuitBreakerManager);
        this.reasoningSemanticMapper = reasoningSemanticMapper;
    }

    @Override
    public ProviderType getProviderType() {
        return ProviderType.OPENAI_RESPONSES;
    }

    @Override
    public Mono<UnifiedResponse> chat(UnifiedRequest request) {
        Map<String, Object> requestBody = buildRequestBody(request, false);
        String providerCode = resolveRuntimeConfig(request).providerName();
        Mono<UnifiedResponse> call = withKeyDegradedRetry(request, config -> {
            log.debug("[OpenAI Responses] 发送非流式请求, provider={}, model={}, bodyKeys={}",
                    config.providerName(), request.getModel(), requestBody.keySet());

            Mono<JsonNode> responseMono = buildWebClient(config, extractCorrelationId(request))
                    .post()
                    .uri(RESPONSES_PATH)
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
                    .map(this::parseResponse);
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
            // 每次 Key 重试使用全新的解析器，避免残留脏数据
            OpenAiResponsesStreamParser state = new OpenAiResponsesStreamParser();
            log.debug("[OpenAI Responses] 发送流式请求, provider={}, model={}, bodyKeys={}",
                    config.providerName(), request.getModel(), requestBody.keySet());

            Flux<ServerSentEvent<String>> sseFlux = applyStreamTimeouts(
                    buildWebClient(config, extractCorrelationId(request))
                            .post()
                            .uri(RESPONSES_PATH)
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
                    .concatMap(event -> parseStreamEvent(event, state,
                            "openai-responses".equals(request.getRequestProtocol()) && request.getNativeHistory() != null
                                    && request.getNativeHistory().containsKey("input")));
        }, firstTokenReceived);
        return withCircuitBreakerFlux(providerCode, request.getModel(), call)
                .onErrorMap(this::mapTransportError);
    }

    // ==================== 请求构建 ====================

    private Map<String, Object> buildRequestBody(UnifiedRequest request, boolean stream) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", request.getModel());
        body.put("stream", stream);

        // system prompt → instructions
        boolean chatSystemPrefix = "openai-chat".equals(request.getRequestProtocol());
        if (!chatSystemPrefix && request.getSystemPrompt() != null && !request.getSystemPrompt().isBlank()) {
            body.put("instructions", request.getSystemPrompt());
        }

        // messages → input（同协议时回放客户端原始 input，回放前做工具配对修复）
        Object nativeInput = nativeHistoryField(request, "openai-responses", "input");
        if (nativeInput != null) {
            body.put("input", NativeHistoryRepair.repairResponsesInput(nativeInput));
        } else {
            List<Object> inputItems = buildInput(request);
            if (chatSystemPrefix && request.getSystemPrompt() != null && !request.getSystemPrompt().isBlank()) {
                inputItems.addFirst(Map.of("role", "system", "content", request.getSystemPrompt()));
            }
            body.put("input", inputItems);

            // 调试日志：记录发送到上游的 input 大小和 messages 状态
            if (inputItems.isEmpty()) {
                log.warn("[OpenAI Responses] 构建请求体时 input 为空, messages={}, systemPrompt={}",
                        request.getMessages() != null ? request.getMessages().size() : "null",
                        request.getSystemPrompt() != null ? "present" : "null");
            }
        }

        // 生成配置
        if (request.getGenerationConfig() != null) {
            if (request.getGenerationConfig().getTemperature() != null) {
                body.put("temperature", request.getGenerationConfig().getTemperature());
            }
            if (request.getGenerationConfig().getTopP() != null) {
                body.put("top_p", request.getGenerationConfig().getTopP());
            }
            if (request.getGenerationConfig().getParallelToolCalls() != null) {
                body.put("parallel_tool_calls", request.getGenerationConfig().getParallelToolCalls());
            }
            if (request.getGenerationConfig().getMaxOutputTokens() != null) {
                body.put("max_output_tokens", request.getGenerationConfig().getMaxOutputTokens());
            }
            if (request.getGenerationConfig().getStopSequences() != null && !request.getGenerationConfig().getStopSequences().isEmpty()) {
                body.put("stop", request.getGenerationConfig().getStopSequences());
            }
            if (request.getGenerationConfig().getReasoning() != null) {
                Map<String, Object> reasoning = reasoningSemanticMapper.toOpenAiResponsesReasoning(
                        request.getGenerationConfig().getReasoning());
                if (reasoning != null && !reasoning.isEmpty()) {
                    body.put("reasoning", reasoning);
                }
            }
        }

        // 工具定义：tool_choice=none 时不声明工具，保证任何上游都不会调用工具
        boolean toolsDisabled = request.getToolChoice() != null && "none".equals(request.getToolChoice().getType());
        if (!toolsDisabled && request.getTools() != null && !request.getTools().isEmpty()) {
            body.put("tools", buildTools(request.getTools()));
        }
        if (request.getToolChoice() != null) {
            Object toolChoice = buildToolChoice(request.getToolChoice());
            if (toolChoice != null) {
                body.put("tool_choice", toolChoice);
            }
        }
        if (request.getGenerationConfig() != null && request.getGenerationConfig().getParallelToolCalls() != null) {
            body.put("parallel_tool_calls", request.getGenerationConfig().getParallelToolCalls());
        } else if (request.getToolChoice() != null && Boolean.TRUE.equals(request.getToolChoice().getDisableParallelToolUse())) {
            body.put("parallel_tool_calls", false);
        }
        // 结构化输出：其他协议的 response_format 映射为 Responses 的 text.format
        //（同协议时下方原生回放会直接使用客户端的 text 字段）
        if (request.getResponseFormat() != null) {
            body.put("text", Map.of("format", buildTextFormat(request.getResponseFormat())));
        }
        // 同协议：网关没有统一表示的 Responses 专有参数原样回放，避免重建丢失
        //（input 已在上方按协议回放或重建，不再重复回放）
        preserveNativeHistory(request, body, "openai-responses", "instructions", "text",
                "include", "truncation", "store", "conversation", "service_tier", "prompt_cache_key",
                "prompt_cache_retention", "safety_identifier", "background", "max_tool_calls", "top_logprobs", "metadata");
        if (!toolsDisabled) {
            preserveNativeHistory(request, body, "openai-responses", "tool_choice");
        }
        if (!toolsDisabled && "openai-responses".equals(request.getRequestProtocol()) && request.getNativeHistory() != null
                && request.getNativeHistory().get("tools") instanceof List<?> tools) {
            // Preserve native tool options; normalize the legacy nested function shorthand.
            body.put("tools", tools.stream().map(tool -> {
                if (tool instanceof Map<?, ?> map && "function".equals(map.get("type"))
                        && map.get("function") instanceof Map<?, ?> function) {
                    Map<Object, Object> flat = new LinkedHashMap<>(function);
                    flat.put("type", "function");
                    return flat;
                }
                return tool;
            }).toList());
        }
        if ("openai-responses".equals(request.getRequestProtocol()) && request.getNativeHistory() != null
                && request.getNativeHistory().containsKey("input") && !request.getNativeHistory().containsKey("instructions")) {
            body.remove("instructions");
        }
        return body;
    }

    /**
     * 构建 input 数组（Responses API 的消息格式）
     * <p>
     * 角色映射：
     * - user → {role:"user", content:[...]}
     * - assistant → {role:"assistant", content:[...]}
     * - assistant + toolCalls → 多个 {type:"function_call", ...} 条目
     * - tool → {type:"function_call_output", call_id, output}
     * </p>
     */
    private List<Object> buildInput(UnifiedRequest request) {
        Map<String, String> toolCallIdMappings = new HashMap<>();
        List<Object> input = new ArrayList<>();
        if (request.getMessages() == null) return input;
        for (UnifiedMessage msg : request.getMessages()) {
            switch (msg.getRole()) {
                case "user", "developer", "system" -> input.add(buildMessageInputItem(msg.getRole(), msg));
                case "assistant" -> {
                    // 如果有 toolCalls，先输出 assistant 内容
                    if (msg.getParts() != null && !msg.getParts().isEmpty()) {
                        for (UnifiedPart part : msg.getParts()) {
                            if (part.getAttributes() != null && part.getAttributes().get("responses_reasoning") instanceof Map<?, ?> reasoning) {
                                input.add(reasoning);
                            }
                        }
                        if (msg.getParts().stream().anyMatch(p -> !"thinking".equals(p.getType()))) {
                            input.add(buildMessageInputItem("assistant", msg));
                        }
                    }
                    // tool_calls → function_call 条目
                    if (msg.getToolCalls() != null) {
                        for (UnifiedToolCall tc : msg.getToolCalls()) {
                            String responsesCallId = "openai-responses".equals(request.getRequestProtocol()) ? tc.getId()
                                    : mapToolCallIdForResponses(tc.getId(), toolCallIdMappings);
                            Map<String, Object> fc = new LinkedHashMap<>();
                            fc.put("type", "function_call");
                            if (!"openai-responses".equals(request.getRequestProtocol())) fc.put("id", responsesCallId);
                            fc.put("call_id", responsesCallId);
                            fc.put("name", tc.getToolName());
                            fc.put("arguments", tc.getArgumentsJson());
                            input.add(fc);
                        }
                    }
                }
                case "tool" -> {
                    Map<String, Object> output = new LinkedHashMap<>();
                    output.put("type", "function_call_output");
                    output.put("call_id", "openai-responses".equals(request.getRequestProtocol()) ? msg.getToolCallId()
                            : mapToolCallIdForResponses(msg.getToolCallId(), toolCallIdMappings));
                    boolean hasMedia = msg.getParts() != null && msg.getParts().stream().anyMatch(p -> "image".equals(p.getType()));
                    boolean toolError = Boolean.TRUE.equals(msg.getToolResultError());
                    Object result;
                    if (!hasMedia) {
                        // function_call_output 没有 is_error 字段，以文本说明保留错误语义
                        String text = extractTextContent(msg);
                        result = toolError ? OpenAiProviderClient.withToolResultErrorNote(text) : text;
                    } else {
                        result = buildMessageInputItem("user", msg).get("content");
                        if (toolError && result instanceof List<?> parts) {
                            List<Object> withNote = new ArrayList<>();
                            withNote.add(Map.of("type", "input_text", "text", OpenAiProviderClient.TOOL_RESULT_ERROR_NOTE));
                            withNote.addAll(parts);
                            result = withNote;
                        }
                    }
                    output.put("output", result);
                    input.add(output);
                }
                default -> log.warn("[OpenAI Responses] 忽略不支持的角色: {}", msg.getRole());
            }
        }
        return input;
    }

    /**
     * 构建标准 Responses API message input item。
     * <p>
     * 为兼容严格上游实现，显式输出 type=message，content 使用 input_text / input_image 数组格式。
     * </p>
     */
    private Map<String, Object> buildMessageInputItem(String role, UnifiedMessage msg) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "message");
        item.put("role", role);

        String textContentType = resolveMessageTextContentType(role);
        if (msg.getParts() == null || msg.getParts().isEmpty()) {
            item.put("content", List.of(Map.of("type", textContentType, "text", "")));
            return item;
        }

        // 检查是否只有文本内容（快速路径）
        boolean hasOnlyText = msg.getParts().stream().allMatch(p -> "text".equals(p.getType()));
        if (hasOnlyText) {
            item.put("content", List.of(Map.of("type", textContentType, "text", extractTextContent(msg))));
            return item;
        }

        // 包含图片等非文本内容，构建混合 content 数组
        List<Map<String, Object>> contentList = new ArrayList<>();
        for (UnifiedPart part : msg.getParts()) {
            if ("text".equals(part.getType())) {
                String text = part.getText() != null ? part.getText() : "";
                if (!text.isEmpty()) {
                    contentList.add(Map.of("type", textContentType, "text", text));
                }
            } else if ("image".equals(part.getType())) {
                contentList.add(buildResponsesImageContent(part));
            } else if (UnifiedPart.TYPE_FILE.equals(part.getType())) {
                Map<String, Object> filePart = buildResponsesFileContent(part);
                if (filePart != null) {
                    contentList.add(filePart);
                }
            }
        }

        if (contentList.isEmpty()) {
            contentList.add(Map.of("type", textContentType, "text", ""));
        }
        item.put("content", contentList);
        return item;
    }

    /**
     * 根据消息角色选择 Responses API 文本 content 类型。
     * <p>
     * user 历史消息属于输入语义，使用 input_text；assistant 历史消息属于输出语义，
     * 使用 output_text，避免严格上游在重放历史 assistant 消息时校验失败。
     * </p>
     */
    private String resolveMessageTextContentType(String role) {
        return "assistant".equals(role) ? "output_text" : "input_text";
    }

    /**
     * 构建 Responses API 图片 content 项
     * <p>
     * 格式：{type:"input_image", image_url:"https://..." | "data:image/...;base64,...", detail?"high"}
     * </p>
     */
    private Map<String, Object> buildResponsesImageContent(UnifiedPart part) {
        Map<String, Object> imageContent = new LinkedHashMap<>();
        imageContent.put("type", "input_image");

        // 构建 image_url
        if (part.getUrl() != null && !part.getUrl().isBlank()) {
            imageContent.put("image_url", part.getUrl());
        } else if (part.getBase64Data() != null && !part.getBase64Data().isBlank()) {
            String mimeType = part.getMimeType() != null ? part.getMimeType() : "image/png";
            imageContent.put("image_url", "data:" + mimeType + ";base64," + part.getBase64Data());
        } else {
            throw new GatewayException(ErrorCode.INVALID_REQUEST, "image part is missing image_url or base64 data");
        }

        // detail 参数（可选）
        if (part.getAttributes() != null && part.getAttributes().get("detail") != null) {
            imageContent.put("detail", part.getAttributes().get("detail"));
        }
        return imageContent;
    }

    /** 构建 Responses API input_file content 项（跨协议多模态文件透传） */
    private Map<String, Object> buildResponsesFileContent(UnifiedPart part) {
        Map<String, Object> fileContent = new LinkedHashMap<>();
        fileContent.put("type", "input_file");
        if (part.getFileName() != null && !part.getFileName().isBlank()) {
            fileContent.put("filename", part.getFileName());
        }
        if (part.getBase64Data() != null && !part.getBase64Data().isBlank()) {
            String mime = part.getFileMimeType() != null ? part.getFileMimeType()
                    : (part.getMimeType() != null ? part.getMimeType() : "application/pdf");
            fileContent.put("file_data", "data:" + mime + ";base64," + part.getBase64Data());
            return fileContent;
        }
        if (part.getFileUri() != null && !part.getFileUri().isBlank()) {
            fileContent.put("file_url", part.getFileUri());
            return fileContent;
        }
        return null;
    }

    /**
     * 将统一模型中的工具调用 ID 映射为 Responses 请求内稳定、显式管理的 call_id。
     * <p>
     * 不再依赖原始 ID 的前缀语义，而是在单次请求内为每个原始 ID 建立一条稳定映射，
     * 确保 assistant 的 function_call 与后续 tool 的 function_call_output 始终复用同一个
     * Responses call_id。
     * </p>
     */
    private String mapToolCallIdForResponses(String originalId, Map<String, String> toolCallIdMappings) {
        if (originalId == null || originalId.isBlank()) {
            return "";
        }
        return toolCallIdMappings.computeIfAbsent(originalId,
                ignored -> "fc_" + toolCallIdMappings.size());
    }

    /**
     * 构建工具定义（Responses API 扁平格式）
     * <p>
     * Responses API 使用扁平结构：{type, name, description, parameters, strict}
     * 不同于 Chat Completions 的嵌套格式：{type, function: {name, ...}}
     * </p>
     */
    private List<Map<String, Object>> buildTools(List<UnifiedTool> tools) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (UnifiedTool tool : tools) {
            // 跨协议的内置工具：Anthropic web_search / Gemini googleSearch 等 → Responses 内置工具
            if ("server_web_search".equals(tool.getToolCategory())) {
                result.add(new LinkedHashMap<>(Map.of("type", "web_search")));
                continue;
            }
            if ("server_code_execution".equals(tool.getToolCategory())) {
                result.add(new LinkedHashMap<>(Map.of("type", "code_interpreter", "container", Map.of("type", "auto"))));
                continue;
            }
            if (tool.getName() == null || tool.getName().isBlank()) {
                continue;
            }
            Map<String, Object> toolDef = new LinkedHashMap<>();
            toolDef.put("type", tool.getType() != null ? tool.getType() : "function");
            toolDef.put("name", tool.getName());
            if (tool.getDescription() != null) {
                toolDef.put("description", tool.getDescription());
            }
            if (tool.getInputSchema() != null) {
                toolDef.put("parameters", tool.getInputSchema());
            }
            if (tool.getStrict() != null) {
                toolDef.put("strict", tool.getStrict());
            }
            result.add(toolDef);
        }
        return result;
    }

    private Object buildToolChoice(UnifiedToolChoice choice) {
        if (choice.getType() == null) return null;
        if ("none".equals(choice.getType())) {
            // tool_choice=none 时不声明工具，保证任何上游都不会调用工具
            return null;
        }
        if (!"specific".equals(choice.getType())) {
            return choice.getType();
        }
        return Map.of("type", "function", "name", choice.getToolName());
    }

    /** 将统一的 response_format 编码为 Responses 的 text.format。 */
    private static Map<String, Object> buildTextFormat(UnifiedResponseFormat format) {
        Map<String, Object> textFormat = new LinkedHashMap<>();
        textFormat.put("type", format.getType());
        if ("json_schema".equals(format.getType())) {
            textFormat.put("name", format.getName() != null ? format.getName() : "response");
            if (format.getStrict() != null) {
                textFormat.put("strict", format.getStrict());
            }
            if (format.getSchema() != null) {
                textFormat.put("schema", format.getSchema());
            }
            if (format.getDescription() != null) {
                textFormat.put("description", format.getDescription());
            }
        }
        return textFormat;
    }

    // ==================== 响应解析 ====================

    /**
     * 解析非流式响应
     * <p>
     * OpenAI Responses API 的正常响应体也包含 "error": null 字段，
     * 必须用 hasNonNull 而非 has 来判断是否真正存在错误。
     * </p>
     */
    private UnifiedResponse parseResponse(JsonNode json) {
        // 注意：必须用 hasNonNull，OpenAI Responses 正常响应中 "error" 字段值为 null，
        // 若用 has() 会把正常响应误判为错误
        if (json.hasNonNull("error")) {
            JsonNode errorNode = json.get("error");
            if (isContextLengthError(errorNode)) {
                throw upstreamEventError(errorNode, "context length exceeded");
            }
            String msg = errorNode.path("message").asText(null);
            String type = errorNode.path("type").asText(null);
            String code = errorNode.path("code").asText(null);

            // 构建详细的错误信息
            StringBuilder errorDetail = new StringBuilder();
            if (msg != null && !msg.isBlank()) {
                errorDetail.append(msg);
            }
            if (type != null && !type.isBlank()) {
                if (errorDetail.length() > 0) errorDetail.append(", ");
                errorDetail.append("type=").append(type);
            }
            if (code != null && !code.isBlank()) {
                if (errorDetail.length() > 0) errorDetail.append(", ");
                errorDetail.append("code=").append(code);
            }
            if (errorDetail.length() == 0) {
                // 兜底：记录完整 error 节点用于调试
                errorDetail.append("unknown error, raw=").append(errorNode);
            }

            log.warn("[OpenAI Responses] 上游返回错误响应: {}", errorDetail);
            throw new GatewayException(ErrorCode.PROVIDER_ERROR, "OpenAI Responses error: " + errorDetail);
        }

        List<UnifiedToolCall> toolCalls = new ArrayList<>();
        List<UnifiedPart> thinkingParts = new ArrayList<>();
        List<UnifiedPart> textParts = new ArrayList<>();
        StringBuilder textBuilder = new StringBuilder();

        JsonNode outputArray = json.path("output");
        if (outputArray.isArray()) {
            for (int i = 0; i < outputArray.size(); i++) {
                JsonNode item = outputArray.get(i);
                String type = item.path("type").asText();
                if ("message".equals(type)) {
                    // 提取 message content
                    JsonNode content = item.path("content");
                    if (content.isArray()) {
                        for (JsonNode c : content) {
                            String contentType = c.path("type").asText();
                            if ("refusal".equals(contentType)) {
                                // 上游拒绝：保留为带 refusal 标记的文本，Responses 客户端按 refusal part 原样返回
                                UnifiedPart refusalPart = new UnifiedPart();
                                refusalPart.setType("text");
                                refusalPart.setText(c.path("refusal").asText());
                                refusalPart.setAttributes(new java.util.LinkedHashMap<>(Map.of("refusal", Boolean.TRUE)));
                                textParts.add(refusalPart);
                            } else if ("output_text".equals(contentType) || "input_text".equals(contentType) || "text".equals(contentType)) {
                                textBuilder.append(c.path("text").asText());
                            } else if ("reasoning".equals(contentType)) {
                                UnifiedPart thinkingPart = new UnifiedPart();
                                thinkingPart.setType("thinking");
                                thinkingPart.setText(c.path("text").asText());
                                thinkingParts.add(thinkingPart);
                            }
                        }
                    }
                } else if ("reasoning".equals(type)) {
                    JsonNode summary = item.path("summary");
                    if (summary.isArray() && !summary.isEmpty()) {
                        for (JsonNode s : summary) {
                            UnifiedPart thinkingPart = new UnifiedPart();
                            thinkingPart.setType("thinking");
                            thinkingPart.setText(s.path("text").asText());
                            thinkingParts.add(thinkingPart);
                        }
                    } else {
                        JsonNode content = item.path("content");
                        if (content.isArray()) {
                            for (JsonNode c : content) {
                                UnifiedPart thinkingPart = new UnifiedPart();
                                thinkingPart.setType("thinking");
                                thinkingPart.setText(c.path("text").asText());
                                thinkingParts.add(thinkingPart);
                            }
                        }
                    }
                } else if ("function_call".equals(type)) {
                    UnifiedToolCall call = new UnifiedToolCall();
                    // 优先使用 call_id（Responses API 标准字段），回退到 id
                    String callId = textOrNull(item.get("call_id"));
                    call.setId(callId != null ? callId : textOrNull(item.get("id")));
                    call.setType("function");
                    call.setToolName(item.path("name").asText());
                    call.setArgumentsJson(upstreamArguments(item.get("arguments"), true,
                            !"incomplete".equals(json.path("status").asText()) && !"failed".equals(json.path("status").asText()),
                            "output[" + i + "].arguments"));
                    toolCalls.add(call);
                }
            }
        }

        UnifiedOutput output = new UnifiedOutput();
        output.setRole("assistant");
        List<UnifiedPart> outputParts = new ArrayList<>();
        outputParts.addAll(textParts);
        if (!textBuilder.isEmpty()) {
            UnifiedPart part = new UnifiedPart();
            part.setType("text");
            part.setText(textBuilder.toString());
            outputParts.add(part);
        }
        outputParts.addAll(thinkingParts);
        output.setParts(outputParts);
        output.setToolCalls(toolCalls.isEmpty() ? null : toolCalls);

        String status = textOrNull(json.get("status"));
        String finishReason = finishReason(json, status, !toolCalls.isEmpty());

        UnifiedResponse response = new UnifiedResponse();
        response.setId(textOrNull(json.get("id")));
        response.setModel(textOrNull(json.get("model")));
        response.setProvider("openai-responses");
        response.setCreated(longOrNull(json.get("created_at")));
        response.setFinishReason(finishReason);
        response.setUsage(parseResponseUsage(json.get("usage")));
        response.setOutputs(List.of(output));
        response.setNativePayload(json);
        return response;
    }

    /**
     * 解析流式 SSE 事件
     * <p>
     * Responses API 使用点分命名的事件类型：
     * - response.output_text.delta → TEXT_DELTA
     * - response.function_call_arguments.delta → TOOL_CALL_DELTA
     * - response.output_item.added → tool_call 开始
     * - response.completed → DONE
     * </p>
     */
    private Flux<UnifiedStreamEvent> parseStreamEvent(ServerSentEvent<String> event, OpenAiResponsesStreamParser state,
                                                       boolean nativeStream) {
        String data = event.data();
        // 官方 Responses API 不发送 [DONE]，但 sub2api 等兼容上游会在 response.completed 之后追加，
        // 该终止符不是 JSON，必须跳过而不是当作流解析错误
        if (data == null || data.isBlank() || "[DONE]".equals(data.trim())) {
            return Flux.empty();
        }

        JsonNode json;
        try {
            json = objectMapper.readTree(data);
        } catch (JsonProcessingException e) {
            return Flux.error(new GatewayException(ErrorCode.STREAM_PARSE_ERROR,
                    "failed to parse OpenAI Responses stream chunk"));
        }

        String eventType = event.event() != null ? event.event() : textOrNull(json.get("type"));
        if (eventType == null) {
            return Flux.empty();
        }
        if (nativeStream && !Set.of("error", "response.failed", "response.cancelled").contains(eventType)) {
            Flux<UnifiedStreamEvent> events;
            if (Set.of("response.completed", "response.done", "response.incomplete").contains(eventType)) {
                events = handleCompleted(json, state, eventType, true);
            } else {
                validateNativeToolIdentity(eventType, json, state);
                UnifiedStreamEvent raw = new UnifiedStreamEvent();
                raw.setType("responses_native");
                events = Flux.just(raw);
            }
            return events.doOnNext(raw -> raw.setMetadata(Map.of("responses_event", eventType, "responses_data", data,
                    "responses_sequence", json.path("sequence_number").asLong(-1))));
        }

        return switch (eventType) {
            case "response.output_item.added" -> handleOutputItemAdded(json, state);
            case "response.content_part.added" -> handleContentPartAdded(json);
            case "response.output_text.delta" -> handleTextDelta(json);
            case "response.reasoning.delta", "response.reasoning_summary_text.delta" -> handleReasoningDelta(json);
            case "response.function_call_arguments.delta" -> handleFunctionCallDelta(json, state);
            case "response.function_call_arguments.done" -> reconcileCompletedArguments(
                    json.get("arguments"), resolveArgumentIdentity(json, state), state);
            case "response.output_item.done" -> handleOutputItemDone(json, state);
            case "response.completed", "response.done", "response.incomplete" -> handleCompleted(json, state, eventType, false);
            case "response.failed", "response.cancelled" -> Flux.error(upstreamEventError(
                    json.path("response").path("error"), "upstream response failed"));
            case "error" -> Flux.error(upstreamEventError(json.has("error") ? json.path("error") : json, "stream error"));
            default -> Flux.empty();
        };
    }

    /** Validate native function call identities while preserving the exact original wire event. */
    private void validateNativeToolIdentity(String type, JsonNode json, OpenAiResponsesStreamParser state) {
        if ("response.output_item.added".equals(type)) {
            handleOutputItemAdded(json, state);
        } else if ("response.function_call_arguments.delta".equals(type)) {
            handleFunctionCallDelta(json, state);
        } else if ("response.function_call_arguments.done".equals(type)) {
            reconcileCompletedArguments(json.get("arguments"), resolveArgumentIdentity(json, state), state);
        } else if ("response.output_item.done".equals(type) && "function_call".equals(json.path("item").path("type").asText())) {
            handleOutputItemDone(json, state);
        }
    }

    /** Resolve all identifiers supplied by a function argument event. */
    private OpenAiResponsesStreamParser.StreamToolCallState resolveArgumentIdentity(JsonNode json, OpenAiResponsesStreamParser state) {
        return state.resolveToolCall(textOrNull(json.get("item_id")), textOrNull(json.get("call_id")), toolSlot(json.get("output_index")));
    }

    /** tool_call 条目添加 */
    private Flux<UnifiedStreamEvent> handleOutputItemAdded(JsonNode json, OpenAiResponsesStreamParser state) {
        JsonNode item = json.hasNonNull("item") ? json.get("item") : json.get("output");
        if (item == null || item.isMissingNode() || item.isNull()) {
            return Flux.empty();
        }
        String type = item.path("type").asText();
        String itemId = textOrNull(item.get("id"));
        if ("function_call".equals(type)) {
            Integer outputIndex = toolSlot(json.get("output_index"));
            String callId = textOrNull(item.get("call_id"));
            if (callId == null) {
                callId = itemId;
            }
            state.rememberToolCall(itemId, callId, outputIndex, item.path("name").asText());

            UnifiedStreamEvent e = new UnifiedStreamEvent();
            e.setType("tool_call");
            e.setOutputIndex(outputIndex);
            e.setItemId(itemId);
            e.setToolCallId(callId);
            e.setToolName(item.path("name").asText());
            return Flux.just(e);
        }
        return Flux.empty();
    }

    /** 文本增量 */
    private Flux<UnifiedStreamEvent> handleTextDelta(JsonNode json) {
        UnifiedStreamEvent e = new UnifiedStreamEvent();
        e.setType("text_delta");
        e.setOutputIndex(intOrNull(json.get("output_index")));
        e.setItemId(textOrNull(json.get("item_id")));
        e.setTextDelta(json.path("delta").asText());
        return Flux.just(e);
    }

    /** 思考内容增量（包括 reasoning delta 和 reasoning summary text delta） */
    private Flux<UnifiedStreamEvent> handleReasoningDelta(JsonNode json) {
        UnifiedStreamEvent e = new UnifiedStreamEvent();
        e.setType("thinking_delta");
        e.setOutputIndex(intOrNull(json.get("output_index")));
        e.setItemId(textOrNull(json.get("item_id")));
        e.setThinkingDelta(json.path("delta").asText());
        return Flux.just(e);
    }

    /** content_part 新增事件 */
    private Flux<UnifiedStreamEvent> handleContentPartAdded(JsonNode json) {
        JsonNode part = json.path("part");
        if ("reasoning".equals(part.path("type").asText())) {
            UnifiedStreamEvent e = new UnifiedStreamEvent();
            e.setType("thinking_delta");
            e.setOutputIndex(intOrNull(json.get("output_index")));
            e.setItemId(textOrNull(json.get("item_id")));
            e.setThinkingDelta(part.path("text").asText());
            return Flux.just(e);
        }
        return Flux.empty();
    }

    /** 工具参数增量 */
    private Flux<UnifiedStreamEvent> handleFunctionCallDelta(JsonNode json, OpenAiResponsesStreamParser state) {
        String delta = json.path("delta").asText();
        var tool = resolveArgumentIdentity(json, state);
        state.append(tool, delta);
        UnifiedStreamEvent e = UnifiedStreamEvent.toolCallDelta(tool.outputIndex, delta);
        e.setItemId(tool.itemId);
        e.setToolCallId(tool.callId);
        return Flux.just(e);
    }

    /** 输出条目完成 */
    private Flux<UnifiedStreamEvent> handleOutputItemDone(JsonNode json, OpenAiResponsesStreamParser state) {
        JsonNode item = json.path("item");
        if (!"function_call".equals(item.path("type").asText())) return Flux.empty();
        String itemId = textOrNull(item.get("id"));
        String callId = textOrNull(item.get("call_id"));
        OpenAiResponsesStreamParser.StreamToolCallState tool = state.resolveToolCall(itemId, callId, toolSlot(json.get("output_index")));
        boolean incomplete = "incomplete".equals(item.path("status").asText());
        Flux<UnifiedStreamEvent> remainder = incomplete ? Flux.empty() : reconcileCompletedArguments(item.get("arguments"), tool, state);
        state.forgetToolCall(tool, incomplete);
        return remainder;
    }

    /** Accept missing fragments supplied by a final snapshot only if they extend the exact emitted prefix. */
    private Flux<UnifiedStreamEvent> reconcileCompletedArguments(JsonNode node, OpenAiResponsesStreamParser.StreamToolCallState tool,
                                                                OpenAiResponsesStreamParser state) {
        String full = node == null ? null : node.textValue();
        String path = "output[" + tool.outputIndex + "].arguments";
        if (full == null || !full.startsWith(tool.arguments.toString())) {
            throw new GatewayException(ErrorCode.STREAM_PARSE_ERROR, path + " conflicts with the streamed arguments", path);
        }
        com.code.aigateway.sdk.protocol.ToolArguments.read(objectMapper, full, ErrorCode.STREAM_PARSE_ERROR, path);
        String suffix = full.substring(tool.arguments.length());
        if (suffix.isEmpty()) return Flux.empty();
        state.append(tool, suffix);
        UnifiedStreamEvent delta = UnifiedStreamEvent.toolCallDelta(tool.outputIndex, suffix);
        delta.setItemId(tool.itemId);
        delta.setToolCallId(tool.callId);
        return Flux.just(delta);
    }

    /** 响应完成 */
    private Flux<UnifiedStreamEvent> handleCompleted(JsonNode json, OpenAiResponsesStreamParser state, String eventType, boolean nativeStream) {
        JsonNode response = json.has("response") ? json.get("response") : json;
        String status = textOrNull(response.get("status"));

        UnifiedStreamEvent e = new UnifiedStreamEvent();
        e.setType("done");
        List<Flux<UnifiedStreamEvent>> remaining = new ArrayList<>();
        if (status == null) status = "response.incomplete".equals(eventType) ? "incomplete" : "completed";
        if ("completed".equals(status)) {
            reconcileFinalOutput(response.get("output"), state, nativeStream, remaining);
        }
        e.setFinishReason(finishReason(response, status, state.hasToolCall()));
        e.setUsage(parseResponseUsage(response.get("usage")));
        state.clear();
        remaining.add(Flux.just(e));
        return Flux.concat(remaining);
    }

    /** Reconcile completed snapshots with every streamed call, preserving absence of optional output. */
    private void reconcileFinalOutput(JsonNode output, OpenAiResponsesStreamParser state, boolean nativeStream,
                                      List<Flux<UnifiedStreamEvent>> remaining) {
        if (output == null || output.isNull()) {
            for (var tool : state.toolCalls()) {
                if (tool.closedIncomplete) throw new GatewayException(ErrorCode.STREAM_PARSE_ERROR,
                        "A completed response contains an incomplete streamed tool call", "output[" + tool.outputIndex + "]");
                if (tool.arguments != null) com.code.aigateway.sdk.protocol.ToolArguments.read(objectMapper,
                        tool.arguments.toString(), ErrorCode.STREAM_PARSE_ERROR, "output[" + tool.outputIndex + "].arguments");
            }
            return;
        }
        int matched = 0;
        if (!output.isArray()) throw new GatewayException(ErrorCode.STREAM_PARSE_ERROR, "response.output must be an array", "output");
        for (int i = 0; i < output.size(); i++) {
            JsonNode item = output.get(i);
            if (!"function_call".equals(item.path("type").asText())) continue;
            if ("incomplete".equals(item.path("status").asText())) {
                throw new GatewayException(ErrorCode.STREAM_PARSE_ERROR, "A completed response contains an incomplete tool call", "output[" + i + "]");
            }
            var tool = state.snapshotCall(textOrNull(item.get("id")), textOrNull(item.get("call_id")), i,
                    textOrNull(item.get("name")), nativeStream);
            JsonNode args = item.path("arguments");
            if (tool == null) {
                com.code.aigateway.sdk.protocol.ToolArguments.read(objectMapper, args.textValue(), ErrorCode.STREAM_PARSE_ERROR,
                        "output[" + i + "].arguments");
                continue;
            }
            matched++;
            if (tool.arguments == null) {
                state.checkClosed(tool, args.textValue());
            } else {
                var suffix = reconcileCompletedArguments(args, tool, state);
                if (!nativeStream) remaining.add(suffix);
            }
        }
        if (matched != state.toolCalls().size()) {
            throw new GatewayException(ErrorCode.STREAM_PARSE_ERROR, "response.output is missing a streamed tool call", "output");
        }
    }
    /** Derive a client finish reason from response status, truncation details and emitted items. */
    private String finishReason(JsonNode response, String status, boolean tools) {
        if ("completed".equals(status) && tools) return "tool_calls";
        if ("incomplete".equals(status) && "content_filter".equals(response.path("incomplete_details").path("reason").asText())) {
            return "content_filter";
        }
        if ("failed".equals(status) || "cancelled".equals(status)) {
            throw upstreamEventError(response.path("error"), "upstream response " + status);
        }
        return mapStatus(status);
    }

    // ==================== 工具方法 ====================

    /**
     * status → finishReason 映射。
     * <p>
     * 修复：cancelled/in_progress/queued 等非终态或异常状态映射为 error，
     * 避免原样透传到 Unified 后被其他协议的 encode 当作未知值处理。
     * default 保留原样透传以兼容未来新增 status。
     * </p>
     */
    private String mapStatus(String status) {
        if (status == null) return null;
        return switch (status) {
            case "completed" -> "stop";
            case "incomplete" -> "length";
            case "failed" -> "error";
            case "cancelled" -> "error";
            // 中间状态不应出现在最终响应中，视为异常
            case "in_progress", "queued" -> "error";
            // 未知状态原样透传，由上层 encode 处理。记录 warn 以便发现上游新增 status。
            default -> {
                log.warn("[OpenAI Responses] 遇到未知上游 status: {}，原样透传到 Unified", status);
                yield status;
            }
        };
    }

    /** 解析 Responses API usage（input_tokens / output_tokens / total_tokens / cached_tokens） */
    private UnifiedUsage parseResponseUsage(JsonNode usageNode) {
        if (usageNode == null || usageNode.isNull() || usageNode.isMissingNode()) {
            return null;
        }
        UnifiedUsage usage = new UnifiedUsage();
        usage.setInputTokens(usageNode.path("input_tokens").isMissingNode()
                ? null : usageNode.path("input_tokens").asInt());
        usage.setCachedInputTokens(usageNode.path("input_tokens_details").path("cached_tokens").isMissingNode()
                ? null : usageNode.path("input_tokens_details").path("cached_tokens").asInt());
        usage.setOutputTokens(usageNode.path("output_tokens").isMissingNode()
                ? null : usageNode.path("output_tokens").asInt());
        usage.setTotalTokens(usageNode.path("total_tokens").isMissingNode()
                ? null : usageNode.path("total_tokens").asInt());
        usage.setReasoningTokens(intOrNull(usageNode.path("output_tokens_details").get("reasoning_tokens")));
        return usage;
    }

    private Integer intOrNull(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode() || !node.canConvertToInt()) {
            return null;
        }
        return node.asInt();
    }

}
