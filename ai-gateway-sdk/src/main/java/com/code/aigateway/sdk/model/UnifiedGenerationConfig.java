package com.code.aigateway.sdk.model;

import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 统一的生成配置
 */
@Data
public class UnifiedGenerationConfig {

    /**
     * {@link #metadata} 键：客户端声明最大输出 token 时使用的参数名（max_tokens / max_completion_tokens）。
     * <p>由 OpenAI Chat 解析器写入，OpenAI 兼容上游出站时沿用，避免 o 系列 / GPT-5 拒绝 max_tokens。</p>
     */
    public static final String MAX_TOKENS_PARAM_KEY = "max_tokens_param";

    /** 温度参数（0-2） */
    private Double temperature;

    /** Top-P 采样参数 */
    private Double topP;

    /** Top-K 采样参数 */
    private Integer topK;

    /** 最大输出 token 数 */
    private Integer maxOutputTokens;

    /** 停止序列 */
    private List<String> stopSequences;

    /** 是否并行调用多个工具 */
    private Boolean parallelToolCalls;

    /** reasoning/thinking 配置 */
    private UnifiedReasoningConfig reasoning;

    /** OpenAI reasoning_effort 参数（兼容存量调用，内部同步到 reasoning.effort）
     * @deprecated 请使用 {@link #reasoning} 的 {@code effort} 字段替代。计划在 v2.0 移除，存量代码需逐步迁移。
     */
    @Deprecated
    private String reasoningEffort;

    /** Anthropic thinking 开关（兼容存量调用，内部同步到 reasoning.enabled）
     * @deprecated 请使用 {@link #reasoning} 的 {@code enabled} 字段替代。计划在 v2.0 移除，存量代码需逐步迁移。
     */
    @Deprecated
    private Boolean thinkingEnabled;

    /** Anthropic thinking 预算 token 数（兼容存量调用，内部同步到 reasoning.budgetTokens）
     * @deprecated 请使用 {@link #reasoning} 的 {@code budgetTokens} 字段替代。计划在 v2.0 移除，存量代码需逐步迁移。
     */
    @Deprecated
    private Integer thinkingBudgetTokens;

    /** 频率惩罚（OpenAI frequency_penalty, -2.0 ~ 2.0） */
    private Double frequencyPenalty;

    /** 存在惩罚（OpenAI presence_penalty, -2.0 ~ 2.0） */
    private Double presencePenalty;

    /** 随机种子（OpenAI seed） */
    private Integer seed;

    /** 用户标识（OpenAI user） */
    private String user;

    /** 是否返回对数概率（OpenAI logprobs） */
    private Boolean logprobs;

    /** 返回最高对数概率的 token 数（OpenAI top_logprobs） */
    private Integer topLogprobs;

    /** 返回的候选数量（OpenAI n） */
    private Integer n;

    /** 响应格式配置（OpenAI response_format / Gemini response_mime_type + response_schema） */
    private UnifiedResponseFormat responseFormat;

    /** 扩展元数据（如 Gemini responseModalities 等协议特有字段） */
    private Map<String, Object> metadata;

    public void setReasoning(UnifiedReasoningConfig reasoning) {
        this.reasoning = reasoning;
        if (reasoning == null) {
            this.reasoningEffort = null;
            this.thinkingEnabled = null;
            this.thinkingBudgetTokens = null;
            return;
        }
        this.reasoningEffort = reasoning.getEffort();
        this.thinkingEnabled = reasoning.getEnabled();
        this.thinkingBudgetTokens = reasoning.getBudgetTokens();
    }

    public void setReasoningEffort(String reasoningEffort) {
        this.reasoningEffort = reasoningEffort;
        ensureReasoning().setEffort(reasoningEffort);
        if (reasoningEffort != null && !reasoningEffort.isBlank() && ensureReasoning().getEnabled() == null) {
            ensureReasoning().setEnabled(true);
        }
    }

    public void setThinkingEnabled(Boolean thinkingEnabled) {
        this.thinkingEnabled = thinkingEnabled;
        ensureReasoning().setEnabled(thinkingEnabled);
    }

    public void setThinkingBudgetTokens(Integer thinkingBudgetTokens) {
        this.thinkingBudgetTokens = thinkingBudgetTokens;
        ensureReasoning().setBudgetTokens(thinkingBudgetTokens);
        if (thinkingBudgetTokens != null && ensureReasoning().getEnabled() == null) {
            ensureReasoning().setEnabled(true);
        }
    }

    private UnifiedReasoningConfig ensureReasoning() {
        if (reasoning == null) {
            reasoning = new UnifiedReasoningConfig();
        }
        return reasoning;
    }
}
