package com.code.aigateway.sdk.model;

import lombok.Data;

import java.util.Map;

/**
 * 统一的流式事件
 * <p>
 * 表示流式响应中的单个事件。事件类型包括：
 * text_delta / thinking_delta / tool_call / tool_call_delta / content_block / done / error
 * </p>
 */
@Data
public class UnifiedStreamEvent {

    /** 仅携带 usage 的事件类型，用于触发协议适配器生成 message_start 等初始化事件 */
    public static final String TYPE_USAGE_ONLY = "usage_only";

    /**
     * 完整 content block 事件类型（Anthropic server_tool_use/web_search_tool_result 等）。
     * <p>用于流式透传原子型 content block：Provider 在 content_block_stop 时一次性
     * 携带完整 block 数据，Adapter 编码为 content_block_start + content_block_stop 对。</p>
     */
    public static final String TYPE_CONTENT_BLOCK = "content_block";

    /** 事件类型 */
    private String type;

    /** 输出索引（多输出场景） */
    private Integer outputIndex;

    /** Chat choice index is separate from the tool slot within that choice. */
    private Integer choiceIndex;

    /** 输出项 ID（OpenAI Responses 使用） */
    private String itemId;

    /** 文本增量 */
    private String textDelta;

    /** 思考内容增量 */
    private String thinkingDelta;

    /** 工具调用 ID */
    private String toolCallId;

    /** 工具名称 */
    private String toolName;

    /** 工具参数增量 JSON */
    private String argumentsDelta;

    /** Token 使用统计（done 事件中返回） */
    private UnifiedUsage usage;

    /** 完成原因 */
    private String finishReason;

    /** 匹配的停止序列文本（当 finishReason 对应 stop_sequence 时由 Provider 设置，可选） */
    private String stopSequence;

    /**
     * 流式 logprobs 数据（OpenAI Chat Completions 流式场景）。
     * <p>当请求 logprobs=true 时，上游在携带 finish_reason 的 chunk 中返回 choices[0].logprobs，
     * 由 Provider 层解析后填充到此字段，Adapter 层在 encodeDoneEvent 中输出到 choice.logprobs。</p>
     */
    private Object logprobs;

    /**
     * 完整 content block 数据（type=content_block 时使用）。
     * <p>携带 Anthropic server_tool_use / web_search_tool_result / code_execution_tool_result
     * 等原子型 block 的完整字段，由 Provider 在 content_block_stop 时填充。</p>
     */
    private Map<String, Object> contentBlock;

    /**
     * 流式响应/候选级别扩展元数据（Gemini safetyRatings/citationMetadata 等）。
     * <p>Provider 在解析携带 finishReason 的最终 chunk 时填充，Adapter 在 done 事件中
     * 输出到对应候选字段，避免流式场景丢失非文本元数据。</p>
     */
    private Map<String, Object> metadata;

    /** 错误码 */
    private String errorCode;

    /** 错误消息 */
    private String errorMessage;

    // ===================== 静态工厂方法 =====================

    public static UnifiedStreamEvent textDelta(String text) {
        UnifiedStreamEvent event = new UnifiedStreamEvent();
        event.setType("text_delta");
        event.setTextDelta(text);
        return event;
    }

    public static UnifiedStreamEvent thinkingDelta(String thinking) {
        UnifiedStreamEvent event = new UnifiedStreamEvent();
        event.setType("thinking_delta");
        event.setThinkingDelta(thinking);
        return event;
    }

    public static UnifiedStreamEvent toolCall(String toolCallId, String toolName, Integer outputIndex) {
        UnifiedStreamEvent event = new UnifiedStreamEvent();
        event.setType("tool_call");
        event.setToolCallId(toolCallId);
        event.setToolName(toolName);
        event.setOutputIndex(outputIndex);
        return event;
    }

    public static UnifiedStreamEvent toolCallDelta(Integer outputIndex, String argumentsDelta) {
        UnifiedStreamEvent event = new UnifiedStreamEvent();
        event.setType("tool_call_delta");
        event.setOutputIndex(outputIndex);
        event.setArgumentsDelta(argumentsDelta);
        return event;
    }

    public static UnifiedStreamEvent done(String finishReason, UnifiedUsage usage) {
        return done(finishReason, null, usage);
    }

    public static UnifiedStreamEvent done(String finishReason, String stopSequence, UnifiedUsage usage) {
        UnifiedStreamEvent event = new UnifiedStreamEvent();
        event.setType("done");
        event.setFinishReason(finishReason);
        event.setStopSequence(stopSequence);
        event.setUsage(usage);
        return event;
    }

    public static UnifiedStreamEvent done(String finishReason) {
        return done(finishReason, null, null);
    }
}
