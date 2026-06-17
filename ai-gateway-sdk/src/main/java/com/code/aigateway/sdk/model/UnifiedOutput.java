package com.code.aigateway.sdk.model;

import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 统一的输出模型
 * <p>
 * 表示 AI 生成的输出内容，包含角色、内容部分和工具调用。
 * </p>
 */
@Data
public class UnifiedOutput {

    /** 输出角色 */
    private String role;

    /** 内容部分列表 */
    private List<UnifiedPart> parts;

    /** 工具调用列表 */
    private List<UnifiedToolCall> toolCalls;

    /**
     * 候选级别的对数概率（OpenAI logprobs）。
     * <p>
     * 结构为 OpenAI 原始格式：{@code {content: [...], refusal: [...]}}。
     * 仅当请求 logprobs=true 且上游返回时填充，其他情况为 null。
     * Adapter 层 encode 时原样输出到对应协议字段。
     * </p>
     */
    private Object logprobs;

    /**
     * 候选级别的扩展元数据（可选）。
     * <p>
     * 用于透传协议特有的候选字段，避免跨协议转换时丢失。
     * <b>当前实现状态：</b>
     * <ul>
     *   <li>Gemini：已端到端打通（GeminiProviderClient.parseCandidateMetadata 填充 +
     *       GeminiProtocolAdapter.encodeResponse 透传），包括 safetyRatings、citationMetadata、
     *       groundingMetadata、groundingAttributions、urlContextMetadata、avgLogprobs、
     *       logprobsResult、tokenCount、finishMessage、index</li>
     *   <li>OpenAI Responses / Anthropic：字段预留，Provider 层暂未填充。
     *       Anthropic 的 server_tool_use/web_search_tool_tool_result 等 content block
     *       当前通过 UnifiedPart（TYPE_SERVER_TOOL_USE 等）透传，不走 metadata</li>
     * </ul>
     * </p>
     */
    private Map<String, Object> metadata;
}
