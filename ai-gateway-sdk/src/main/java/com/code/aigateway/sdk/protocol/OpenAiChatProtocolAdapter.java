package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.model.*;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * OpenAI Chat Completions 协议适配器
 * <p>
 * 支持 OpenAI Chat Completions API 的请求解析和响应编码。
 * 流式格式为 SSE，终止符为 [DONE]。
 * </p>
 */
public class OpenAiChatProtocolAdapter extends AbstractProtocolAdapter {

    /** 请求解析器（包私有，负责所有 parse 相关逻辑） */
    private final OpenAiChatRequestParser requestParser;

    public OpenAiChatProtocolAdapter(ObjectMapper objectMapper) {
        super(objectMapper);
        this.requestParser = new OpenAiChatRequestParser(objectMapper);
    }

    @Override
    public ProtocolType getProtocolType() {
        return ProtocolType.OPENAI_CHAT;
    }

    @Override
    public boolean isSse() {
        return true;
    }

    // ===================== 请求解析（委托给 OpenAiChatRequestParser） =====================

    @Override
    public UnifiedRequest parse(Object rawRequest) {
        return requestParser.parse(rawRequest);
    }

    // ===================== 响应编码 =====================

    @Override
    public Object encodeResponse(UnifiedResponse response) {
        Objects.requireNonNull(response, "response must not be null");

        String content = response.collectText();
        List<Map<String, Object>> toolCalls = encodeToolCalls(response.collectToolCalls(), !GenerationLimits.isIncomplete(response.getFinishReason()));

        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", content);
        if (!toolCalls.isEmpty()) {
            message.put("tool_calls", toolCalls);
        }

        // reasoning_content（推理模型的思考过程）
        List<UnifiedPart> thinkingParts = response.collectThinkingParts();
        if (!thinkingParts.isEmpty()) {
            StringBuilder reasoningContent = new StringBuilder();
            for (int i = 0; i < thinkingParts.size(); i++) {
                UnifiedPart tp = thinkingParts.get(i);
                if (tp.getText() != null) {
                    if (!reasoningContent.isEmpty()) {
                        reasoningContent.append("\n");
                    }
                    reasoningContent.append(tp.getText());
                }
            }
            if (!reasoningContent.isEmpty()) {
                message.put("reasoning_content", reasoningContent.toString());
            }
        }

        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("message", message);
        choice.put("finish_reason", chatFinishReason(response.getFinishReason()));
        // 修复：透传 logprobs（当请求 logprobs=true 且上游返回时，由 Provider 层填充到 outputs[0].logprobs）
        if (response.getOutputs() != null && !response.getOutputs().isEmpty()) {
            UnifiedOutput firstOutput = response.getOutputs().get(0);
            if (firstOutput.getLogprobs() != null) {
                choice.put("logprobs", firstOutput.getLogprobs());
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", response.getId());
        result.put("object", "chat.completion");
        result.put("created", response.getCreated() != null ? response.getCreated() : System.currentTimeMillis() / 1000);
        result.put("model", response.getModel());
        if (response.getServiceTier() != null) {
            result.put("service_tier", response.getServiceTier());
        }
        if (response.getSystemFingerprint() != null) {
            result.put("system_fingerprint", response.getSystemFingerprint());
        }
        result.put("choices", List.of(choice));
        if (response.getUsage() != null) {
            result.put("usage", encodeUsage(response.getUsage()));
        }
        return result;
    }

    // ===================== 流式编码 =====================

    @Override
    public List<EncodedEvent> encodeStreamEvent(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        if (ctx.isIncludeChatUsage() && event.getUsage() != null
                && ("done".equals(event.getType()) || UnifiedStreamEvent.TYPE_USAGE_ONLY.equals(event.getType()))) {
            ctx.chatUsage = event.getUsage();
        }
        if ("done".equals(event.getType())) {
            List<EncodedEvent> events = new ArrayList<>();
            for (int slot : ctx.chatTools.finish(objectMapper, event)) {
                events.add(encodeEmptyArgumentsDelta(event, ctx, slot));
            }
            events.addAll(encodeDoneEvent(event, ctx));
            return events;
        }
        if ("tool_call".equals(event.getType())) {
            return encodeToolCallEvent(event, ctx);
        }
        if ("tool_call_delta".equals(event.getType())) {
            return encodeToolCallDeltaEvent(event, ctx);
        }
        if ("thinking_delta".equals(event.getType())) {
            // OpenAI Chat Completions 兼容推理模型：reasoning_content 编码为 delta.reasoning_content
            return encodeThinkingDelta(event, ctx);
        }
        if ("text_delta".equals(event.getType())) {
            return encodeTextDeltaEvent(event, ctx);
        }
        return List.of();
    }

    @Override
    public List<EncodedEvent> terminalStreamEvents(StreamEncodeContext ctx) {
        ctx.clearChatToolSlots();
        if (ctx.isIncludeChatUsage() && ctx.chatUsage != null) {
            Map<String, Object> chunk = chunkHeader(ctx);
            chunk.put("choices", List.of());
            chunk.put("usage", encodeUsage(ctx.chatUsage));
            ctx.chatUsage = null;
            return List.of(EncodedEvent.data(ctx.toJson(chunk)), EncodedEvent.data("[DONE]"));
        }
        return List.of(EncodedEvent.data("[DONE]"));
    }

    @Override
    public Object buildError(String message, String errorType, String code, String param) {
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

    /** 编码 thinking_delta 为 Chat Completions 的 delta.reasoning_content */
    private List<EncodedEvent> encodeThinkingDelta(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        Map<String, Object> delta = new LinkedHashMap<>();
        if (ctx.tryMarkFirstContentSent()) {
            delta.put("role", "assistant");
        }
        delta.put("reasoning_content", event.getThinkingDelta() != null ? event.getThinkingDelta() : "");
        return List.of(EncodedEvent.data(ctx.toJson(buildChunk(delta, null, event.getChoiceIndex(), ctx))));
    }

    private List<EncodedEvent> encodeTextDeltaEvent(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        Map<String, Object> delta = new LinkedHashMap<>();
        if (ctx.tryMarkFirstContentSent()) {
            delta.put("role", "assistant");
        }
        delta.put("content", event.getTextDelta() != null ? event.getTextDelta() : "");
        return List.of(EncodedEvent.data(ctx.toJson(buildChunk(delta, null, event.getChoiceIndex(), ctx))));
    }

    private List<EncodedEvent> encodeDoneEvent(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        Map<String, Object> delta = new LinkedHashMap<>();
        Map<String, Object> chunk = buildChunk(delta,
                event.getFinishReason() == null ? "stop" : chatFinishReason(event.getFinishReason()),
                event.getChoiceIndex(), ctx);
        // 流式 logprobs 透传：当请求 logprobs=true 时，上游在携带 finish_reason 的 chunk 中返回 logprobs
        // 需注入到 choice.logprobs，与非流式 encodeResponse 行为一致
        if (event.getLogprobs() != null) {
            Object choicesObj = chunk.get("choices");
            if (choicesObj instanceof List<?> choices && !choices.isEmpty() && choices.get(0) instanceof Map<?, ?> firstChoice) {
                @SuppressWarnings("unchecked")
                Map<String, Object> choiceMap = (Map<String, Object>) firstChoice;
                choiceMap.put("logprobs", event.getLogprobs());
            }
        }
        return List.of(EncodedEvent.data(ctx.toJson(chunk)));
    }

    /** Chat uses length for both an exhausted context and an exhausted output budget, and normalizes foreign reasons. */
    private String chatFinishReason(String reason) {
        if (reason == null) return "stop";
        if (GenerationLimits.isTruncated(reason)) return "length";
        return switch (reason) {
            case "stop", "length", "tool_calls", "content_filter", "function_call" -> reason;
            case "end_turn", "stop_sequence", "pause_turn", "STOP" -> "stop";
            case "tool_use", "FUNCTION_CALL" -> "tool_calls";
            case "refusal", "refusal_stop", "SAFETY", "RECITATION" -> "content_filter";
            default -> "stop";
        };
    }

    private List<EncodedEvent> encodeToolCallEvent(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        int slot = ctx.chatToolSlots(event.getChoiceIndex()).open(event.getItemId(), event.getToolCallId(), event.getOutputIndex());
        ctx.chatTools.open(event, slot);
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", event.getToolName() != null ? event.getToolName() : "");
        function.put("arguments", "");

        Map<String, Object> tc = new LinkedHashMap<>();
        tc.put("index", ctx.chatEmittedToolIndex(event.getChoiceIndex(), slot));
        tc.put("id", event.getToolCallId());
        tc.put("type", "function");
        tc.put("function", function);

        Map<String, Object> delta = new LinkedHashMap<>();
        if (ctx.tryMarkFirstContentSent()) {
            delta.put("role", "assistant");
        }
        delta.put("tool_calls", List.of(tc));

        return List.of(EncodedEvent.data(ctx.toJson(buildChunk(delta, null, event.getChoiceIndex(), ctx))));
    }

    private List<EncodedEvent> encodeToolCallDeltaEvent(UnifiedStreamEvent event, StreamEncodeContext ctx) {
        int slot = ctx.chatToolSlots(event.getChoiceIndex()).resolve(event.getItemId(), event.getToolCallId(), event.getOutputIndex());
        ctx.chatTools.append(event, slot);
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("arguments", event.getArgumentsDelta() != null ? event.getArgumentsDelta() : "");

        Map<String, Object> tc = new LinkedHashMap<>();
        tc.put("index", ctx.chatEmittedToolIndex(event.getChoiceIndex(), slot));
        tc.put("function", function);

        Map<String, Object> delta = new LinkedHashMap<>();
        delta.put("tool_calls", List.of(tc));

        return List.of(EncodedEvent.data(ctx.toJson(buildChunk(delta, null, event.getChoiceIndex(), ctx))));
    }

    /** 零参数工具调用收尾：补一条 arguments="{}" 的增量，避免客户端拿到空串无法解析。 */
    private EncodedEvent encodeEmptyArgumentsDelta(UnifiedStreamEvent event, StreamEncodeContext ctx, int slot) {
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("arguments", ToolArguments.EMPTY_OBJECT);
        Map<String, Object> tc = new LinkedHashMap<>();
        tc.put("index", ctx.chatEmittedToolIndex(event.getChoiceIndex(), slot));
        tc.put("function", function);
        Map<String, Object> delta = new LinkedHashMap<>();
        delta.put("tool_calls", List.of(tc));
        return EncodedEvent.data(ctx.toJson(buildChunk(delta, null, event.getChoiceIndex(), ctx)));
    }

    /** 构建 SSE chunk 结构：choices[].index 是候选序号，与上游工具/内容块序号无关。 */
    private Map<String, Object> buildChunk(Map<String, Object> delta, String finishReason, Integer choiceIndex, StreamEncodeContext ctx) {
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", choiceIndex != null ? choiceIndex : 0);
        choice.put("delta", delta);
        if (finishReason != null) {
            choice.put("finish_reason", finishReason);
        }

        Map<String, Object> chunk = chunkHeader(ctx);
        chunk.put("choices", List.of(choice));
        if (ctx.isIncludeChatUsage()) chunk.put("usage", null);
        return chunk;
    }

    /** Shared fields for choice and usage chunks. */
    private Map<String, Object> chunkHeader(StreamEncodeContext ctx) {
        Map<String, Object> chunk = new LinkedHashMap<>();
        chunk.put("id", ctx.getResponseId());
        chunk.put("object", "chat.completion.chunk");
        chunk.put("created", ctx.getCreated());
        chunk.put("model", ctx.getModel());
        return chunk;
    }

    // ===================== 响应编码辅助方法 =====================

    private List<Map<String, Object>> encodeToolCalls(List<UnifiedToolCall> toolCalls, boolean complete) {
        if (toolCalls == null || toolCalls.isEmpty()) return List.of();
        return toolCalls.stream().map(tc -> {
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", tc.getToolName());
            String args = tc.getArgumentsJson();
            function.put("arguments", complete ? ToolArguments.text(objectMapper, args, ErrorCode.PROVIDER_ERROR, "tool_call.arguments")
                    : args == null ? "" : args);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", tc.getId());
            item.put("type", tc.getType() != null ? tc.getType() : "function");
            item.put("function", function);
            return item;
        }).toList();
    }

    private Map<String, Object> encodeUsage(UnifiedUsage usage) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("prompt_tokens", usage.getInputTokens());
        result.put("completion_tokens", usage.getOutputTokens());
        result.put("total_tokens", usage.getTotalTokens());
        // 编码缓存命中 Token：OpenAI Chat Completions 格式为 prompt_tokens_details.cached_tokens
        if (usage.getCachedInputTokens() != null) {
            result.put("prompt_tokens_details", Map.of("cached_tokens", usage.getCachedInputTokens()));
        }
        // 推理 Token（OpenAI reasoning_tokens，编码到 completion_tokens_details）
        if (usage.getReasoningTokens() != null) {
            @SuppressWarnings("unchecked")
            Map<String, Object> completionDetails = result.containsKey("completion_tokens_details")
                ? (Map<String, Object>) result.get("completion_tokens_details")
                : new LinkedHashMap<>();
            completionDetails.put("reasoning_tokens", usage.getReasoningTokens());
            result.put("completion_tokens_details", completionDetails);
        }
        return result;
    }
}
