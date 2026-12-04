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
import java.util.Set;

/**
 * Anthropic 请求解析器
 * <p>
 * 从 Anthropic Messages API 格式的 Map 解析为统一请求模型。
 * 包含消息、工具定义、生成配置、系统提示词等解析逻辑。
 * </p>
 */
class AnthropicRequestParser {

    /** Anthropic 允许的字符串 tool_choice 值（none 表示本轮不调用任何工具） */
    private static final Set<String> STRING_TOOL_CHOICES = Set.of("auto", "any", "none");

    private final ObjectMapper objectMapper;

    AnthropicRequestParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 将 Anthropic 格式的原始请求解析为统一请求模型
     */
    @SuppressWarnings("unchecked")
    UnifiedRequest parse(Object rawRequest) {
        Objects.requireNonNull(rawRequest, "rawRequest must not be null");
        Map<String, Object> req = ProtocolUtils.toMap(objectMapper, rawRequest, "rawRequest");
        if (req.get("container") != null) {
            throw new ProtocolException(ErrorCode.CAPABILITY_NOT_SUPPORTED,
                    "This gateway cannot bind the execution container to its original upstream account", "container");
        }

        UnifiedRequest unified = new UnifiedRequest();
        unified.setRequestProtocol("anthropic");
        unified.setResponseProtocol("anthropic");
        unified.setModel(ProtocolUtils.requireString(req, "model", "model is required"));
        unified.setStream(Boolean.TRUE.equals(req.get("stream")));
        // 拷贝而非引用：路由层会向 unified.metadata 写入网关内部对象，不能污染客户端原始 metadata（同协议回放时会上行）
        if (req.get("metadata") instanceof Map<?, ?> metadata) {
            unified.setMetadata(ProtocolUtils.toStringMap(metadata));
        }
        unified.setSystemPrompt(extractSystemPrompt(req.get("system")));

        // 生成配置
        unified.setGenerationConfig(parseGenerationConfig(req));

        // 解析消息（含 tool_use / tool_result 块处理）
        List<Map<String, Object>> messages = ProtocolUtils.requireList(req, "messages", "messages is required");
        unified.setMessages(parseMessages(messages));

        // 解析工具定义和工具选择
        unified.setTools(parseTools(req.get("tools")));
        unified.setToolChoice(parseToolChoice(req.get("tool_choice")));
        // 缓存断点只交给原协议；其他上游读取统一的工具和完整提示内容。
        Map<String, Object> nativeFields = new LinkedHashMap<>();
        if (req.get("cache_control") instanceof Map<?, ?> control) {
            nativeFields.put("cache_control", control);
        }
        if (req.get("tools") instanceof List<?> tools) {
            nativeFields.put("tools", tools);
        }
        if (unified.anthropicServerToolParam() != null) nativeFields.put("messages", messages);
        unified.setNativeHistory(nativeFields);

        // 解析 output_config：format（JSON Schema 输出）与 effort（推理强度，位于请求顶层而非 thinking 内部）
        if (req.get("output_config") instanceof Map<?, ?> outputConfig) {
            Map<String, Object> oc = toStringMap(outputConfig);
            if (oc.get("format") instanceof Map<?, ?> formatMap) {
                Map<String, Object> fmt = toStringMap(formatMap);
                if ("json_schema".equals(fmt.get("type"))) {
                    if (fmt.get("schema") instanceof Map<?, ?> directSchema) {
                        // Anthropic 官方扁平结构：{type:"json_schema", schema:{...}}
                        UnifiedResponseFormat responseFormat = new UnifiedResponseFormat();
                        responseFormat.setType("json_schema");
                        responseFormat.setName((String) fmt.get("name"));
                        responseFormat.setDescription((String) fmt.get("description"));
                        responseFormat.setSchema((Map<String, Object>) directSchema);
                        responseFormat.setStrict((Boolean) fmt.get("strict"));
                        unified.setResponseFormat(responseFormat);
                    } else if (fmt.get("json_schema") instanceof Map<?, ?> js) {
                        // 兼容 OpenAI 风格嵌套结构：{type:"json_schema", json_schema:{name, strict, schema}}
                        Map<String, Object> jsMap = toStringMap(js);
                        UnifiedResponseFormat responseFormat = new UnifiedResponseFormat();
                        responseFormat.setType("json_schema");
                        responseFormat.setName((String) jsMap.get("name"));
                        responseFormat.setDescription((String) jsMap.get("description"));
                        responseFormat.setSchema((Map<String, Object>) jsMap.get("schema"));
                        responseFormat.setStrict((Boolean) jsMap.get("strict"));
                        unified.setResponseFormat(responseFormat);
                    }
                }
            }
            if (oc.get("effort") instanceof String effort && !effort.isBlank()) {
                applyTopLevelEffort(unified.getGenerationConfig(), effort);
            }
        }

        return unified;
    }

    // ===================== 消息解析 =====================

    /** 解析消息列表（含 tool_use / tool_result 块处理） */
    @SuppressWarnings("unchecked")
    private List<UnifiedMessage> parseMessages(List<Map<String, Object>> messages) {
        List<UnifiedMessage> result = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            Map<String, Object> msg = messages.get(i);
            String role = (String) msg.get("role");
            String paramPath = "messages[" + i + "]";

            if ("assistant".equals(role)) {
                parseAssistantMessage(msg, result, paramPath);
            } else if ("user".equals(role)) {
                parseUserMessage(msg, result, paramPath);
            }
            // 跳过未知角色
        }
        return result;
    }

    /** 解析 assistant 消息：提取 text、thinking 和 tool_use 内容块 */
    @SuppressWarnings("unchecked")
    private void parseAssistantMessage(Map<String, Object> msg, List<UnifiedMessage> result, String paramPath) {
        List<Map<String, Object>> blocks = parseContentBlocks(msg.get("content"), paramPath);

        List<UnifiedToolCall> toolCalls = new ArrayList<>();
        List<UnifiedPart> parts = new ArrayList<>();

        for (int blockIndex = 0; blockIndex < blocks.size(); blockIndex++) {
            Map<String, Object> block = blocks.get(blockIndex);
            String type = (String) block.get("type");
            if ("server_tool_use".equals(type) || type != null && type.endsWith("_tool_result")
                    || "text".equals(type) && block.get("citations") instanceof List<?> citations
                    && citations.stream().anyMatch(c -> c instanceof Map<?, ?> entry
                    && "web_search_result_location".equals(entry.get("type")))) {
                UnifiedPart part = new UnifiedPart();
                part.setType("anthropic_server_history");
                part.setAttributes(block);
                parts.add(part);
            } else if ("text".equals(type)) {
                if (block.get("text") instanceof String text) {
                    UnifiedPart part = ProtocolUtils.textPart(text);
                    attachCacheControl(block, part);
                    parts.add(part);
                }
            } else if ("thinking".equals(type) || "redacted_thinking".equals(type)) {
                // thinking 内容块，优先取 thinking 字段，其次取 text 字段
                UnifiedPart part = new UnifiedPart();
                part.setType("thinking");
                part.setText(block.get("thinking") instanceof String thinking ? thinking : (String) block.get("text"));
                // 保留 signature 和原始类型信息
                if (block.containsKey("signature") || "redacted_thinking".equals(type)) {
                    Map<String, Object> attributes = new LinkedHashMap<>();
                    if (block.containsKey("signature")) attributes.put("signature", block.get("signature"));
                    if (block.containsKey("data")) attributes.put("data", block.get("data"));
                    attributes.put("anthropic_type", type);
                    part.setAttributes(attributes);
                }
                attachCacheControl(block, part);
                parts.add(part);
            } else if ("tool_use".equals(type)) {
                UnifiedToolCall toolCall = new UnifiedToolCall();
                toolCall.setId((String) block.get("id"));
                toolCall.setType("function");
                toolCall.setToolName((String) block.get("name"));
                // input 是 Object，序列化为 JSON string
                toolCall.setArgumentsJson(ToolArguments.object(objectMapper, block.get("input"), ErrorCode.INVALID_REQUEST,
                        paramPath + ".content[" + blockIndex + "].input"));
                toolCalls.add(toolCall);
            }
        }

        // 将 parts 和 toolCalls 放在同一条 assistant 消息中
        // DeepSeek 等 Provider 校验 tool_use 所在消息必须同时包含 thinking 块，
        // 拆分成两条消息会导致 tool_use-only 消息缺失 thinking 而返回 400
        if (!parts.isEmpty() || !toolCalls.isEmpty()) {
            UnifiedMessage assistantMsg = new UnifiedMessage();
            assistantMsg.setRole("assistant");
            assistantMsg.setParts(parts);
            if (!toolCalls.isEmpty()) {
                assistantMsg.setToolCalls(toolCalls);
            }
            result.add(assistantMsg);
        }
    }

    /** 解析 user 消息：提取 text、image 和 tool_result 内容块 */
    @SuppressWarnings("unchecked")
    private void parseUserMessage(Map<String, Object> msg, List<UnifiedMessage> result, String paramPath) {
        List<Map<String, Object>> blocks = parseContentBlocks(msg.get("content"), paramPath);

        List<UnifiedMessage> toolResults = new ArrayList<>();
        List<UnifiedPart> parts = new ArrayList<>();

        for (Map<String, Object> block : blocks) {
            String type = (String) block.get("type");
            if ("text".equals(type)) {
                if (block.get("text") instanceof String text) {
                    UnifiedPart part = ProtocolUtils.textPart(text);
                    attachCacheControl(block, part);
                    parts.add(part);
                }
            } else if ("image".equals(type)) {
                // Anthropic 图片格式：{type:"image", source:{type:"base64"|"url", ...}}
                UnifiedPart part = parseAnthropicImage(block);
                attachCacheControl(block, part);
                parts.add(part);
            } else if ("document".equals(type)) {
                // Anthropic 文档格式（PDF / 纯文本）：{type:"document", source:{type:"base64"|"url"|"text", ...}}
                UnifiedPart part = parseAnthropicDocument(block);
                if (part != null) {
                    attachCacheControl(block, part);
                    parts.add(part);
                }
            } else if ("tool_result".equals(type)) {
                UnifiedMessage toolMsg = new UnifiedMessage();
                toolMsg.setRole("tool");
                toolMsg.setToolCallId((String) block.get("tool_use_id"));
                if (block.get("is_error") instanceof Boolean error) toolMsg.setToolResultError(error);
                toolMsg.setParts(parseToolResultParts(block.get("content"), paramPath));
                toolResults.add(toolMsg);
            }
        }

        // A tool result must immediately follow the assistant's tool call.
        result.addAll(toolResults);
        if (!parts.isEmpty()) {
            UnifiedMessage textMsg = new UnifiedMessage();
            textMsg.setRole("user");
            textMsg.setParts(parts);
            result.add(textMsg);
        }

    }

    /** Preserve the ordered text and image blocks returned by a tool. */
    private List<UnifiedPart> parseToolResultParts(Object content, String paramPath) {
        List<UnifiedPart> parts = new ArrayList<>();
        for (Map<String, Object> block : parseContentBlocks(content, paramPath)) {
            UnifiedPart part;
            if ("text".equals(block.get("type")) && block.get("text") instanceof String text) {
                part = ProtocolUtils.textPart(text);
            } else if ("image".equals(block.get("type"))) {
                part = parseAnthropicImage(block);
            } else {
                throw new ProtocolException(ErrorCode.CAPABILITY_NOT_SUPPORTED, "Unsupported tool_result content block", paramPath + ".content");
            }
            attachCacheControl(block, part);
            parts.add(part);
        }
        return parts;
    }

    // ===================== 内容块与字段解析 =====================

    /** 解析内容块列表 */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseContentBlocks(Object content, String paramPath) {
        if (content == null) {
            return List.of();
        }
        // 字符串 content 视为单个 text 块
        if (content instanceof String str) {
            Map<String, Object> block = new LinkedHashMap<>();
            block.put("type", "text");
            block.put("text", str);
            return List.of(block);
        }
        // 数组格式
        if (content instanceof List<?> list) {
            List<Map<String, Object>> blocks = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    blocks.add(ProtocolUtils.toStringMap(map));
                }
            }
            return blocks;
        }
        return List.of();
    }

    /**
     * 将 block 中的 cache_control 附加到 Part 的 attributes 中。
     * <p>cache_control 不做深层解析，作为原始 Map 存储。</p>
     */
    @SuppressWarnings("unchecked")
    private void attachCacheControl(Map<String, Object> block, UnifiedPart part) {
        if (block.get("cache_control") instanceof Map<?, ?> cc) {
            if (part.getAttributes() == null) {
                part.setAttributes(new LinkedHashMap<>());
            }
            part.getAttributes().put("cache_control", (Map<String, Object>) cc);
        }
    }

    /** 解析 Anthropic 图片内容块 */
    @SuppressWarnings("unchecked")
    private UnifiedPart parseAnthropicImage(Map<String, Object> block) {
        UnifiedPart part = new UnifiedPart();
        part.setType("image");

        Object sourceObj = block.get("source");
        if (!(sourceObj instanceof Map<?, ?> source)) {
            return part;
        }

        String sourceType = (String) source.get("type");
        if ("base64".equals(sourceType)) {
            if (source.get("media_type") instanceof String mediaType) {
                part.setMimeType(mediaType);
            }
            if (source.get("data") instanceof String data) {
                part.setBase64Data(data);
            }
        } else if ("url".equals(sourceType)) {
            if (source.get("url") instanceof String url) {
                part.setUrl(url);
            }
        }
        return part;
    }

    /** 解析 Anthropic document 内容块（PDF/文本）为统一 file/text part */
    private UnifiedPart parseAnthropicDocument(Map<String, Object> block) {
        Object sourceObj = block.get("source");
        if (!(sourceObj instanceof Map<?, ?> source)) {
            return null;
        }
        String sourceType = (String) source.get("type");
        if ("text".equals(sourceType) && source.get("data") instanceof String text) {
            return ProtocolUtils.textPart(text);
        }
        UnifiedPart part = new UnifiedPart();
        part.setType(UnifiedPart.TYPE_FILE);
        if (block.get("title") instanceof String title) {
            part.setFileName(title);
        }
        if ("base64".equals(sourceType)) {
            if (source.get("media_type") instanceof String mediaType) {
                part.setFileMimeType(mediaType);
                part.setMimeType(mediaType);
            }
            if (source.get("data") instanceof String data) {
                part.setBase64Data(data);
            }
        } else if ("url".equals(sourceType)) {
            if (source.get("url") instanceof String url) {
                part.setFileUri(url);
                part.setUrl(url);
            }
            if (source.get("media_type") instanceof String mediaType) {
                part.setFileMimeType(mediaType);
                part.setMimeType(mediaType);
            }
        }
        return part;
    }

    /** 从 system 字段提取系统提示词（支持字符串和数组两种格式） */
    @SuppressWarnings("unchecked")
    private String extractSystemPrompt(Object system) {
        if (system == null) {
            return null;
        }
        // 字符串格式
        if (system instanceof String s && !s.isBlank()) {
            return s;
        }
        // 数组格式：[{"type":"text","text":"..."}]
        if (system instanceof List<?> list) {
            StringBuilder sb = new StringBuilder();
            for (Object item : list) {
                if (item instanceof Map<?, ?> map
                        && "text".equals(map.get("type"))
                        && map.get("text") instanceof String text) {
                    if (!sb.isEmpty()) {
                        sb.append("\n");
                    }
                    sb.append(text);
                }
            }
            return sb.isEmpty() ? null : sb.toString();
        }
        return null;
    }

    // ===================== 工具定义解析 =====================

    /** 解析工具定义（Anthropic 使用 input_schema） */
    @SuppressWarnings("unchecked")
    private List<UnifiedTool> parseTools(Object toolsObj) {
        if (!(toolsObj instanceof List<?> list)) return List.of();
        List<UnifiedTool> result = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> raw)) continue;
            Map<String, Object> tool = ProtocolUtils.toStringMap(raw);

            String name = (String) tool.get("name");
            if (name == null || name.isBlank()) continue;

            UnifiedTool t = new UnifiedTool();
            t.setName(name);
            t.setDescription((String) tool.get("description"));
            t.setType("function");
            // Anthropic 使用 input_schema（而非 OpenAI 的 parameters）
            t.setInputSchema((Map<String, Object>) tool.get("input_schema"));

            // 工具扩展属性
            t.setStrict((Boolean) tool.get("strict"));
            if (tool.get("allowed_callers") instanceof List<?> allowed) {
                t.setAllowedCallers(allowed.stream().map(Object::toString).toList());
            }
            t.setDeferLoading(tool.get("defer_loading") instanceof Boolean b ? b : null);

            // 识别内置工具：Anthropic 使用带版本号的 type（如 web_search_20250305 / code_execution_20250522）
            String toolType = (String) tool.get("type");
            if (toolType != null && toolType.startsWith("web_search_")) {
                t.setToolCategory("server_web_search");
            } else if (toolType != null && toolType.startsWith("code_execution_")) {
                t.setToolCategory("server_code_execution");
            } else if (toolType != null && !"custom".equals(toolType)) {
                // Preserve the native declaration, including options newer than the gateway.
                t.setToolCategory("anthropic_native");
            } else {
                t.setToolCategory("custom");
            }

            result.add(t);
        }
        return result;
    }

    /** 解析工具选择（auto/any/none/object 格式，含 disable_parallel_tool_use；any 归一为统一语义 required） */
    private UnifiedToolChoice parseToolChoice(Object toolChoiceObj) {
        if (toolChoiceObj == null) return null;

        UnifiedToolChoice choice = new UnifiedToolChoice();
        if (toolChoiceObj instanceof String str) {
            if (!STRING_TOOL_CHOICES.contains(str)) {
                throw new ProtocolException(ErrorCode.INVALID_REQUEST, "tool_choice must be auto, any or none", "tool_choice");
            }
            choice.setType("any".equals(str) ? "required" : str);
            return choice;
        }
        // 对象格式：{"type":"tool","name":"xxx"} 或 {"type":"auto"|"any"|"none","disable_parallel_tool_use":true}
        if (toolChoiceObj instanceof Map<?, ?> map) {
            String type = (String) map.get("type");
            if ("tool".equals(type) && map.get("name") instanceof String name && !name.isBlank()) {
                choice.setType("specific");
                choice.setToolName(name);
            } else if (STRING_TOOL_CHOICES.contains(type)) {
                choice.setType("any".equals(type) ? "required" : type);
            } else {
                return null;
            }
            // 解析 disable_parallel_tool_use
            if (map.get("disable_parallel_tool_use") instanceof Boolean b) {
                choice.setDisableParallelToolUse(b);
            }
            return choice;
        }
        return null;
    }

    // ===================== 生成配置解析 =====================

    /** 解析生成配置（含 thinking 映射） */
    @SuppressWarnings("unchecked")
    private UnifiedGenerationConfig parseGenerationConfig(Map<String, Object> req) {
        UnifiedGenerationConfig config = new UnifiedGenerationConfig();
        config.setMaxOutputTokens(req.get("max_tokens") instanceof Number n ? n.intValue() : null);
        config.setTemperature(req.get("temperature") instanceof Number n ? n.doubleValue() : null);
        config.setTopP(req.get("top_p") instanceof Number n ? n.doubleValue() : null);
        config.setTopK(req.get("top_k") instanceof Number n ? n.intValue() : null);

        // stop sequences
        if (req.get("stop_sequences") instanceof List<?> list) {
            config.setStopSequences(list.stream()
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .toList());
        }

        // thinking 配置映射到 UnifiedReasoningConfig
        Object thinkingObj = req.get("thinking");
        if (thinkingObj instanceof Map<?, ?> thinkingMap) {
            parseThinking((Map<String, Object>) thinkingMap, config);
        }

        return config;
    }

    /**
     * 应用请求顶层 output_config.effort。
     * <p>显式 thinking.type=disabled 时忽略 effort；否则即使未传 thinking 也启用推理并记录强度，
     * 与 Anthropic 对 adaptive 模型"仅指定 effort 即可开启思考"的语义一致。</p>
     */
    private void applyTopLevelEffort(UnifiedGenerationConfig config, String effort) {
        UnifiedReasoningConfig reasoning = config.getReasoning();
        if (reasoning == null) {
            reasoning = new UnifiedReasoningConfig();
            reasoning.setEnabled(true);
            reasoning.setSummary("auto");
            config.setReasoning(reasoning);
        } else if (Boolean.FALSE.equals(reasoning.getEnabled())) {
            return;
        } else if (reasoning.getEnabled() == null) {
            reasoning.setEnabled(true);
        }
        reasoning.setEffort(effort);
    }

    /** 解析 Anthropic thinking 配置（支持 enabled / adaptive / disabled） */
    private void parseThinking(Map<String, Object> thinkingMap, UnifiedGenerationConfig config) {
        String thinkingType = (String) thinkingMap.get("type");
        if (thinkingType == null) {
            return;
        }

        // disabled → 显式关闭思考
        if ("disabled".equalsIgnoreCase(thinkingType)) {
            UnifiedReasoningConfig reasoning = new UnifiedReasoningConfig();
            reasoning.setEnabled(false);
            config.setReasoning(reasoning);
            return;
        }

        UnifiedReasoningConfig reasoning = new UnifiedReasoningConfig();

        // enabled / adaptive → 启用思考
        boolean enabled = "enabled".equalsIgnoreCase(thinkingType)
                || "adaptive".equalsIgnoreCase(thinkingType);
        reasoning.setEnabled(enabled);

        if (!enabled) {
            config.setReasoning(reasoning);
            return;
        }

        // budget_tokens（enabled 模式必需，adaptive 模式可选）
        if (thinkingMap.get("budget_tokens") instanceof Number n) {
            reasoning.setBudgetTokens(n.intValue());
        }

        // adaptive 模式的 output_config.effort 映射到 reasoning.effort
        if ("adaptive".equalsIgnoreCase(thinkingType)
                && thinkingMap.get("output_config") instanceof Map<?, ?> outputConfig) {
            @SuppressWarnings("unchecked")
            Map<String, Object> oc = (Map<String, Object>) outputConfig;
            if (oc.get("effort") instanceof String effort && !effort.isBlank()) {
                reasoning.setEffort(effort);
            }
        }

        // 解析 thinking.display（summarized/omitted），存入独立字段避免与 summary 混淆
        if (thinkingMap.get("display") instanceof String display && !display.isBlank()) {
            reasoning.setDisplayMode(display);
        }

        // summary：仅当用户未显式指定时设置默认值 "auto"，避免覆盖用户意图
        if (reasoning.getSummary() == null || reasoning.getSummary().isBlank()) {
            reasoning.setSummary("auto");
        }
        config.setReasoning(reasoning);
    }

    // ===================== 辅助方法 =====================

    /**
     * 安全地将 Map<?, ?> 强转为 Map<String, Object>（不加拷贝）。
     * <p>仅在确信调用方可安全访问时使用。</p>
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> toStringMap(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }
}
