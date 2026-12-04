package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.error.ProtocolException;
import com.code.aigateway.sdk.model.*;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Google Gemini API 协议适配器
 * <p>
 * Gemini 协议特性：
 * <ul>
 *   <li>使用 NDJSON（非 SSE），isSse() 返回 false</li>
 *   <li>无初始事件和终止事件</li>
 *   <li>请求格式：contents 数组、systemInstruction、functionDeclarations</li>
 *   <li>响应格式：candidates[].content.parts[].text + usageMetadata</li>
 *   <li>role="model" 对应 "assistant"，role="function" 对应 tool 调用结果</li>
 * </ul>
 * </p>
 */
public class GeminiProtocolAdapter extends AbstractProtocolAdapter {

    public GeminiProtocolAdapter(ObjectMapper objectMapper) {
        super(objectMapper);
    }

    @Override
    public ProtocolType getProtocolType() {
        return ProtocolType.GEMINI;
    }

    @Override
    public boolean isSse() {
        // Gemini 使用 NDJSON，不是 SSE
        return false;
    }

    // ===================== 请求解析 =====================

    @Override
    @SuppressWarnings("unchecked")
    public UnifiedRequest parse(Object rawRequest) {
        Objects.requireNonNull(rawRequest, "rawRequest must not be null");
        Map<String, Object> req = toMap(rawRequest, "rawRequest");
        // A cache resource is scoped to its upstream project. No trusted binding is available.
        if (req.get("cachedContent") != null || req.get("cached_content") != null) {
            throw new ProtocolException(ErrorCode.INVALID_REQUEST,
                    "cachedContent cannot be bound to its upstream project; send the cached contents inline",
                    "cachedContent");
        }

        UnifiedRequest unified = new UnifiedRequest();
        unified.setRequestProtocol("gemini");
        unified.setResponseProtocol("gemini");
        unified.setModel(requireString(req, "model", "model is required"));
        unified.setStream(Boolean.TRUE.equals(req.get("stream")));
        Object genConfigObj = firstNonNull(req, "generationConfig", "generation_config");
        UnifiedGenerationConfig genConfig = parseGenerationConfig(genConfigObj instanceof Map<?, ?> gen
                ? toStringMap(gen) : req);
        unified.setGenerationConfig(genConfig);
        // 同步 responseFormat 到顶层 UnifiedRequest，确保跨协议路由到 OpenAI/Anthropic 时生效
        if (genConfig.getResponseFormat() != null) {
            unified.setResponseFormat(genConfig.getResponseFormat());
        }

        // 解析系统指令：systemInstruction / system_instruction
        unified.setSystemPrompt(extractSystemInstruction(firstNonNull(req, "systemInstruction", "system_instruction")));

        // 解析消息内容：contents → messages
        List<Map<String, Object>> contents = requireList(req, "contents", "contents is required");
        unified.setMessages(parseContents(contents));

        // 解析工具定义：functionDeclarations → tools
        unified.setTools(parseTools(req.get("tools")));

        // 解析 safetySettings / safety_settings
        Object safetyObj = firstNonNull(req, "safetySettings", "safety_settings");
        if (safetyObj instanceof List<?> safetyList) {
            if (unified.getMetadata() == null) {
                unified.setMetadata(new LinkedHashMap<>());
            }
            unified.getMetadata().put("safetySettings", safetyList);
        }

        unified.setToolChoice(parseToolConfig(req.getOrDefault("toolConfig", req.get("tool_config"))));

        return unified;
    }

    // ===================== 响应编码 =====================

    @Override
    @SuppressWarnings("unchecked")
    public Object encodeResponse(UnifiedResponse response) {
        Objects.requireNonNull(response, "response must not be null");

        // 构建 parts：thinking → 文本 → 工具调用
        List<Map<String, Object>> parts = new ArrayList<>();

        // thinking 内容（Gemini 3+ 使用 thought flag 标记）
        List<UnifiedPart> thinkingParts = response.collectThinkingParts();
        for (UnifiedPart tp : thinkingParts) {
            Map<String, Object> thoughtPart = new LinkedHashMap<>();
            thoughtPart.put("text", tp.getText() != null ? tp.getText() : "");
            thoughtPart.put("thought", true);
            if (tp.getAttributes() != null && tp.getAttributes().getOrDefault("thoughtSignature", tp.getAttributes().get("thought_signature")) instanceof String signature) {
                thoughtPart.put("thoughtSignature", signature);
            }
            parts.add(thoughtPart);
        }

        // 文本内容
        String text = response.collectText();
        if (text != null && !text.isEmpty()) {
            Map<String, Object> textPart = new LinkedHashMap<>();
            textPart.put("text", text);
            parts.add(textPart);
        }

        // 工具调用
        List<UnifiedToolCall> toolCalls = GenerationLimits.isTruncated(response.getFinishReason())
                ? List.of() : response.collectToolCalls();
        for (UnifiedToolCall tc : toolCalls) {
            Map<String, Object> fc = new LinkedHashMap<>();
            fc.put("name", tc.getToolName());
            if (tc.getId() != null) fc.put("id", tc.getId());
            fc.put("args", parseArguments(tc.getArgumentsJson()));

            Map<String, Object> functionCallPart = new LinkedHashMap<>();
            functionCallPart.put("functionCall", fc);
            if (tc.getThoughtSignature() != null) functionCallPart.put("thoughtSignature", tc.getThoughtSignature());
            parts.add(functionCallPart);
        }

        // 构建 candidate
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("role", "model");
        content.put("parts", parts);

        Map<String, Object> candidate = new LinkedHashMap<>();
        candidate.put("content", content);
        candidate.put("finishReason", mapFinishReason(response.getFinishReason()));

        // 透传 candidate 级别的扩展元数据（safetyRatings/groundingMetadata/citationMetadata 等）
        // 防护：跳过与 Gemini 固定字段同名的 key，避免覆盖 content/finishReason/candidates/modelVersion/usageMetadata
        if (response.getOutputs() != null && !response.getOutputs().isEmpty()) {
            UnifiedOutput firstOutput = response.getOutputs().get(0);
            if (firstOutput.getMetadata() != null) {
                java.util.Set<String> reservedKeys = java.util.Set.of(
                        "content", "finishReason", "candidates", "modelVersion", "usageMetadata");
                for (Map.Entry<String, Object> entry : firstOutput.getMetadata().entrySet()) {
                    String key = entry.getKey();
                    if (reservedKeys.contains(key)) {
                        // 跳过与固定字段冲突的 key，防止覆盖协议结构
                        continue;
                    }
                    candidate.put(key, entry.getValue());
                }
            }
        }

        // 构建响应
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("candidates", List.of(candidate));
        result.put("modelVersion", response.getModel());

        // 透传响应级别的扩展元数据（responseId/promptFeedback）
        // 防护：跳过与 Gemini 固定字段同名的 key，避免覆盖 candidates/modelVersion/usageMetadata
        if (response.getMetadata() != null) {
            java.util.Set<String> reservedKeys = java.util.Set.of(
                    "candidates", "modelVersion", "usageMetadata");
            for (Map.Entry<String, Object> entry : response.getMetadata().entrySet()) {
                String key = entry.getKey();
                if (reservedKeys.contains(key)) {
                    continue;
                }
                result.put(key, entry.getValue());
            }
        }

        // usageMetadata
        if (response.getUsage() != null) {
            result.put("usageMetadata", encodeUsageMetadata(response.getUsage()));
        }

        return result;
    }

    // ===================== 流式编码 =====================

    @Override
    public List<EncodedEvent> encodeStreamEvent(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        if ("done".equals(event.getType())) {
            return encodeDone(event, ctx);
        }
        if ("text_delta".equals(event.getType())) {
            return encodeTextDelta(event, ctx);
        }
        if ("thinking_delta".equals(event.getType())) {
            return encodeThinkingDelta(event, ctx);
        }
        if ("tool_call".equals(event.getType())) {
            return encodeToolCallStream(event, ctx);
        }
        if ("tool_call_delta".equals(event.getType())) {
            return encodeToolCallDeltaStream(event, ctx);
        }
        return List.of();
    }

    @Override
    public Object buildError(String message, String errorType, String code, String param) {
        // Gemini 错误格式：{error:{code(Integer), message, status}}
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", mapHttpStatus(errorType));
        error.put("message", message);
        error.put("status", errorType);
        return Map.of("error", error);
    }

    @Override
    public String mapErrorType(ErrorCode errorCode) {
        return switch (errorCode) {
            case INVALID_REQUEST, PROVIDER_BAD_REQUEST, CONTEXT_LENGTH_EXCEEDED -> "INVALID_ARGUMENT";
            case AUTH_FAILED, PROVIDER_AUTH_ERROR -> "UNAUTHENTICATED";
            case RATE_LIMITED, PROVIDER_RATE_LIMIT -> "RESOURCE_EXHAUSTED";
            case MODEL_NOT_FOUND, CAPABILITY_NOT_SUPPORTED -> "INVALID_ARGUMENT";
            case PROVIDER_RESOURCE_NOT_FOUND, PROVIDER_NOT_FOUND -> "NOT_FOUND";
            case PROVIDER_TIMEOUT, PROVIDER_CIRCUIT_OPEN, PROVIDER_DISABLED -> "INTERNAL";
            case PROVIDER_ERROR, PROVIDER_SERVER_ERROR -> "INTERNAL";
            default -> "INTERNAL";
        };
    }

    // ===================== 流式编码内部方法 =====================

    /** 编码文本增量流式事件 */
    private List<EncodedEvent> encodeTextDelta(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        ctx.tryMarkFirstContentSent();
        Map<String, Object> textPart = new LinkedHashMap<>();
        textPart.put("text", event.getTextDelta() != null ? event.getTextDelta() : "");

        List<Map<String, Object>> parts = List.of(textPart);
        return List.of(EncodedEvent.data(ctx.toJson(buildStreamChunk(parts, null, ctx))));
    }

    /** 编码思考增量流式事件（Gemini 3+ thought 内容） */
    private List<EncodedEvent> encodeThinkingDelta(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        ctx.tryMarkFirstContentSent();
        Map<String, Object> thoughtPart = new LinkedHashMap<>();
        thoughtPart.put("text", event.getThinkingDelta() != null ? event.getThinkingDelta() : "");
        thoughtPart.put("thought", true);

        List<Map<String, Object>> parts = List.of(thoughtPart);
        return List.of(EncodedEvent.data(ctx.toJson(buildStreamChunk(parts, null, ctx))));
    }

    /** 编码工具调用开始事件 */
    private List<EncodedEvent> encodeToolCallStream(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        ctx.tryMarkFirstContentSent();
        ctx.geminiTools().start(event);
        return List.of();
    }

    /** 编码工具调用参数增量事件 */
    @SuppressWarnings("unchecked")
    private List<EncodedEvent> encodeToolCallDeltaStream(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        ctx.geminiTools().append(event);
        return List.of();
    }

    /** 构建流式 chunk 结构 */
    private Map<String, Object> buildStreamChunk(List<Map<String, Object>> parts, String finishReason,
                                                  StreamEncodeContext ctx) {
        return buildStreamChunk(parts, finishReason, null, ctx);
    }

    /** 构建流式 chunk 结构（带候选级别 metadata） */
    private Map<String, Object> buildStreamChunk(List<Map<String, Object>> parts, String finishReason,
                                                  Map<String, Object> candidateMetadata, StreamEncodeContext ctx) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("role", "model");
        content.put("parts", parts);

        Map<String, Object> candidate = new LinkedHashMap<>();
        candidate.put("content", content);
        if (finishReason != null) {
            candidate.put("finishReason", finishReason);
        }
        // 透传候选级别 metadata（safetyRatings/citationMetadata 等）
        // 防护：跳过与固定字段同名的 key，避免覆盖 content/finishReason
        if (candidateMetadata != null && !candidateMetadata.isEmpty()) {
            java.util.Set<String> reservedKeys = java.util.Set.of(
                    "content", "finishReason", "candidates", "modelVersion", "usageMetadata");
            for (Map.Entry<String, Object> entry : candidateMetadata.entrySet()) {
                String key = entry.getKey();
                if (!reservedKeys.contains(key)) {
                    candidate.put(key, entry.getValue());
                }
            }
        }

        Map<String, Object> chunk = new LinkedHashMap<>();
        chunk.put("candidates", List.of(candidate));
        chunk.put("modelVersion", ctx.getModel());
        return chunk;
    }

    /**
     * done 事件编码：发射最终 chunk（携带 finishReason + 候选级别 metadata）。
     * <p>修复流式不对称：原实现静默丢弃 done 事件，导致客户端无法感知 finishReason 和
     * safetyRatings 等关键信号。现在统一在 done 事件中输出最终 chunk。</p>
     * <p>注：parts 为空列表（Gemini 协议允许最终 chunk 仅携带 finishReason + metadata）。
     * usageMetadata 在 Gemini 流式中通常与 finishReason 同 chunk 到达，但因 UnifiedStreamEvent.done
     * 已携带 usage，留待未来按需输出（当前实现与非流式对齐时机未成熟，避免引入兼容问题）。</p>
     */
    private List<EncodedEvent> encodeDone(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        String geminiFinishReason = mapFinishReason(event.getFinishReason());
        List<Map<String, Object>> parts;
        try {
            parts = "STOP".equals(geminiFinishReason) || "FUNCTION_CALL".equals(geminiFinishReason)
                    ? ctx.geminiTools().finish(objectMapper) : List.of();
        } finally {
            ctx.geminiTools().clear();
        }
        Map<String, Object> chunk = buildStreamChunk(parts, geminiFinishReason, event.getMetadata(), ctx);
        if (event.getUsage() != null) chunk.put("usageMetadata", encodeUsageMetadata(event.getUsage()));
        return List.of(EncodedEvent.data(ctx.toJson(chunk)));
    }

    // ===================== 请求解析内部方法 =====================

    /** 解析 contents 数组为统一消息列表 */
    @SuppressWarnings("unchecked")
    private List<UnifiedMessage> parseContents(List<Map<String, Object>> contents) {
        List<UnifiedMessage> result = new ArrayList<>();
        Map<String, String> pending = new LinkedHashMap<>();
        for (int i = 0; i < contents.size(); i++) {
            Map<String, Object> content = contents.get(i);
            String role = (String) content.get("role");
            String paramPath = "contents[" + i + "]";

            // Gemini role 映射：user → user, model → assistant, function → tool
            String unifiedRole = mapRoleFromGemini(role);

            if ("assistant".equals(unifiedRole)) pending.clear();
            parseContentParts(content, unifiedRole, result, paramPath, pending, i);
        }
        return result;
    }

    /** 解析普通 content 的 parts */
    @SuppressWarnings("unchecked")
    private void parseContentParts(Map<String, Object> content, String role,
                                   List<UnifiedMessage> result, String paramPath, Map<String, String> pending, int turn) {
        Object partsObj = content.get("parts");
        if (!(partsObj instanceof List<?> partsList)) return;

        List<UnifiedPart> textParts = new ArrayList<>();
        List<UnifiedToolCall> toolCalls = new ArrayList<>();

        for (int j = 0; j < partsList.size(); j++) {
            if (!(partsList.get(j) instanceof Map<?, ?> raw)) continue;
            Map<String, Object> part = toStringMap(raw);
            String partPath = paramPath + ".parts[" + j + "]";

            // 文本部分（普通文本，跳过 thought flag 标记的思考内容）
            if (part.get("text") instanceof String) {
                boolean isThought = part.get("thought") instanceof Boolean b && b;
                if (isThought) {
                    // 思考内容作为 thinking part 存储
                    UnifiedPart thinkingPart = new UnifiedPart();
                    thinkingPart.setType("thinking");
                    thinkingPart.setText((String) part.get("text"));
                    if (part.getOrDefault("thoughtSignature", part.get("thought_signature")) instanceof String sig) {
                        thinkingPart.setAttributes(Map.of("thoughtSignature", sig));
                    }
                    textParts.add(thinkingPart);
                } else {
                    textParts.add(textPart((String) part.get("text")));
                }
            }
            // functionCall → UnifiedToolCall
            else if (part.get("functionCall") instanceof Map<?, ?> fcRaw) {
                Map<String, Object> fc = toStringMap(fcRaw);
                UnifiedToolCall call = new UnifiedToolCall();
                call.setId(fc.get("id") instanceof String id && !id.isBlank() ? id : "fc_" + turn + "_" + j);
                call.setType("function");
                call.setToolName((String) fc.get("name"));
                call.setArgumentsJson(ToolArguments.object(objectMapper, fc.getOrDefault("args", Map.of()), ErrorCode.INVALID_REQUEST,
                        partPath + ".functionCall.args"));
                call.setThoughtSignature((String) part.getOrDefault("thoughtSignature", part.get("thought_signature")));
                if (pending.putIfAbsent(call.getId(), call.getToolName()) != null) {
                    throw new ProtocolException(ErrorCode.INVALID_REQUEST, "duplicate functionCall id", partPath);
                }
                toolCalls.add(call);
            }
            else if (part.get("functionResponse") instanceof Map<?, ?> fr) {
                result.add(parseFunctionResponse(fr, pending, partPath));
            }
            // inlineData / inline_data（区分图片与 PDF/音频/视频等文件）
            else if (firstNonNull(part, "inlineData", "inline_data") instanceof Map<?, ?> inlineRaw) {
                Map<String, Object> inline = toStringMap(inlineRaw);
                String mime = (String) firstNonNull(inline, "mimeType", "mime_type");
                String data = (String) inline.get("data");
                UnifiedPart mediaPart = new UnifiedPart();
                if (mime != null && !mime.toLowerCase().startsWith("image/")) {
                    mediaPart.setType(UnifiedPart.TYPE_FILE);
                    mediaPart.setFileMimeType(mime);
                } else {
                    mediaPart.setType(UnifiedPart.TYPE_IMAGE);
                }
                mediaPart.setMimeType(mime);
                mediaPart.setBase64Data(data);
                textParts.add(mediaPart);
            }
            else if (firstNonNull(part, "fileData", "file_data") instanceof Map<?, ?> fileRaw) {
                Map<String, Object> file = toStringMap(fileRaw);
                String mime = (String) firstNonNull(file, "mimeType", "mime_type");
                String uri = (String) firstNonNull(file, "fileUri", "file_uri");
                UnifiedPart mediaPart = new UnifiedPart();
                if (mime != null && !mime.toLowerCase().startsWith("image/")) {
                    mediaPart.setType(UnifiedPart.TYPE_FILE);
                    mediaPart.setFileMimeType(mime);
                    mediaPart.setFileUri(uri);
                } else {
                    mediaPart.setType(UnifiedPart.TYPE_IMAGE);
                }
                mediaPart.setMimeType(mime);
                mediaPart.setUrl(uri);
                textParts.add(mediaPart);
            }
        }

        // 构建消息
        if (!textParts.isEmpty() || !toolCalls.isEmpty()) {
            UnifiedMessage msg = new UnifiedMessage();
            msg.setRole(role);
            msg.setParts(textParts);
            if (!toolCalls.isEmpty()) msg.setToolCalls(toolCalls);
            result.add(msg);
        }
    }

    /** 解析 functionResponse → role=tool 的消息 */
    @SuppressWarnings("unchecked")
    private UnifiedMessage parseFunctionResponse(Map<?, ?> fr, Map<String, String> pending, String path) {
        String name = (String) fr.get("name");
        String id = (String) fr.get("id");
        if (id == null || id.isBlank()) {
            // Gemini REST 的 functionResponse.id 是可选字段；同名函数并行调用时客户端通常只回传 name，
            // 按调用顺序（FIFO）配对，而不是直接拒绝请求
            List<String> matches = pending.entrySet().stream().filter(e -> Objects.equals(e.getValue(), name))
                    .map(Map.Entry::getKey).toList();
            if (matches.isEmpty()) {
                throw new ProtocolException(ErrorCode.INVALID_REQUEST, "functionResponse does not match a pending call", path);
            }
            id = matches.getFirst();
        }
        if (!pending.containsKey(id) || !Objects.equals(pending.remove(id), name)) {
            throw new ProtocolException(ErrorCode.INVALID_REQUEST, "functionResponse does not match a pending call", path);
        }
        UnifiedMessage msg = new UnifiedMessage();
        msg.setRole("tool");
        msg.setToolName(name);
        msg.setToolCallId(id);
        List<UnifiedPart> parts = new ArrayList<>();
        parts.add(textPart(stringify(fr.get("response"))));
        if (fr.get("parts") instanceof List<?> attachments) {
            for (Object attachment : attachments) {
                if (!(attachment instanceof Map<?, ?> block)) continue;
                UnifiedPart media = new UnifiedPart();
                media.setType("image");
                if (block.get("inlineData") instanceof Map<?, ?> inline) {
                    media.setMimeType((String) inline.get("mimeType"));
                    media.setBase64Data((String) inline.get("data"));
                } else if (block.get("fileData") instanceof Map<?, ?> file) {
                    media.setMimeType((String) file.get("mimeType"));
                    media.setUrl((String) file.get("fileUri"));
                } else {
                    throw new ProtocolException(ErrorCode.INVALID_REQUEST, "unsupported functionResponse part", path);
                }
                parts.add(media);
            }
        }
        msg.setParts(parts);
        if (fr.get("response") instanceof Map<?, ?> response && response.containsKey("error")) {
            msg.setToolResultError(true);
        }
        return msg;
    }

    /** 提取系统指令：systemInstruction.parts[].text */
    @SuppressWarnings("unchecked")
    private String extractSystemInstruction(Object sysInstruction) {
        if (!(sysInstruction instanceof Map<?, ?> map)) return null;
        Map<String, Object> si = toStringMap(map);
        Object partsObj = si.get("parts");
        if (!(partsObj instanceof List<?> parts)) return null;

        StringBuilder sb = new StringBuilder();
        for (Object item : parts) {
            if (item instanceof Map<?, ?> p && p.get("text") instanceof String text) {
                if (!sb.isEmpty()) sb.append("\n");
                sb.append(text);
            }
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    /** 解析 functionDeclarations → UnifiedTool[]，同时解析内置工具 */
    @SuppressWarnings("unchecked")
    private List<UnifiedTool> parseTools(Object toolsObj) {
        if (toolsObj instanceof List<?> groups) {
            return groups.stream().flatMap(group -> parseTools(group).stream()).toList();
        }
        if (!(toolsObj instanceof Map<?, ?> toolsMap)) return List.of();
        Map<String, Object> tools = toStringMap(toolsMap);
        Object declarations = firstNonNull(tools, "functionDeclarations", "function_declarations");

        List<UnifiedTool> result = new ArrayList<>();
        if (declarations instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> raw)) continue;
                Map<String, Object> decl = toStringMap(raw);

                String name = (String) decl.get("name");
                if (name == null || name.isBlank()) continue;

                UnifiedTool t = new UnifiedTool();
                t.setName(name);
                t.setDescription((String) decl.get("description"));
                t.setType("function");
                // Gemini 3 支持 parametersJsonSchema（标准 JSON Schema），与 parameters 二选一
                Object parameters = decl.get("parameters") != null ? decl.get("parameters") : decl.get("parametersJsonSchema");
                if (parameters instanceof Map<?, ?>) {
                    t.setInputSchema((Map<String, Object>) parameters);
                }
                result.add(t);
            }
        }

        // 解析内置工具（googleSearch, codeExecution, retrieval）
        if (tools.get("googleSearch") != null) {
            UnifiedTool searchTool = new UnifiedTool();
            searchTool.setName("google_search");
            searchTool.setType("google_search");
            searchTool.setToolCategory("server_web_search");
            result.add(searchTool);
        }
        if (tools.get("codeExecution") != null) {
            UnifiedTool execTool = new UnifiedTool();
            execTool.setName("code_execution");
            execTool.setType("code_execution");
            execTool.setToolCategory("server_code_execution");
            result.add(execTool);
        }
        if (tools.get("retrieval") != null) {
            UnifiedTool retrievalTool = new UnifiedTool();
            retrievalTool.setName("retrieval");
            retrievalTool.setType("retrieval");
            retrievalTool.setToolCategory("server");
            result.add(retrievalTool);
        }

        return result;
    }

    /** 解析 tool_config → UnifiedToolChoice */
    @SuppressWarnings("unchecked")
    private UnifiedToolChoice parseToolConfig(Object toolConfigObj) {
        if (!(toolConfigObj instanceof Map<?, ?> map)) return null;
        Map<String, Object> config = toStringMap(map);
        Object modeObj = config.getOrDefault("functionCallingConfig", config.get("function_calling_config"));
        if (!(modeObj instanceof Map<?, ?> modeMap)) return null;
        Map<String, Object> fcConfig = toStringMap(modeMap);

        String mode = (String) fcConfig.get("mode");
        if (mode == null) return null;

        UnifiedToolChoice choice = new UnifiedToolChoice();
        if ("AUTO".equalsIgnoreCase(mode) || "VALIDATED".equalsIgnoreCase(mode)) {
            // VALIDATED 仅约束参数按 schema 校验，调用策略与 AUTO 相同
            choice.setType("auto");
        } else if ("NONE".equalsIgnoreCase(mode)) {
            choice.setType("none");
        } else if ("ANY".equalsIgnoreCase(mode)) {
            // ANY 模式下，如果有 allowed_function_names，使用第一个作为 specific
            Object allowed = fcConfig.getOrDefault("allowedFunctionNames", fcConfig.get("allowed_function_names"));
            if (allowed instanceof List<?> names && !names.isEmpty()) {
                choice.setType("specific");
                choice.setToolName((String) names.get(0));
            } else {
                choice.setType("required");
            }
        }
        return choice;
    }

    /** 解析生成配置（兼容 camelCase 与 snake_case） */
    @SuppressWarnings("unchecked")
    private UnifiedGenerationConfig parseGenerationConfig(Map<String, Object> req) {
        UnifiedGenerationConfig config = new UnifiedGenerationConfig();
        config.setTemperature(req.get("temperature") instanceof Number n ? n.doubleValue() : null);
        config.setTopP(firstNonNull(req, "topP", "top_p") instanceof Number n ? n.doubleValue() : null);
        config.setTopK(firstNonNull(req, "topK", "top_k") instanceof Number n ? n.intValue() : null);
        config.setMaxOutputTokens(firstNonNull(req, "maxOutputTokens", "max_output_tokens") instanceof Number n ? n.intValue() : null);

        // stop sequences
        if (firstNonNull(req, "stopSequences", "stop_sequences") instanceof List<?> list) {
            config.setStopSequences(list.stream()
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .toList());
        }

        // thinking 配置（Gemini 3/3.1）
        parseGeminiThinkingConfig(req, config);

        // 响应 MIME 类型（Gemini response_mime_type / responseMimeType）
        if (firstNonNull(req, "responseMimeType", "response_mime_type") instanceof String mime && !mime.isBlank()) {
            UnifiedResponseFormat format = config.getResponseFormat() != null
                    ? config.getResponseFormat() : new UnifiedResponseFormat();
            format.setType("json_object".equals(mime) || "application/json".equals(mime) ? "json_object" : "text");
            config.setResponseFormat(format);
        }

        // 响应 Schema（Gemini response_schema / responseSchema）
        if (firstNonNull(req, "responseSchema", "response_schema") instanceof Map<?, ?> schema) {
            UnifiedResponseFormat format = config.getResponseFormat() != null
                    ? config.getResponseFormat() : new UnifiedResponseFormat();
            // 若显式设置了非 JSON MIME（如 text/plain），不强行覆盖为 json_schema
            if (!"text".equals(format.getType())) {
                format.setType("json_schema");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> s = (Map<String, Object>) schema;
            format.setName((String) s.get("name"));
            format.setSchema(s);
            config.setResponseFormat(format);
        }

        // 候选数量
        config.setN(firstNonNull(req, "candidateCount", "candidate_count") instanceof Number n ? n.intValue() : null);

        return config;
    }

    /**
     * 解析 Gemini thinkingConfig。
     * <p>
     * Gemini REST 规范使用 camelCase（thinkingBudget / includeThoughts / thinkingLevel / thinkingMode），
     * 同时兼容 snake_case 变体。语义上 budget=0 表示显式关闭思考（Gemini 2.5 Flash），-1 表示动态预算。
     * </p>
     */
    private void parseGeminiThinkingConfig(Map<String, Object> req, UnifiedGenerationConfig config) {
        Object configObj = req.getOrDefault("thinkingConfig", req.get("thinking_config"));
        if (configObj instanceof Map<?, ?> tcMap) {
            Map<String, Object> tc = toStringMap(tcMap);
            Integer budget = intOrNull(firstNonNull(tc, "thinkingBudget", "thinking_budget"));
            String level = firstNonNull(tc, "thinkingLevel", "thinking_level", "thinkingMode", "thinking_mode")
                    instanceof String s && !s.isBlank() ? normalizeThinkingMode(s) : null;
            Boolean includeThoughts = firstNonNull(tc, "includeThoughts", "include_thoughts") instanceof Boolean b ? b : null;

            UnifiedReasoningConfig reasoning = new UnifiedReasoningConfig();
            if (budget != null && budget == 0) {
                // 显式关闭：不能因为存在 thinkingConfig 对象就反向开启思考
                reasoning.setEnabled(false);
                config.setReasoning(reasoning);
                return;
            }
            reasoning.setEnabled(true);
            if (budget != null && budget > 0) {
                reasoning.setBudgetTokens(budget);
            }
            if (level != null) {
                reasoning.setEffort(level);
            }
            if (includeThoughts != null) {
                reasoning.setSummary(includeThoughts ? "auto" : null);
            }
            config.setReasoning(reasoning);
            return;
        }
        // Gemini 3.1 thinking_mode 顶层简写
        if (req.get("thinking_mode") instanceof String mode && !mode.isBlank()) {
            UnifiedReasoningConfig reasoning = new UnifiedReasoningConfig();
            reasoning.setEnabled(true);
            reasoning.setEffort(normalizeThinkingMode(mode));
            config.setReasoning(reasoning);
            return;
        }
        // Gemini 3 thinking_level 顶层简写
        if (req.get("thinking_level") instanceof String level && !level.isBlank()) {
            UnifiedReasoningConfig reasoning = new UnifiedReasoningConfig();
            reasoning.setEnabled(true);
            reasoning.setEffort(normalizeThinkingMode(level));
            config.setReasoning(reasoning);
            return;
        }
        // Gemini 旧版 thinking_budget + include_thoughts
        if (req.get("thinkingBudget") instanceof Number n || req.get("thinking_budget") instanceof Number) {
            Object raw = firstNonNull(req, "thinkingBudget", "thinking_budget");
            int budget = ((Number) raw).intValue();
            UnifiedReasoningConfig reasoning = new UnifiedReasoningConfig();
            reasoning.setEnabled(budget != 0);
            if (budget > 0) {
                reasoning.setBudgetTokens(budget);
            }
            config.setReasoning(reasoning);
        }
    }

    /** Gemini 3.1 的 thinkingMode（minimal/thinking）归一到统一的 effort 空间。 */
    private static String normalizeThinkingMode(String value) {
        return switch (value.trim().toLowerCase()) {
            case "minimal" -> "low";
            case "thinking" -> "high";
            default -> value.trim();
        };
    }

    private static Object firstNonNull(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object value = map.get(key);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static Integer intOrNull(Object value) {
        return value instanceof Number n ? n.intValue() : null;
    }

    // ===================== 响应编码辅助方法 =====================

    /** 编码 usageMetadata */
    private Map<String, Object> encodeUsageMetadata(UnifiedUsage usage) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("promptTokenCount", usage.getInputTokens() != null ? usage.getInputTokens() : 0);
        meta.put("candidatesTokenCount", usage.getOutputTokens() != null ? usage.getOutputTokens() : 0);
        meta.put("totalTokenCount", usage.getTotalTokens() != null ? usage.getTotalTokens() : 0);
        if (usage.getCachedInputTokens() != null && usage.getCachedInputTokens() > 0) {
            meta.put("cachedContentTokenCount", usage.getCachedInputTokens());
        }
        if (usage.getReasoningTokens() != null && usage.getReasoningTokens() > 0) {
            meta.put("thoughtsTokenCount", usage.getReasoningTokens());
        }
        return meta;
    }

    /**
     * Unified finishReason → Gemini finishReason 映射。
     * <p>
     * 函数调用由 functionCall part 表示，正常结束的候选使用 STOP，
     * content_filter 映射为 SAFETY，error 映射为 OTHER。
     * 未知值兜底为 OTHER（比 STOP 更准确表达"非正常结束"）。
     * </p>
     */
    private String mapFinishReason(String finishReason) {
        if (finishReason == null) return "STOP";
        return switch (finishReason) {
            case "stop" -> "STOP";
            case "length", "model_context_window_exceeded" -> "MAX_TOKENS";
            case "tool_calls" -> "STOP";
            case "content_filter" -> "SAFETY";
            case "error" -> "OTHER";
            // Anthropic/OpenAI 原生 stop_reason 若已透传到 Unified，按语义归一
            case "end_turn" -> "STOP";
            case "stop_sequence", "pause_turn" -> "STOP";
            case "tool_use" -> "STOP";
            case "max_tokens" -> "MAX_TOKENS";
            case "refusal", "refusal_stop" -> "SAFETY";
            default -> "OTHER";
        };
    }

    /** Gemini role → 统一 role 映射 */
    private String mapRoleFromGemini(String geminiRole) {
        if (geminiRole == null) return "user";
        return switch (geminiRole.toLowerCase()) {
            case "model" -> "assistant";
            case "function" -> "tool";
            default -> geminiRole.toLowerCase();
        };
    }

    /** 将错误类型映射为 HTTP 状态码（Integer） */
    private Integer mapHttpStatus(String errorType) {
        if (errorType == null) return 500;
        return switch (errorType) {
            case "INVALID_ARGUMENT" -> 400;
            case "UNAUTHENTICATED" -> 401;
            case "PERMISSION_DENIED" -> 403;
            case "RESOURCE_EXHAUSTED" -> 429;
            case "NOT_FOUND" -> 404;
            case "INTERNAL" -> 500;
            default -> 500;
        };
    }
}
