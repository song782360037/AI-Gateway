package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.error.ProtocolException;
import com.code.aigateway.sdk.model.*;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * OpenAI Chat Completions 请求解析器
 * <p>
 * 从 OpenAI Chat Completions API 格式的 Map 解析为统一请求模型。
 * </p>
 */
class OpenAiChatRequestParser {

    private static final Set<String> STRING_TOOL_CHOICES = Set.of("auto", "none", "required");
    private static final Set<String> RESPONSE_FORMAT_TYPES = Set.of("text", "json_object", "json_schema");

    /** generationConfig.metadata 键：客户端声明最大输出 token 时使用的参数名。 */
    private static final String MAX_TOKENS_PARAM_KEY = UnifiedGenerationConfig.MAX_TOKENS_PARAM_KEY;

    private final ObjectMapper objectMapper;

    OpenAiChatRequestParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 将 OpenAI Chat Completions 格式的原始请求解析为统一请求模型
     */
    @SuppressWarnings("unchecked")
    UnifiedRequest parse(Object rawRequest) {
        Objects.requireNonNull(rawRequest, "rawRequest must not be null");
        Map<String, Object> req = ProtocolUtils.toMap(objectMapper, rawRequest, "rawRequest");

        UnifiedRequest unified = new UnifiedRequest();
        unified.setRequestProtocol("openai-chat");
        unified.setResponseProtocol("openai-chat");
        unified.setModel(ProtocolUtils.requireString(req, "model", "model is required"));
        unified.setStream(Boolean.TRUE.equals(req.get("stream")));
        // 拷贝而非引用：路由层会向 unified.metadata 写入网关内部对象，不能污染客户端原始 metadata（同协议回放时会上行）
        if (req.get("metadata") instanceof Map<?, ?> metadata) {
            unified.setMetadata(ProtocolUtils.toStringMap(metadata));
        }

        // stream_options 存入 metadata（不做深层解析）
        if (req.get("stream_options") instanceof Map<?, ?> streamOpts) {
            Object includeUsage = streamOpts.get("include_usage");
            if (includeUsage != null && !(includeUsage instanceof Boolean)) {
                throw new ProtocolException(ErrorCode.INVALID_REQUEST, "include_usage must be a boolean", "stream_options.include_usage");
            }
            unified.setIncludeStreamUsage(Boolean.TRUE.equals(includeUsage));
            unified.setMetadata(unified.getMetadata() == null ? new java.util.LinkedHashMap<>()
                    : new java.util.LinkedHashMap<>(unified.getMetadata()));
            unified.getMetadata().put("stream_options", streamOpts);
        }
        unified.setGenerationConfig(parseGenerationConfig(req));
        unified.setResponseFormat(parseResponseFormat(req.get("response_format")));

        // 解析消息
        List<Map<String, Object>> messages = ProtocolUtils.requireList(req, "messages", "messages is required");
        ParsedMessages parsed = parseMessages(messages);
        unified.setSystemPrompt(parsed.systemPrompt);
        unified.setMessages(parsed.messages);

        // 解析工具
        List<UnifiedTool> tools = parseTools(req.get("tools"));
        unified.setTools(tools);
        unified.setToolChoice(normalizeToolChoice(parseToolChoice(req.get("tool_choice")), tools));

        return unified;
    }

    // ===================== 消息解析 =====================

    @SuppressWarnings("unchecked")
    private ParsedMessages parseMessages(List<Map<String, Object>> messages) {
        List<UnifiedMessage> result = new ArrayList<>();
        List<String> systemPrompts = new ArrayList<>();

        for (int i = 0; i < messages.size(); i++) {
            Map<String, Object> msg = messages.get(i);
            String role = (String) msg.get("role");
            String paramPath = "messages[" + i + "]";

            UnifiedMessage unified = new UnifiedMessage();
            unified.setRole(role);
            unified.setToolCallId((String) msg.get("tool_call_id"));
            unified.setParts(parseContent(msg.get("content"), paramPath + ".content"));
            if (result.isEmpty() && "system".equals(role) && !unified.getParts().isEmpty()
                    && unified.getParts().stream().allMatch(part -> "text".equals(part.getType()))) {
                systemPrompts.add(unified.getParts().stream().map(UnifiedPart::getText).filter(Objects::nonNull)
                        .collect(java.util.stream.Collectors.joining("")));
                continue;
            }
            if ("assistant".equals(role) && msg.get("reasoning_content") instanceof String reasoning) {
                List<UnifiedPart> parts = new ArrayList<>(unified.getParts());
                UnifiedPart thinking = new UnifiedPart();
                thinking.setType("thinking");
                thinking.setText(reasoning);
                parts.add(0, thinking);
                unified.setParts(parts);
            }
            unified.setToolCalls(parseMessageToolCalls(msg.get("tool_calls"), paramPath + ".tool_calls"));
            result.add(unified);
        }

        return new ParsedMessages(
                systemPrompts.isEmpty() ? null : String.join("\n\n", systemPrompts),
                result
        );
    }

    @SuppressWarnings("unchecked")
    private List<UnifiedPart> parseContent(Object content, String paramPath) {
        if (content == null) return List.of();
        if (content instanceof String str) {
            return List.of(ProtocolUtils.textPart(str));
        }
        if (content instanceof List<?> list) {
            List<UnifiedPart> parts = new ArrayList<>();
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i) instanceof Map<?, ?> map) {
                    parts.add(parseContentPart(ProtocolUtils.toStringMap(map), paramPath + "[" + i + "]"));
                }
            }
            return parts;
        }
        return List.of();
    }

    private UnifiedPart parseContentPart(Map<String, Object> map, String paramPath) {
        String type = (String) map.get("type");
        if ("text".equals(type)) {
            return ProtocolUtils.textPart((String) map.get("text"));
        }
        if ("image_url".equals(type) && map.get("image_url") instanceof Map<?, ?> imageUrl) {
            String url = (String) imageUrl.get("url");
            UnifiedPart part = ProtocolUtils.parseDataUri(url);
            if (imageUrl.get("detail") instanceof String detail) {
                part.setAttributes(Map.of("detail", detail));
            }
            return part;
        }
        if ("file".equals(type) && map.get("file") instanceof Map<?, ?> fileMap) {
            UnifiedPart part = new UnifiedPart();
            part.setType(UnifiedPart.TYPE_FILE);
            if (fileMap.get("filename") instanceof String fn) part.setFileName(fn);
            if (fileMap.get("file_id") instanceof String fid) part.setFileUri(fid);
            if (fileMap.get("file_data") instanceof String fileData) {
                UnifiedPart parsed = ProtocolUtils.parseDataUri(fileData);
                if (parsed.getBase64Data() != null) {
                    part.setBase64Data(parsed.getBase64Data());
                    part.setFileMimeType(parsed.getMimeType());
                    part.setMimeType(parsed.getMimeType());
                } else {
                    part.setBase64Data(fileData);
                }
            }
            return part;
        }
        if ("input_audio".equals(type) && map.get("input_audio") instanceof Map<?, ?> audioMap) {
            UnifiedPart part = new UnifiedPart();
            part.setType(UnifiedPart.TYPE_FILE);
            String format = audioMap.get("format") instanceof String f && !f.isBlank() ? f : "wav";
            String mime = "audio/" + format;
            part.setFileMimeType(mime);
            part.setMimeType(mime);
            if (audioMap.get("data") instanceof String data) part.setBase64Data(data);
            return part;
        }
        return ProtocolUtils.textPart("");
    }

    @SuppressWarnings("unchecked")
    private List<UnifiedToolCall> parseMessageToolCalls(Object toolCallsObj, String paramPath) {
        if (!(toolCallsObj instanceof List<?> list)) return null;
        List<UnifiedToolCall> result = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            if (!(list.get(i) instanceof Map<?, ?> raw)) {
                throw new ProtocolException(ErrorCode.INVALID_REQUEST, "Invalid tool call at " + paramPath + "[" + i + "]", paramPath + "[" + i + "]");
            }
            Map<String, Object> tc = ProtocolUtils.toStringMap(raw);
            Map<String, Object> function = tc.get("function") instanceof Map<?, ?> m ? ProtocolUtils.toStringMap(m) : null;
            if (function == null) {
                String field = paramPath + "[" + i + "].function";
                throw new ProtocolException(ErrorCode.INVALID_REQUEST, field + " is required", field);
            }

            UnifiedToolCall call = new UnifiedToolCall();
            call.setId((String) tc.get("id"));
            call.setType((String) tc.get("type"));
            call.setToolName((String) function.get("name"));
            call.setArgumentsJson(ToolArguments.text(objectMapper, function.get("arguments"), ErrorCode.INVALID_REQUEST,
                    paramPath + "[" + i + "].function.arguments"));
            result.add(call);
        }
        return result.isEmpty() ? null : result;
    }

    // ===================== 工具解析 =====================

    @SuppressWarnings("unchecked")
    private List<UnifiedTool> parseTools(Object toolsObj) {
        if (!(toolsObj instanceof List<?> list)) return List.of();
        List<UnifiedTool> result = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> raw)) continue;
            Map<String, Object> tool = ProtocolUtils.toStringMap(raw);
            Map<String, Object> function = tool.get("function") instanceof Map<?, ?> m ? ProtocolUtils.toStringMap(m) : null;
            if (function == null) continue;

            String name = (String) function.get("name");
            if (name == null || name.isBlank()) continue;

            UnifiedTool t = new UnifiedTool();
            t.setName(name);
            t.setDescription((String) function.get("description"));
            t.setType((String) tool.get("type"));
            t.setStrict((Boolean) function.get("strict"));
            t.setInputSchema((Map<String, Object>) function.get("parameters"));
            result.add(t);
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private UnifiedToolChoice parseToolChoice(Object obj) {
        if (obj == null) return null;
        if (obj instanceof String str) {
            if (!STRING_TOOL_CHOICES.contains(str)) {
                throw new ProtocolException(ErrorCode.INVALID_REQUEST, "tool_choice must be one of auto, none, required", "tool_choice");
            }
            UnifiedToolChoice choice = new UnifiedToolChoice();
            choice.setType(str);
            return choice;
        }
        if (obj instanceof Map<?, ?> map) {
            Map<String, Object> m = (Map<String, Object>) map;
            if (!"function".equals(m.get("type"))) return null;
            if (m.get("function") instanceof Map<?, ?> func) {
                String name = (String) ((Map<String, Object>) func).get("name");
                UnifiedToolChoice choice = new UnifiedToolChoice();
                choice.setType("specific");
                choice.setToolName(name);
                return choice;
            }
        }
        return null;
    }

    private UnifiedToolChoice normalizeToolChoice(UnifiedToolChoice choice, List<UnifiedTool> tools) {
        if (choice == null || !"specific".equals(choice.getType())) return choice;
        if (choice.getToolName() == null || choice.getToolName().isBlank()) {
            throw new ProtocolException(ErrorCode.INVALID_REQUEST, "tool_choice.function.name is required", "tool_choice.function.name");
        }
        if (tools == null || tools.isEmpty()) {
            throw new ProtocolException(ErrorCode.INVALID_REQUEST, "tool_choice requires non-empty tools", "tool_choice");
        }
        boolean exists = tools.stream().map(UnifiedTool::getName).anyMatch(choice.getToolName()::equals);
        if (!exists) {
            throw new ProtocolException(ErrorCode.INVALID_REQUEST, "tool_choice name must match one of tools", "tool_choice.function.name");
        }
        return choice;
    }

    // ===================== 配置解析 =====================

    private UnifiedGenerationConfig parseGenerationConfig(Map<String, Object> req) {
        UnifiedGenerationConfig config = new UnifiedGenerationConfig();
        config.setTemperature(req.get("temperature") instanceof Number n ? n.doubleValue() : null);
        config.setTopP(req.get("top_p") instanceof Number n ? n.doubleValue() : null);
        // 优先使用 max_completion_tokens，并记住客户端使用的字段名，出站时沿用同名参数
        //（o 系列 / GPT-5 拒绝 max_tokens，而部分第三方兼容上游只认识 max_tokens）
        Object maxTokens = req.get("max_completion_tokens");
        boolean completionKey = maxTokens instanceof Number;
        if (!completionKey) {
            maxTokens = req.get("max_tokens");
        }
        config.setMaxOutputTokens(maxTokens instanceof Number n ? n.intValue() : null);
        if (maxTokens instanceof Number) {
            config.setMetadata(new java.util.LinkedHashMap<>());
            config.getMetadata().put(MAX_TOKENS_PARAM_KEY, completionKey ? "max_completion_tokens" : "max_tokens");
        }

        // reasoning_effort（OpenAI Chat Completions 原生格式）
        String reasoningEffort = (String) req.get("reasoning_effort");
        if (reasoningEffort != null && !reasoningEffort.isBlank()) {
            UnifiedReasoningConfig reasoning = new UnifiedReasoningConfig();
            reasoning.setEnabled(!"none".equalsIgnoreCase(reasoningEffort));
            if (!"none".equalsIgnoreCase(reasoningEffort)) {
                reasoning.setEffort(reasoningEffort);
            }
            config.setReasoning(reasoning);
        }

        // reasoning 对象格式（Responses 的 reasoning 透传或兼容格式）
        if (req.get("reasoning") instanceof Map<?, ?> reasoningMap) {
            parseReasoningObject(toStrMap(reasoningMap), config);
        }

        // thinking 对象格式（DeepSeek / 智谱 / Kimi）
        if (req.get("thinking") instanceof Map<?, ?> thinking) {
            parseThinkingObject(toStrMap(thinking), config);
        }

        // enable_thinking 布尔（Qwen / MiMo）
        if (req.get("enable_thinking") instanceof Boolean b) {
            if (config.getReasoning() == null) {
                UnifiedReasoningConfig reasoning = new UnifiedReasoningConfig();
                reasoning.setEnabled(b);
                config.setReasoning(reasoning);
            } else {
                config.getReasoning().setEnabled(b);
            }
        }

        // 频率/存在惩罚（OpenAI frequency_penalty / presence_penalty）
        config.setFrequencyPenalty(req.get("frequency_penalty") instanceof Number n ? n.doubleValue() : null);
        config.setPresencePenalty(req.get("presence_penalty") instanceof Number n ? n.doubleValue() : null);

        // 随机种子（OpenAI seed）
        config.setSeed(req.get("seed") instanceof Number n ? n.intValue() : null);

        // 用户标识（OpenAI user）
        if (req.get("user") instanceof String u && !u.isBlank()) {
            config.setUser(u);
        }

        // 候选数量（OpenAI n）
        config.setN(req.get("n") instanceof Number n ? n.intValue() : null);

        // logprobs（OpenAI logprobs / top_logprobs）
        config.setLogprobs(req.get("logprobs") instanceof Boolean b ? b : null);
        config.setTopLogprobs(req.get("top_logprobs") instanceof Number n ? n.intValue() : null);

        // stop sequences
        if (req.get("stop") instanceof String s) {
            config.setStopSequences(List.of(s));
        } else if (req.get("stop") instanceof List<?> list) {
            config.setStopSequences(list.stream().filter(String.class::isInstance).map(String.class::cast).toList());
        }

        config.setParallelToolCalls(req.get("parallel_tool_calls") instanceof Boolean b ? b : null);
        return config;
    }

    @SuppressWarnings("unchecked")
    private UnifiedResponseFormat parseResponseFormat(Object obj) {
        if (!(obj instanceof Map<?, ?> map)) return null;
        Map<String, Object> m = (Map<String, Object>) map;
        String type = (String) m.get("type");
        if (type == null || !RESPONSE_FORMAT_TYPES.contains(type)) return null;

        UnifiedResponseFormat format = new UnifiedResponseFormat();
        format.setType(type);
        if ("json_schema".equals(type) && m.get("json_schema") instanceof Map<?, ?> schema) {
            Map<String, Object> s = (Map<String, Object>) schema;
            format.setName((String) s.get("name"));
            format.setDescription((String) s.get("description"));
            format.setStrict((Boolean) s.get("strict"));
            format.setSchema((Map<String, Object>) s.get("schema"));
        }
        return format;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> toStrMap(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }

    /**
     * 解析 reasoning 对象格式 {effort, summary}，与已有配置合并而非覆盖。
     * <p>
     * 优先级说明：当 reasoning_effort 和 reasoning 对象同时存在时，
     * reasoning 对象中的 effort 字段会覆盖 reasoning_effort 已设置的值，
     * summary 字段则追加（reasoning_effort 无法指定 summary）。
     * 这种策略确保 reasoning 对象的更细粒度配置优先生效。
     * </p>
     */
    private void parseReasoningObject(Map<String, Object> reasoningMap, UnifiedGenerationConfig config) {
        String effort = (String) reasoningMap.get("effort");
        String summary = (String) reasoningMap.get("summary");
        if (effort == null && summary == null) {
            return;
        }
        // 检测与 reasoning_effort 的冲突：两者同时存在时 reason 对象优先生效
        boolean isNone = effort != null && "none".equalsIgnoreCase(effort);
        // 复用已有配置（来自 reasoning_effort），避免静默覆盖
        UnifiedReasoningConfig reasoning = config.getReasoning() != null
                ? config.getReasoning() : new UnifiedReasoningConfig();
        if (effort != null) {
            reasoning.setEnabled(!isNone);
            if (!isNone) {
                reasoning.setEffort(effort);
            }
        }
        if (summary != null) {
            reasoning.setSummary(summary);
        }
        config.setReasoning(reasoning);
    }

    /** 解析 thinking 对象格式 {type: "enabled"/"disabled"}（DeepSeek / 智谱 / Kimi） */
    private void parseThinkingObject(Map<String, Object> thinkingMap, UnifiedGenerationConfig config) {
        String type = (String) thinkingMap.get("type");
        if (type == null) {
            return;
        }
        boolean enabled = "enabled".equalsIgnoreCase(type);
        if (config.getReasoning() == null) {
            UnifiedReasoningConfig reasoning = new UnifiedReasoningConfig();
            reasoning.setEnabled(enabled);
            config.setReasoning(reasoning);
        } else {
            config.getReasoning().setEnabled(enabled);
        }
    }

    private record ParsedMessages(String systemPrompt, List<UnifiedMessage> messages) {}
}
