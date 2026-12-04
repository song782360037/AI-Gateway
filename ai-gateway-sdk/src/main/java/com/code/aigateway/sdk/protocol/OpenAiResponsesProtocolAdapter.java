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
 * OpenAI Responses API 协议适配器
 * <p>
 * OpenAI Responses 协议特性：
 * <ul>
 *   <li>SSE 使用点分命名事件（response.output_text.delta 等）</li>
 *   <li>无 [DONE] 终止符</li>
 *   <li>请求格式：instructions → systemPrompt, input[] → messages</li>
 *   <li>支持三种 input item 类型：message / function_call / function_call_output</li>
 *   <li>工具定义支持嵌套（tools[].function）和扁平格式</li>
 *   <li>reasoning 配置映射到 UnifiedReasoningConfig</li>
 * </ul>
 * </p>
 */
public class OpenAiResponsesProtocolAdapter extends AbstractProtocolAdapter {

    public OpenAiResponsesProtocolAdapter(ObjectMapper objectMapper) {
        super(objectMapper);
    }

    @Override
    public ProtocolType getProtocolType() {
        return ProtocolType.OPENAI_RESPONSES;
    }

    @Override
    public boolean isSse() {
        return true;
    }

    // ===================== 请求解析 =====================

    @Override
    @SuppressWarnings("unchecked")
    public UnifiedRequest parse(Object rawRequest) {
        Objects.requireNonNull(rawRequest, "rawRequest must not be null");
        Map<String, Object> req = toMap(rawRequest, "rawRequest");
        if (req.get("previous_response_id") != null) {
            throw new ProtocolException(ErrorCode.INVALID_REQUEST,
                    "previous_response_id requires a bound upstream session; send the full input history",
                    "previous_response_id");
        }

        UnifiedRequest unified = new UnifiedRequest();
        unified.setRequestProtocol("openai-responses");
        unified.setResponseProtocol("openai-responses");
        unified.setModel(requireString(req, "model", "model is required"));
        unified.setStream(Boolean.TRUE.equals(req.get("stream")));
        // 拷贝而非引用：路由层会向 unified.metadata 写入网关内部对象，不能污染客户端原始 metadata（同协议回放时会上行）
        if (req.get("metadata") instanceof Map<?, ?> metadata) {
            unified.setMetadata(toStringMap(metadata));
        }

        // instructions → systemPrompt
        if (req.get("instructions") instanceof String instructions && !instructions.isBlank()) {
            unified.setSystemPrompt(instructions);
        }

        // 生成配置
        unified.setGenerationConfig(parseGenerationConfig(req));

        // text.format（结构化输出）→ responseFormat
        UnifiedResponseFormat textFormat = parseTextFormat(req.get("text"));
        if (textFormat != null) {
            unified.setResponseFormat(textFormat);
        }

        // 解析输入消息
        List<UnifiedMessage> messages = new ArrayList<>();
        for (UnifiedMessage message : parseInput(req.get("input"))) {
            if (messages.isEmpty() && "system".equals(message.getRole())
                    && message.getParts().stream().allMatch(part -> "text".equals(part.getType()))) {
                String instruction = message.getParts().stream().map(UnifiedPart::getText)
                        .filter(Objects::nonNull).collect(java.util.stream.Collectors.joining("\n"));
                if (!instruction.isBlank()) {
                    unified.setSystemPrompt(unified.getSystemPrompt() == null ? instruction
                            : unified.getSystemPrompt() + "\n" + instruction);
                }
            } else {
                messages.add(message);
            }
        }
        unified.setMessages(messages);

        // 解析工具
        List<UnifiedTool> tools = parseTools(req.get("tools"));
        unified.setTools(tools);
        unified.setToolChoice(parseToolChoice(req.get("tool_choice")));
        Map<String, Object> nativeTools = new LinkedHashMap<>();
        if (req.get("tools") instanceof List<?>) nativeTools.put("tools", req.get("tools"));
        if (req.get("tool_choice") != null) nativeTools.put("tool_choice", req.get("tool_choice"));
        unified.setNativeHistory(nativeTools);

        return unified;
    }

    // ===================== 响应编码 =====================

    @Override
    @SuppressWarnings("unchecked")
    public Object encodeResponse(UnifiedResponse response) {
        Objects.requireNonNull(response, "response must not be null");

        List<Map<String, Object>> outputItems = new ArrayList<>();

        // thinking 编码为 reasoning output item（summary_text）
        // 不能用 collectThinkingParts()：它会过滤掉没有文本的 redacted_thinking
        List<UnifiedPart> thinkingParts = new ArrayList<>();
        if (response.getOutputs() != null) {
            for (UnifiedOutput output : response.getOutputs()) {
                if (output.getParts() == null) continue;
                for (UnifiedPart part : output.getParts()) {
                    if (UnifiedPart.TYPE_THINKING.equals(part.getType())) thinkingParts.add(part);
                }
            }
        }
        boolean anySigned = thinkingParts.stream().anyMatch(OpenAiResponsesProtocolAdapter::hasThinkingSignature);
        if (!thinkingParts.isEmpty() && !anySigned) {
            Map<String, Object> reasoningItem = new LinkedHashMap<>();
            reasoningItem.put("type", "reasoning");
            reasoningItem.put("id", "rs_" + response.getId());

            List<Map<String, Object>> summaries = new ArrayList<>();
            for (UnifiedPart tp : thinkingParts) {
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("type", "summary_text");
                summary.put("text", tp.getText() != null ? tp.getText() : "");
                summaries.add(summary);
            }
            reasoningItem.put("summary", summaries);
            outputItems.add(reasoningItem);
        } else {
            // 带签名的 thinking（来自 Anthropic 上游）：每个块单独一个 reasoning item，签名放进 encrypted_content 以便回放
            int i = 0;
            for (UnifiedPart tp : thinkingParts) {
                Map<String, Object> reasoningItem = new LinkedHashMap<>();
                reasoningItem.put("type", "reasoning");
                reasoningItem.put("id", "rs_" + response.getId() + "_" + i++);
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("type", "summary_text");
                summary.put("text", tp.getText() != null ? tp.getText() : "");
                reasoningItem.put("summary", List.of(summary));
                String encrypted = toEncryptedContent(tp);
                if (encrypted != null) {
                    reasoningItem.put("encrypted_content", encrypted);
                }
                outputItems.add(reasoningItem);
            }
        }

        // Anthropic 服务端工具块 → Responses 内置工具调用 item（web_search_call / code_interpreter_call）
        for (UnifiedPart part : collectParts(response)) {
            if (!UnifiedPart.TYPE_SERVER_TOOL_USE.equals(part.getType()) || part.getAttributes() == null) {
                continue;
            }
            Map<String, Object> attrs = part.getAttributes();
            Object input = attrs.get("input");
            String query = input instanceof Map<?, ?> m && m.get("query") != null ? String.valueOf(m.get("query")) : "";
            String code = input instanceof Map<?, ?> m && m.get("code") != null ? String.valueOf(m.get("code")) : "";
            boolean codeExecution = "code_execution".equals(attrs.get("name"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", codeExecution ? "code_interpreter_call" : "web_search_call");
            item.put("id", attrs.get("id") != null ? attrs.get("id") : "ws_" + response.getId());
            item.put("status", "completed");
            if (codeExecution) {
                item.put("code", code);
                item.put("results", List.of());
            } else {
                item.put("action", Map.of("type", "search", "query", query));
            }
            outputItems.add(item);
        }

        // 文本内容编码为 output_text item；带 refusal 标记的文本编码为 refusal content part
        List<UnifiedPart> textParts = collectParts(response).stream()
                .filter(p -> "text".equals(p.getType()) && p.getText() != null && !p.getText().isEmpty())
                .toList();
        String refusal = textParts.stream()
                .filter(p -> p.getAttributes() != null && Boolean.TRUE.equals(p.getAttributes().get("refusal")))
                .map(UnifiedPart::getText).collect(java.util.stream.Collectors.joining(""));
        String text = textParts.stream()
                .filter(p -> p.getAttributes() == null || !Boolean.TRUE.equals(p.getAttributes().get("refusal")))
                .map(UnifiedPart::getText).collect(java.util.stream.Collectors.joining());
        if (!text.isEmpty() || !refusal.isEmpty()) {
            Map<String, Object> messageItem = new LinkedHashMap<>();
            messageItem.put("type", "message");
            messageItem.put("id", "msg_" + response.getId());
            messageItem.put("role", "assistant");
            messageItem.put("status", isIncomplete(response.getFinishReason()) && response.collectToolCalls().isEmpty()
                    ? "incomplete" : "completed");

            List<Map<String, Object>> contentParts = new ArrayList<>();
            if (!refusal.isEmpty()) {
                contentParts.add(Map.of("type", "refusal", "refusal", refusal));
            }
            if (!text.isEmpty()) {
                contentParts.add(Map.of("type", "output_text", "text", text, "annotations", List.of()));
            }
            messageItem.put("content", contentParts);

            outputItems.add(messageItem);
        }

        // 工具调用编码为 function_call item
        List<UnifiedToolCall> toolCalls = response.collectToolCalls();
        for (UnifiedToolCall tc : toolCalls) {
            Map<String, Object> fcItem = new LinkedHashMap<>();
            fcItem.put("type", "function_call");
            String callId = tc.getId();
            fcItem.put("id", callId != null && callId.startsWith("fc_") ? callId : (callId != null ? "fc_" + callId : null));
            fcItem.put("call_id", callId);
            fcItem.put("name", tc.getToolName());
            String args = tc.getArgumentsJson() != null ? tc.getArgumentsJson() : "";
            boolean complete = !isIncomplete(response.getFinishReason()) && !"error".equals(response.getFinishReason());
            if (complete) ToolArguments.read(objectMapper, args, ErrorCode.PROVIDER_ERROR, "tool_call.arguments");
            fcItem.put("arguments", args);
            fcItem.put("status", complete ? "completed" : "incomplete");
            outputItems.add(fcItem);
        }

        // 构建响应
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", response.getId());
        result.put("object", "response");
        result.put("created_at", response.getCreated() != null ? response.getCreated() : System.currentTimeMillis() / 1000);
        result.put("model", response.getModel());
        writeStatus(result, response.getFinishReason());
        result.put("output", outputItems);

        if (response.getUsage() != null) {
            result.put("usage", encodeUsage(response.getUsage()));
        }

        return result;
    }

    // ===================== 流式编码 =====================

    @Override
    public List<EncodedEvent> encodeStreamEvent(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        if (event.getMetadata() != null && event.getMetadata().get("responses_event") instanceof String name
                && event.getMetadata().get("responses_data") instanceof String data) {
            var output = ctx.responses().output;
            long upstream = event.getMetadata().get("responses_sequence") instanceof Number n ? n.longValue() : -1;
            output.sequence = Math.max(output.sequence + 1, upstream + 1);
            return List.of(EncodedEvent.named(name, data));
        }
        ResponsesOutputItems output = ctx.responses().output;
        if (output.finished) return List.of();
        List<EncodedEvent> events = new ArrayList<>();
        if (!output.started) {
            output.started = true;
            Map<String, Object> response = Map.of("id", ctx.getResponseId(), "object", "response",
                    "created_at", ctx.getCreated(), "model", ctx.getModel(), "status", "in_progress", "output", List.of());
            events.add(streamEvent("response.created", Map.of("response", response), ctx));
            events.add(streamEvent("response.in_progress", Map.of("response", response), ctx));
        }
        if ("done".equals(event.getType())) {
            try {
                events.addAll(encodeDoneEvent(event, ctx));
            } finally {
                output.clear();
                output.finished = true;
            }
        } else if ("text_delta".equals(event.getType())) {
            events.addAll(encodeTextDeltaEvent(event, ctx));
        } else if ("thinking_delta".equals(event.getType())) {
            events.addAll(encodeThinkingDeltaEvent(event, ctx));
        } else if ("signature_delta".equals(event.getType())) {
            events.addAll(encodeSignatureDeltaEvent(event, ctx));
        } else if (UnifiedStreamEvent.TYPE_CONTENT_BLOCK.equals(event.getType())
                && event.getContentBlock() != null) {
            Object blockType = event.getContentBlock().get("type");
            if (UnifiedPart.TYPE_SERVER_TOOL_USE.equals(blockType)) {
                events.addAll(encodeServerToolCallEvent(event, ctx));
            } else if (ThinkingSignatureEnvelope.KIND_REDACTED.equals(blockType)) {
                events.addAll(encodeRedactedThinkingEvent(event, ctx));
            }
        } else if ("tool_call".equals(event.getType())) {
            events.addAll(encodeToolCallStreamEvent(event, ctx));
        } else if ("tool_call_delta".equals(event.getType())) {
            events.addAll(encodeToolCallDeltaStreamEvent(event, ctx));
        }
        return events;
    }

    private static List<UnifiedPart> collectParts(UnifiedResponse response) {
        List<UnifiedPart> parts = new ArrayList<>();
        if (response.getOutputs() != null) {
            for (UnifiedOutput output : response.getOutputs()) {
                if (output.getParts() != null) parts.addAll(output.getParts());
            }
        }
        return parts;
    }

    private static boolean hasThinkingSignature(UnifiedPart part) {
        return toEncryptedContent(part) != null;
    }

    /** thinking part → encrypted_content 信封；没有签名/脱敏数据时返回 null */
    private static String toEncryptedContent(UnifiedPart part) {
        if (part.getAttributes() == null) {
            return null;
        }
        if (ThinkingSignatureEnvelope.KIND_REDACTED.equals(part.getAttributes().get("anthropic_type"))
                && part.getAttributes().get("data") instanceof String data) {
            return ThinkingSignatureEnvelope.encode(ThinkingSignatureEnvelope.KIND_REDACTED, data);
        }
        return part.getAttributes().get("signature") instanceof String signature
                ? ThinkingSignatureEnvelope.encode(ThinkingSignatureEnvelope.KIND_THINKING, signature) : null;
    }

    /** Assign a monotonically increasing sequence across all events of one response. */
    private EncodedEvent streamEvent(String type, Map<String, Object> fields, StreamEncodeContext ctx) {
        Map<String, Object> payload = new LinkedHashMap<>(fields);
        payload.put("type", type);
        payload.put("sequence_number", ctx.responses().output.sequence++);
        return EncodedEvent.named(type, ctx.toJson(payload));
    }

    @Override
    public List<EncodedEvent> terminalStreamEvents(StreamEncodeContext ctx) {
        // OpenAI Responses 无终止事件
        return List.of();
    }

    // ===================== 错误编码 =====================

    @Override
    public Object buildError(String message, String errorType, String code, String param) {
        // OpenAI 格式：{error:{message, type, code, param}}
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", message);
        error.put("type", errorType);
        error.put("code", code);
        if (param != null) {
            error.put("param", param);
        }
        return Map.of("error", error);
    }

    @Override
    public String mapErrorType(ErrorCode errorCode) {
        return switch (errorCode) {
            case INVALID_REQUEST, MODEL_NOT_FOUND, CAPABILITY_NOT_SUPPORTED -> "invalid_request_error";
            case AUTH_FAILED, PROVIDER_AUTH_ERROR -> "authentication_error";
            case RATE_LIMITED, PROVIDER_RATE_LIMIT -> "rate_limit_error";
            case PROVIDER_BAD_REQUEST, CONTEXT_LENGTH_EXCEEDED -> "invalid_request_error";
            case PROVIDER_RESOURCE_NOT_FOUND, PROVIDER_NOT_FOUND -> "invalid_request_error";
            case PROVIDER_TIMEOUT -> "server_error";
            case PROVIDER_CIRCUIT_OPEN, PROVIDER_DISABLED -> "server_error";
            case PROVIDER_ERROR, PROVIDER_SERVER_ERROR -> "server_error";
            default -> "server_error";
        };
    }

    // ===================== 流式编码内部方法 =====================

    /** text_delta：首次发送 response.output_item.added(message 类型)，之后 response.output_text.delta */
    private List<EncodedEvent> encodeTextDeltaEvent(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        List<EncodedEvent> events = new ArrayList<>();
        StreamEncodeContext.ResponsesStreamState state = ctx.responses();

        // 若此前打开的是 reasoning 块，先关闭它以保持严格块边界与交错思考顺序
        if (state.isReasoningBlockOpen()) {
            events.addAll(closeReasoningBlock(ctx, false));
        }

        // 首次文本输出：发送 output_item.added（嵌套 item 结构）
        if (state.tryOpenTextBlock()) {
            int idx = state.nextOutputItemIndex();
            String itemId = "msg_" + ctx.getResponseId() + "_" + idx;
            state.setTextOutputItemIndex(idx);
            state.setTextItemId(itemId);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", "message");
            item.put("id", itemId);
            item.put("role", "assistant");
            item.put("status", "in_progress");
            item.put("content", List.of());
            state.output.open(idx, item);

            events.add(streamEvent("response.output_item.added", Map.of("item", item, "output_index", idx), ctx));
            events.add(streamEvent("response.content_part.added", Map.of("item_id", itemId, "output_index", idx,
                    "content_index", 0, "part", Map.of("type", "output_text", "text", "", "annotations", List.of())), ctx));
        }

        ctx.tryMarkFirstContentSent();

        // 文本增量（使用 delta 字段 + item_id，与旧格式一致）
        int outputIndex = state.getTextOutputItemIndex();
        String itemId = state.getTextItemId();

        Map<String, Object> delta = new LinkedHashMap<>();
        delta.put("type", "response.output_text.delta");
        delta.put("output_index", outputIndex);
        delta.put("item_id", itemId);
        delta.put("content_index", 0);
        delta.put("delta", event.getTextDelta() != null ? event.getTextDelta() : "");
        state.output.append(outputIndex, event.getTextDelta());

        events.add(streamEvent("response.output_text.delta", delta, ctx));

        return events;
    }

    /** redacted_thinking 块 → 带 encrypted_content 的独立 reasoning item */
    private List<EncodedEvent> encodeRedactedThinkingEvent(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        List<EncodedEvent> events = closeOpenBlocks(ctx);
        Map<String, Object> block = event.getContentBlock();
        String data = block.get("data") instanceof String s ? s : null;
        if (data == null || data.isEmpty()) {
            return events;
        }
        ctx.tryMarkFirstContentSent();
        int idx = ctx.responses().nextOutputItemIndex();
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "reasoning");
        item.put("id", "rs_" + ctx.getResponseId() + "_" + idx);
        item.put("status", "completed");
        item.put("summary", List.of());
        item.put("encrypted_content", ThinkingSignatureEnvelope.encode(ThinkingSignatureEnvelope.KIND_REDACTED, data));
        ctx.responses().output.open(idx, item);
        events.add(streamEvent("response.output_item.added", Map.of("item", item, "output_index", idx), ctx));
        events.add(buildOutputItemDone(idx, item, ctx));
        return events;
    }

    /** server_tool_use 块（Anthropic 流式聚合后的完整块）→ web_search_call / code_interpreter_call item */
    private List<EncodedEvent> encodeServerToolCallEvent(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        List<EncodedEvent> events = closeOpenBlocks(ctx);
        Map<String, Object> block = event.getContentBlock();
        Object input = block.get("input");
        boolean codeExecution = "code_execution".equals(block.get("name"));
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", codeExecution ? "code_interpreter_call" : "web_search_call");
        item.put("id", block.get("id") != null ? block.get("id") : "ws_" + ctx.getResponseId());
        item.put("status", "completed");
        if (codeExecution) {
            item.put("code", input instanceof Map<?, ?> m && m.get("code") != null ? m.get("code") : "");
            item.put("results", List.of());
        } else {
            item.put("action", Map.of("type", "search", "query",
                    input instanceof Map<?, ?> m && m.get("query") != null ? String.valueOf(m.get("query")) : ""));
        }
        int idx = ctx.responses().nextOutputItemIndex();
        ctx.responses().output.open(idx, item);
        events.add(streamEvent("response.output_item.added", Map.of("item", item, "output_index", idx), ctx));
        events.add(buildOutputItemDone(idx, item, ctx));
        return events;
    }

    /** signature_delta：累积多段 Anthropic 签名并在当前 reasoning item 上实时编码进 encrypted_content */
    private List<EncodedEvent> encodeSignatureDeltaEvent(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        StreamEncodeContext.ResponsesStreamState state = ctx.responses();
        String signature = event.getContentBlock() != null && event.getContentBlock().get("signature") instanceof String s
                ? s : null;
        if (signature == null || signature.isEmpty()) {
            return List.of();
        }
        List<EncodedEvent> events = new ArrayList<>();
        if (!state.isReasoningBlockOpen()) {
            events.addAll(encodeThinkingDeltaEvent(UnifiedStreamEvent.thinkingDelta(""), ctx));
        }
        int idx = state.getReasoningOutputItemIndex();
        if (idx >= 0 && idx < state.output.items.size()) {
            state.output.appendSignature(idx, signature);
            StringBuilder fullSig = state.output.signatures.get(idx);
            if (fullSig != null && !fullSig.isEmpty()) {
                state.output.items.get(idx).put("encrypted_content",
                        ThinkingSignatureEnvelope.encode(ThinkingSignatureEnvelope.KIND_THINKING, fullSig.toString()));
            }
        }
        return events;
    }

    /** thinking_delta：response.output_item.added(reasoning 类型) + response.reasoning_summary_text.delta */
    private List<EncodedEvent> encodeThinkingDeltaEvent(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        List<EncodedEvent> events = new ArrayList<>();
        StreamEncodeContext.ResponsesStreamState state = ctx.responses();

        // 交错思考场景：若此前打开的是 text 块，先关闭它
        if (state.isTextBlockOpen()) {
            events.addAll(closeTextBlock(ctx, false));
        }

        // 首次 reasoning 输出
        if (state.tryOpenReasoningBlock()) {
            int idx = state.nextOutputItemIndex();
            String itemId = "rs_" + ctx.getResponseId() + "_" + idx;
            state.setReasoningOutputItemIndex(idx);
            state.setReasoningItemId(itemId);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", "reasoning");
            item.put("id", itemId);
            item.put("status", "in_progress");
            item.put("summary", List.of());
            state.output.open(idx, item);

            events.add(streamEvent("response.output_item.added", Map.of("item", item, "output_index", idx), ctx));
            events.add(streamEvent("response.reasoning_summary_part.added", Map.of("item_id", itemId, "output_index", idx,
                    "summary_index", 0, "part", Map.of("type", "summary_text", "text", "")), ctx));
        }

        ctx.tryMarkFirstContentSent();

        // reasoning 文本增量
        int outputIndex = state.getReasoningOutputItemIndex();
        String itemId = state.getReasoningItemId();

        Map<String, Object> delta = new LinkedHashMap<>();
        delta.put("type", "response.reasoning_summary_text.delta");
        delta.put("output_index", outputIndex);
        delta.put("item_id", itemId);
        delta.put("summary_index", 0);
        delta.put("delta", event.getThinkingDelta() != null ? event.getThinkingDelta() : "");
        state.output.append(outputIndex, event.getThinkingDelta());

        events.add(streamEvent("response.reasoning_summary_text.delta", delta, ctx));
        return events;
    }

    /** tool_call：response.output_item.added(function_call 类型) */
    private List<EncodedEvent> encodeToolCallStreamEvent(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        // 关闭可能打开的 text/reasoning 块
        List<EncodedEvent> events = closeOpenBlocks(ctx);
        ctx.tryMarkFirstContentSent();

        StreamEncodeContext.ResponsesStreamState state = ctx.responses();
        int idx = state.nextOutputItemIndex();

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "function_call");
        item.put("id", event.getItemId() != null ? event.getItemId() : "fc_" + ctx.getResponseId() + "_" + idx);
        item.put("call_id", event.getToolCallId() != null ? event.getToolCallId() : "call_" + ctx.getResponseId() + "_" + idx);
        item.put("name", event.getToolName() != null ? event.getToolName() : "");
        item.put("arguments", "");
        item.put("status", "in_progress");
        state.output.openTool(idx, item, event);

        events.add(streamEvent("response.output_item.added", Map.of("item", item, "output_index", idx), ctx));

        return events;
    }

    /** tool_call_delta：response.function_call_arguments.delta */
    private List<EncodedEvent> encodeToolCallDeltaStreamEvent(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        StreamEncodeContext.ResponsesStreamState state = ctx.responses();
        int idx = state.output.toolIndex(event);
        Map<String, Object> item = state.output.items.get(idx);

        Map<String, Object> delta = new LinkedHashMap<>();
        delta.put("type", "response.function_call_arguments.delta");
        delta.put("output_index", idx);
        delta.put("item_id", item.get("id"));
        delta.put("call_id", item.get("call_id"));
        delta.put("delta", event.getArgumentsDelta() != null ? event.getArgumentsDelta() : "");
        state.output.append(idx, event.getArgumentsDelta());

        return List.of(streamEvent("response.function_call_arguments.delta", delta, ctx));
    }

    /** done：关闭未关闭的 text/reasoning 块 + response.completed */
    private List<EncodedEvent> encodeDoneEvent(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        List<EncodedEvent> events = closeOpenBlocks(ctx, isIncomplete(event.getFinishReason()));
        ResponsesOutputItems output = ctx.responses().output;
        for (int i = 0; i < output.items.size(); i++) {
            Map<String, Object> item = output.items.get(i);
            if (!"function_call".equals(item.get("type"))) continue;
            String args = output.fragments.remove(i).toString();
            boolean complete = !isIncomplete(event.getFinishReason()) && !"error".equals(event.getFinishReason());
            if (complete) {
                ToolArguments.read(objectMapper, args, ErrorCode.STREAM_PARSE_ERROR, "tool_call.arguments");
            }
            item.put("arguments", args);
            item.put("status", complete ? "completed" : "incomplete");
            if (complete) {
                String name = "response.function_call_arguments.done";
                events.add(streamEvent(name, Map.of("output_index", i, "item_id", item.get("id"),
                        "name", item.get("name"), "arguments", args), ctx));
            }
            events.add(buildOutputItemDone(i, item, ctx));
        }

        // response.completed 事件
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("id", ctx.getResponseId());
        response.put("object", "response");
        writeStatus(response, event.getFinishReason());
        response.put("model", ctx.getModel());
        response.put("created_at", ctx.getCreated());
        response.put("output", output.items);
        if (event.getUsage() != null) response.put("usage", encodeUsage(event.getUsage()));

        Map<String, Object> payload = new LinkedHashMap<>();
        String type = "response." + response.get("status");
        payload.put("type", type);
        payload.put("response", response);

        events.add(streamEvent(type, payload, ctx));
        return events;
    }

    /** 关闭未关闭的 text/reasoning 块 */
    private List<EncodedEvent> closeOpenBlocks(StreamEncodeContext ctx) {
        return closeOpenBlocks(ctx, false);
    }

    /** Preserve incomplete status for content still being generated when the limit was reached. */
    private List<EncodedEvent> closeOpenBlocks(StreamEncodeContext ctx, boolean incomplete) {
        List<EncodedEvent> events = new ArrayList<>();
        events.addAll(closeTextBlock(ctx, incomplete));
        events.addAll(closeReasoningBlock(ctx, incomplete));
        return events;
    }

    private List<EncodedEvent> closeTextBlock(StreamEncodeContext ctx, boolean incomplete) {
        List<EncodedEvent> events = new ArrayList<>();
        StreamEncodeContext.ResponsesStreamState state = ctx.responses();
        if (state.isTextBlockOpen()) {
            int idx = state.getTextOutputItemIndex();
            state.closeTextBlock();
            Map<String, Object> item = state.output.items.get(idx);
            String text = state.output.fragments.remove(idx).toString();
            Map<String, Object> part = Map.of("type", "output_text", "text", text, "annotations", List.of());
            item.put("content", List.of(part));
            item.put("status", incomplete ? "incomplete" : "completed");
            events.add(streamEvent("response.output_text.done", Map.of("item_id", item.get("id"), "output_index", idx,
                    "content_index", 0, "text", text), ctx));
            events.add(streamEvent("response.content_part.done", Map.of("item_id", item.get("id"), "output_index", idx,
                    "content_index", 0, "part", part), ctx));
            events.add(buildOutputItemDone(idx, item, ctx));
        }
        return events;
    }

    private List<EncodedEvent> closeReasoningBlock(StreamEncodeContext ctx, boolean incomplete) {
        List<EncodedEvent> events = new ArrayList<>();
        StreamEncodeContext.ResponsesStreamState state = ctx.responses();
        if (state.isReasoningBlockOpen()) {
            int idx = state.getReasoningOutputItemIndex();
            state.closeReasoningBlock();
            Map<String, Object> item = state.output.items.get(idx);
            String summary = state.output.fragments.remove(idx).toString();
            String sig = state.output.consumeSignature(idx);
            if (sig != null) {
                item.put("encrypted_content", ThinkingSignatureEnvelope.encode(ThinkingSignatureEnvelope.KIND_THINKING, sig));
            }
            Map<String, Object> part = Map.of("type", "summary_text", "text", summary);
            item.put("summary", List.of(part));
            item.put("status", incomplete ? "incomplete" : "completed");
            events.add(streamEvent("response.reasoning_summary_text.done", Map.of("item_id", item.get("id"), "output_index", idx,
                    "summary_index", 0, "text", summary), ctx));
            events.add(streamEvent("response.reasoning_summary_part.done", Map.of("item_id", item.get("id"), "output_index", idx,
                    "summary_index", 0, "part", part), ctx));
            events.add(buildOutputItemDone(idx, item, ctx));
        }
        return events;
    }

    /** 构建 response.output_item.done 事件 */
    private EncodedEvent buildOutputItemDone(int index, Map<String, Object> item, StreamEncodeContext ctx) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "response.output_item.done");
        payload.put("output_index", index >= 0 ? index : 0);
        payload.put("item", item);
        return streamEvent("response.output_item.done", payload, ctx);
    }

    /** Map cross-protocol truncation and moderation to a Responses terminal status. */
    private static void writeStatus(Map<String, Object> response, String reason) {
        if (isIncomplete(reason)) {
            response.put("status", "incomplete");
            response.put("incomplete_details", Map.of("reason", "content_filter".equals(reason)
                    ? "content_filter" : "max_output_tokens"));
        } else if ("error".equals(reason)) {
            response.put("status", "failed");
            response.put("error", Map.of("code", "server_error", "message", "upstream failed"));
        } else {
            response.put("status", "completed");
        }
    }

    /** Recognize terminal limits emitted by each supported upstream. */
    private static boolean isIncomplete(String reason) {
        return GenerationLimits.isTruncated(reason) || "content_filter".equals(reason);
    }

    /** 覆盖默认的 encodeStreamError，使用命名事件 "error" */
    @Override
    public List<EncodedEvent> encodeStreamError(Throwable throwable, StreamEncodeContext context) {
        ErrorCode errorCode = throwable instanceof ProtocolException pe
                ? pe.getErrorCode()
                : ErrorCode.INTERNAL_ERROR;
        String message = throwable.getMessage() == null || throwable.getMessage().isBlank()
                ? "internal server error"
                : throwable.getMessage();
        String param = throwable instanceof ProtocolException pe ? pe.getParam() : null;
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("code", errorCode.wireCode());
        fields.put("message", message);
        fields.put("param", param);
        return List.of(streamEvent("error", fields, context));
    }

    // ===================== 请求解析内部方法 =====================

    /** 解析 input 为消息列表 */
    @SuppressWarnings("unchecked")
    private List<UnifiedMessage> parseInput(Object input) {
        if (input == null) throw new ProtocolException(ErrorCode.INVALID_REQUEST, "input is required", "input");

        // input 是字符串时作为单条 user 消息
        if (input instanceof String str) {
            UnifiedMessage msg = new UnifiedMessage();
            msg.setRole("user");
            msg.setParts(List.of(textPart(str)));
            return List.of(msg);
        }

        // input 是数组时，逐个解析 item
        if (input instanceof List<?> list) {
            List<UnifiedMessage> result = new ArrayList<>();
            for (int i = 0; i < list.size(); i++) {
                Object item = list.get(i);
                String paramPath = "input[" + i + "]";

                if (item instanceof String str) {
                    UnifiedMessage msg = new UnifiedMessage();
                    msg.setRole("user");
                    msg.setParts(List.of(textPart(str)));
                    result.add(msg);
                } else if (item instanceof Map<?, ?> map) {
                    parseInputItem(toStringMap(map), result, paramPath);
                } else {
                    throw new ProtocolException(ErrorCode.INVALID_REQUEST, "invalid input item", paramPath);
                }
            }
            return result;
        }

        throw new ProtocolException(ErrorCode.INVALID_REQUEST, "input must be a string or array", "input");
    }

    /** 解析单个 input item */
    @SuppressWarnings("unchecked")
    private void parseInputItem(Map<String, Object> item, List<UnifiedMessage> result, String paramPath) {
        String type = (String) item.get("type");

        // message 类型：role + content
        if ("message".equals(type) || type == null && item.containsKey("role")) {
            String role = (String) item.get("role");
            if (role == null || !Set.of("assistant", "user", "developer", "system").contains(role)) {
                throw new ProtocolException(ErrorCode.INVALID_REQUEST, "invalid message role", paramPath + ".role");
            }

            UnifiedMessage msg = new UnifiedMessage();
            msg.setRole(role);
            msg.setParts(parseMessageContent(item.get("content"), paramPath + ".content"));

            // assistant 消息中的 tool_calls
            if ("assistant".equals(role) && item.get("tool_calls") instanceof List<?> tcList) {
                msg.setToolCalls(parseAssistantToolCalls(tcList, paramPath + ".tool_calls"));
            }
            result.add(msg);
        }
        // function_call 类型：assistant 的工具调用
        else if ("function_call".equals(type)) {
            UnifiedToolCall call = new UnifiedToolCall();
            call.setId(ProtocolUtils.requireString(item, "call_id", paramPath + ".call_id is required"));
            call.setType("function");
            call.setToolName(ProtocolUtils.requireString(item, "name", paramPath + ".name is required"));
            call.setArgumentsJson(ToolArguments.text(objectMapper, item.get("arguments"), ErrorCode.INVALID_REQUEST, paramPath + ".arguments"));

            UnifiedMessage msg = assistantTurn(result);
            List<UnifiedToolCall> calls = new ArrayList<>(msg.getToolCalls() == null ? List.of() : msg.getToolCalls());
            calls.add(call);
            msg.setToolCalls(calls);
        }
        // function_call_output 类型：工具返回结果
        else if ("function_call_output".equals(type)) {
            UnifiedMessage msg = new UnifiedMessage();
            msg.setRole("tool");
            msg.setToolCallId(ProtocolUtils.requireString(item, "call_id", paramPath + ".call_id is required"));
            msg.setToolName(null);

            msg.setParts(parseMessageContent(item.get("output"), paramPath + ".output"));
            result.add(msg);
        } else if ("web_search_call".equals(type) || "code_interpreter_call".equals(type)) {
            // OpenAI 内置工具调用 → Anthropic 风格的 server_tool_use + *_tool_result 块（结果内容 OpenAI 不返回，置空）
            UnifiedMessage msg = assistantTurn(result);
            boolean code = "code_interpreter_call".equals(type);
            String id = item.get("id") instanceof String s ? s : "srvtoolu_" + result.size();
            String name = code ? "code_execution" : "web_search";
            Map<String, Object> input = new LinkedHashMap<>();
            if (code) {
                input.put("code", String.valueOf(item.getOrDefault("code", "")));
            } else {
                Object action = item.get("action");
                Object query = action instanceof Map<?, ?> m ? m.get("query") : null;
                input.put("query", query != null ? String.valueOf(query) : "");
            }
            Map<String, Object> use = new LinkedHashMap<>();
            use.put("type", UnifiedPart.TYPE_SERVER_TOOL_USE);
            use.put("id", id);
            use.put("name", name);
            use.put("input", input);
            Map<String, Object> result2 = new LinkedHashMap<>();
            result2.put("type", code ? UnifiedPart.TYPE_CODE_EXECUTION_TOOL_RESULT : UnifiedPart.TYPE_WEB_SEARCH_TOOL_RESULT);
            result2.put("tool_use_id", id);
            result2.put("content", List.of());
            UnifiedPart usePart = new UnifiedPart();
            usePart.setType(UnifiedPart.TYPE_SERVER_TOOL_USE);
            usePart.setAttributes(use);
            UnifiedPart resultPart = new UnifiedPart();
            resultPart.setType(code ? UnifiedPart.TYPE_CODE_EXECUTION_TOOL_RESULT : UnifiedPart.TYPE_WEB_SEARCH_TOOL_RESULT);
            resultPart.setAttributes(result2);
            List<UnifiedPart> parts = new ArrayList<>(msg.getParts());
            parts.add(usePart);
            parts.add(resultPart);
            msg.setParts(parts);
        } else if ("reasoning".equals(type)) {
            UnifiedPart part = new UnifiedPart();
            part.setType("thinking");
            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("responses_reasoning", new LinkedHashMap<>(item));
            if (item.get("encrypted_content") instanceof String encrypted) {
                ThinkingSignatureEnvelope.Decoded decoded = ThinkingSignatureEnvelope.decode(encrypted);
                if (decoded != null) {
                    attributes.put("anthropic_type", decoded.redacted() ? ThinkingSignatureEnvelope.KIND_REDACTED
                            : ThinkingSignatureEnvelope.KIND_THINKING);
                    if (decoded.redacted()) {
                        attributes.put("data", decoded.payload());
                    } else {
                        attributes.put("signature", decoded.payload());
                    }
                }
            }
            part.setAttributes(attributes);
            if (item.get("summary") instanceof List<?> summary) {
                part.setText(summary.stream().filter(Map.class::isInstance).map(Map.class::cast)
                        .map(block -> block.get("text")).filter(String.class::isInstance)
                        .map(String.class::cast).collect(java.util.stream.Collectors.joining("\n")));
            }
            UnifiedMessage msg = assistantTurn(result);
            List<UnifiedPart> parts = new ArrayList<>(msg.getParts());
            parts.add(part);
            msg.setParts(parts);
        } else {
            if (type == null || type.isBlank()) {
                throw new ProtocolException(ErrorCode.INVALID_REQUEST, "input item type is required", paramPath + ".type");
            }
            UnifiedMessage nativeMessage = new UnifiedMessage();
            nativeMessage.setRole("assistant");
            nativeMessage.setParts(List.of(nativePart(item)));
            result.add(nativeMessage);
        }
    }

    /** Preserve a Responses-only item for native forwarding and candidate capability checks. */
    private UnifiedPart nativePart(Map<String, Object> item) {
        UnifiedPart part = new UnifiedPart();
        part.setType("responses_native");
        part.setAttributes(Map.of("responses_native", new LinkedHashMap<>(item)));
        return part;
    }

    /** Collect adjacent assistant items into one turn for providers requiring parallel calls in one message. */
    private UnifiedMessage assistantTurn(List<UnifiedMessage> result) {
        if (!result.isEmpty() && "assistant".equals(result.getLast().getRole())) return result.getLast();
        UnifiedMessage msg = new UnifiedMessage();
        msg.setRole("assistant");
        msg.setParts(List.of());
        result.add(msg);
        return msg;
    }

    /** 解析 message content */
    @SuppressWarnings("unchecked")
    private List<UnifiedPart> parseMessageContent(Object content, String paramPath) {
        if (content == null) return List.of();
        if (content instanceof String str) {
            return List.of(textPart(str));
        }
        if (content instanceof List<?> list) {
            List<UnifiedPart> parts = new ArrayList<>();
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i) instanceof Map<?, ?> map) {
                    parts.add(parseContentPart(toStringMap(map), paramPath + "[" + i + "]"));
                }
            }
            return parts;
        }
        return List.of();
    }

    /** 解析单个 content part */
    @SuppressWarnings("unchecked")
    private UnifiedPart parseContentPart(Map<String, Object> map, String paramPath) {
        String type = (String) map.get("type");

        // 文本类型：input_text 或 text
        if ("input_text".equals(type) || "text".equals(type) || "output_text".equals(type)) {
            return textPart((String) map.get("text"));
        }

        // 拒绝内容：统一为带 refusal 标记的文本 part，跨协议上游可按普通 assistant 文本回放
        if ("refusal".equals(type)) {
            UnifiedPart part = textPart((String) map.get("refusal"));
            part.setAttributes(new LinkedHashMap<>(Map.of("refusal", Boolean.TRUE)));
            return part;
        }

        // 图片 URL 类型（兼容字符串 image_url 与 Chat 风格对象 {url, detail}）
        if ("input_image".equals(type) || "image_url".equals(type)) {
            String url = null;
            String detail = map.get("detail") instanceof String d ? d : null;
            Object imgVal = map.get("image_url");
            if (imgVal instanceof String s) {
                url = s;
            } else if (imgVal instanceof Map<?, ?> imgObj) {
                if (imgObj.get("url") instanceof String s) url = s;
                if (detail == null && imgObj.get("detail") instanceof String d) detail = d;
            }
            if (url == null && map.get("url") instanceof String s) {
                url = s;
            }
            UnifiedPart part = ProtocolUtils.parseDataUri(url);
            if (detail != null) part.setAttributes(Map.of("detail", detail));
            return part;
        }

        // 文件类型：携带 file_data 或 file_url 的 input_file 可跨协议传递为 UnifiedPart.TYPE_FILE；
        // 仅含上游绑定 file_id 的保留为 responses_native（只能走 Responses 上游）
        if ("input_file".equals(type) && (map.get("file_data") instanceof String || map.get("file_url") instanceof String)) {
            UnifiedPart part = new UnifiedPart();
            part.setType(UnifiedPart.TYPE_FILE);
            if (map.get("filename") instanceof String fn) part.setFileName(fn);
            if (map.get("file_url") instanceof String fu) part.setFileUri(fu);
            if (map.get("file_data") instanceof String fd) {
                UnifiedPart parsed = ProtocolUtils.parseDataUri(fd);
                if (parsed.getBase64Data() != null) {
                    part.setBase64Data(parsed.getBase64Data());
                    part.setFileMimeType(parsed.getMimeType());
                    part.setMimeType(parsed.getMimeType());
                } else {
                    part.setBase64Data(fd);
                }
            }
            return part;
        }

        if (type == null || type.isBlank()) {
            throw new ProtocolException(ErrorCode.INVALID_REQUEST, "content part type is required", paramPath + ".type");
        }
        return nativePart(map);
    }

    /** 解析 assistant 消息中的 tool_calls */
    @SuppressWarnings("unchecked")
    private List<UnifiedToolCall> parseAssistantToolCalls(List<?> tcList, String paramPath) {
        List<UnifiedToolCall> result = new ArrayList<>();
        for (int i = 0; i < tcList.size(); i++) {
            Object item = tcList.get(i);
            if (!(item instanceof Map<?, ?> raw)) continue;
            Map<String, Object> tc = toStringMap(raw);
            String tcType = (String) tc.get("type");
            if (!"function_call".equals(tcType)) continue;

            UnifiedToolCall call = new UnifiedToolCall();
            call.setId((String) tc.get("id"));
            call.setType("function");
            call.setToolName((String) tc.get("name"));
            call.setArgumentsJson(ToolArguments.text(objectMapper, tc.get("arguments"), ErrorCode.INVALID_REQUEST,
                    paramPath + "[" + i + "].arguments"));
            result.add(call);
        }
        return result.isEmpty() ? null : result;
    }

    /** 解析工具定义（支持嵌套和扁平两种格式） */
    @SuppressWarnings("unchecked")
    private List<UnifiedTool> parseTools(Object toolsObj) {
        if (!(toolsObj instanceof List<?> list)) return List.of();
        List<UnifiedTool> result = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> raw)) continue;
            Map<String, Object> tool = toStringMap(raw);
            String toolType = (String) tool.get("type");

            // 嵌套格式：{type:"function", function:{name, description, parameters}}
            if ("function".equals(toolType) && tool.get("function") instanceof Map<?, ?> funcRaw) {
                Map<String, Object> function = toStringMap(funcRaw);
                String name = (String) function.get("name");
                if (name == null || name.isBlank()) continue;

                UnifiedTool t = new UnifiedTool();
                t.setName(name);
                t.setDescription((String) function.get("description"));
                t.setType("function");
                t.setStrict((Boolean) function.get("strict"));
                t.setInputSchema((Map<String, Object>) function.get("parameters"));
                result.add(t);
            }
            // 扁平格式：{type:"function", name, description, parameters}
            else if ("function".equals(toolType) && tool.get("name") instanceof String name && !name.isBlank()) {
                UnifiedTool t = new UnifiedTool();
                t.setName(name);
                t.setDescription((String) tool.get("description"));
                t.setType("function");
                t.setStrict((Boolean) tool.get("strict"));
                t.setInputSchema((Map<String, Object>) tool.get("parameters"));
                result.add(t);
            } else if (isServerTool(toolType)) {
                // 内置工具：映射为跨协议的服务端工具类别，供 Anthropic/Gemini 上游转换为各自的内置工具
                UnifiedTool t = new UnifiedTool();
                t.setType(toolType);
                t.setToolCategory(toServerToolCategory(toolType));
                result.add(t);
            } else if (toolType != null && !toolType.isBlank() && !"function".equals(toolType)) {
                UnifiedTool nativeTool = new UnifiedTool();
                nativeTool.setType(toolType);
                nativeTool.setToolCategory("responses_native");
                result.add(nativeTool);
            } else {
                throw new ProtocolException(ErrorCode.INVALID_REQUEST, "invalid tool declaration", "tools");
            }
        }
        return result;
    }

    /** Responses 内置工具 → 服务端工具类别（与 AnthropicProtocolAdapter 使用的类别一致） */
    private static boolean isServerTool(String type) {
        return "web_search".equals(type) || "web_search_preview".equals(type) || "code_interpreter".equals(type);
    }

    private static String toServerToolCategory(String type) {
        return "code_interpreter".equals(type) ? "server_code_execution" : "server_web_search";
    }

    /** 解析工具选择 */
    private UnifiedToolChoice parseToolChoice(Object toolChoiceObj) {
        if (toolChoiceObj == null) return null;
        if (toolChoiceObj instanceof String str) {
            if (!Set.of("auto", "none", "required").contains(str)) {
                throw new ProtocolException(ErrorCode.INVALID_REQUEST, "unsupported tool_choice", "tool_choice");
            }
            UnifiedToolChoice choice = new UnifiedToolChoice();
            choice.setType(str);
            return choice;
        }
        if (toolChoiceObj instanceof Map<?, ?> map && "function".equals(map.get("type"))
                && map.get("name") instanceof String name && !name.isBlank()) {
            UnifiedToolChoice choice = new UnifiedToolChoice();
            choice.setType("specific");
            choice.setToolName(name);
            return choice;
        }
        if (toolChoiceObj instanceof Map<?, ?> map && map.get("type") instanceof String type
                && !type.isBlank() && !"function".equals(type)) {
            UnifiedToolChoice choice = new UnifiedToolChoice();
            choice.setType("responses_native");
            return choice;
        }
        throw new ProtocolException(ErrorCode.INVALID_REQUEST, "unsupported tool_choice", "tool_choice");
    }

    /** 解析生成配置（含 reasoning 配置映射） */
    @SuppressWarnings("unchecked")
    private UnifiedGenerationConfig parseGenerationConfig(Map<String, Object> req) {
        UnifiedGenerationConfig config = new UnifiedGenerationConfig();
        config.setTemperature(req.get("temperature") instanceof Number n ? n.doubleValue() : null);
        config.setTopP(req.get("top_p") instanceof Number n ? n.doubleValue() : null);
        config.setMaxOutputTokens(req.get("max_output_tokens") instanceof Number n ? n.intValue() : null);
        config.setParallelToolCalls(req.get("parallel_tool_calls") instanceof Boolean parallel ? parallel : null);

        // reasoning 配置：仅传 summary（不传 effort）也应视为启用默认强度推理；仅显式 effort="none" 或全空时关闭
        Object reasoningObj = req.get("reasoning");
        if (reasoningObj instanceof Map<?, ?> reasoningMap) {
            UnifiedReasoningConfig reasoning = new UnifiedReasoningConfig();
            String effort = reasoningMap.get("effort") instanceof String e && !e.isBlank() ? e : null;
            String summary = reasoningMap.get("summary") instanceof String s && !s.isBlank() ? s : null;
            if ("none".equalsIgnoreCase(effort)) {
                reasoning.setEnabled(false);
            } else if (effort != null || summary != null) {
                reasoning.setEnabled(true);
                if (effort != null) {
                    reasoning.setEffort(effort);
                }
            } else {
                reasoning.setEnabled(false);
            }
            reasoning.setSummary(summary);
            config.setReasoning(reasoning);
        }

        return config;
    }

    /**
     * 解析 text.format（Responses 的结构化输出配置）。
     * <p>json_schema → {@code {type:"json_schema", name, strict, schema, description}}；json_object 原样；text 返回 null。</p>
     */
    @SuppressWarnings("unchecked")
    private UnifiedResponseFormat parseTextFormat(Object text) {
        if (!(text instanceof Map<?, ?> textMap) || !(textMap.get("format") instanceof Map<?, ?> formatMap)) {
            return null;
        }
        Map<String, Object> format = toStringMap(formatMap);
        String type = (String) format.get("type");
        if (!"json_schema".equals(type) && !"json_object".equals(type)) {
            return null;
        }
        UnifiedResponseFormat responseFormat = new UnifiedResponseFormat();
        responseFormat.setType(type);
        if ("json_schema".equals(type)) {
            responseFormat.setName((String) format.get("name"));
            responseFormat.setStrict((Boolean) format.get("strict"));
            responseFormat.setSchema((Map<String, Object>) format.get("schema"));
            responseFormat.setDescription((String) format.get("description"));
        }
        return responseFormat;
    }

    // ===================== 响应编码辅助方法 =====================

    /**
     * 编码 usage。
     * <p>
     * 修复：补全 output_tokens_details.reasoning_tokens（与 OpenAI Chat 对齐），
     * 官方 Responses API 的 usage 结构明确包含此字段。
     * </p>
     */
    private Map<String, Object> encodeUsage(UnifiedUsage usage) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("input_tokens", usage.getInputTokens() != null ? usage.getInputTokens() : 0);
        result.put("output_tokens", usage.getOutputTokens() != null ? usage.getOutputTokens() : 0);
        result.put("total_tokens", usage.getTotalTokens() != null ? usage.getTotalTokens() : 0);

        // input_tokens_details：缓存 token
        if (usage.getCachedInputTokens() != null && usage.getCachedInputTokens() > 0) {
            result.put("input_tokens_details", Map.of("cached_tokens", usage.getCachedInputTokens()));
        }
        // output_tokens_details：推理 token（与 OpenAI Chat 的 completion_tokens_details 对齐）
        if (usage.getReasoningTokens() != null && usage.getReasoningTokens() > 0) {
            result.put("output_tokens_details", Map.of("reasoning_tokens", usage.getReasoningTokens()));
        }
        return result;
    }
}
