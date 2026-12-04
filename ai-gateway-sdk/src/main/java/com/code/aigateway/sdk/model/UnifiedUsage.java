package com.code.aigateway.sdk.model;

import lombok.Data;

/**
 * 统一的 Token 使用统计
 */
@Data
public class UnifiedUsage {

    /** 输入 Token 数量（归一化后：Anthropic 已包含缓存部分，OpenAI/Gemini 保持原值） */
    private Integer inputTokens;

    /** 输入命中缓存（读取）的 Token 数量 */
    private Integer cachedInputTokens;

    /** 输入写入缓存的 Token 数量（Anthropic cache_creation_input_tokens） */
    private Integer cacheCreationInputTokens;

    /** 输入写入 5 分钟缓存的 Token 数量（Anthropic cache_creation.ephemeral_5m_input_tokens） */
    private Integer cacheCreation5mInputTokens;

    /** 输入写入 1 小时缓存的 Token 数量（Anthropic cache_creation.ephemeral_1h_input_tokens） */
    private Integer cacheCreation1hInputTokens;

    /** 输出 Token 数量 */
    private Integer outputTokens;

    /** 总 Token 数量 */
    private Integer totalTokens;

    /** 推理 Token 数量（OpenAI reasoning_tokens / Anthropic thinking tokens / Gemini thought tokens） */
    private Integer reasoningTokens;

    /**
     * Anthropic 原始 input_tokens（不含缓存部分），仅由 Anthropic Provider 设置。
     * <p>用于协议编码还原 Anthropic 原始值，其他 Provider 为 null。</p>
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Integer rawInputTokens;
}
