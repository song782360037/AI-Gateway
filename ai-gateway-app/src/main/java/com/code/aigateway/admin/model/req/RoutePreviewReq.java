package com.code.aigateway.admin.model.req;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 全链路路由预览与假设故障推演请求对象
 */
@Data
public class RoutePreviewReq {

    /** 构造模式：STRUCTURED（默认结构化表单） / RAW_JSON（原始协议 JSON） */
    @Size(max = 32)
    private String mode = "STRUCTURED";

    /**
     * 入站协议：openai-chat / openai-responses / anthropic / gemini / openai-embedding / rerank
     */
    @Size(max = 64)
    private String protocol = "openai-chat";

    /** 请求模型名（如 gpt-4o / auto / auto:coding；RAW_JSON 模式下可留空从 JSON 读取，Gemini 可用于指定路径模型） */
    @Size(max = 256)
    private String model;

    /** 原始协议 JSON 请求体（mode = RAW_JSON 时必填，上限 256KB，避免管理员误粘贴超大报文占内存） */
    @Size(max = 256 * 1024, message = "原始 JSON 请求体不能超过 256KB")
    private String rawJson;

    /** 可选：指定要预检的网关 API Key 配置 ID（仅只读校验，不扣减额度或递增限流） */
    private Long apiKeyConfigId;

    // ==================== 结构化表单特征字段 ====================

    /** 是否流式请求 */
    private Boolean stream = Boolean.FALSE;

    /** 多候选数 n */
    private Integer n;

    /** 是否包含视觉图片输入 */
    private Boolean vision = Boolean.FALSE;

    /** 是否包含外部 HTTP 图片 URL（用于演示 Gemini 远端图片内联提示） */
    private Boolean remoteHttpImage = Boolean.FALSE;

    /** 是否包含工具调用 */
    private Boolean tools = Boolean.FALSE;

    /** 是否强制工具调用（tool_choice=required） */
    private Boolean toolChoiceRequired = Boolean.FALSE;

    /** 是否开启思考/推理 */
    private Boolean reasoning = Boolean.FALSE;

    /** 思考深度（low / medium / high / xhigh） */
    @Size(max = 32)
    private String reasoningEffort;

    /** 思考预算 Token 数 */
    private Integer reasoningBudgetTokens;

    /** 是否要求 JSON 输出 */
    private Boolean jsonOutput = Boolean.FALSE;

    /** 估算输入 Token 数（用于 Auto 路由复杂度与容量筛选推演） */
    private Integer estimatedInputTokens;

    /** 请求的最大输出 Token 数 */
    private Integer requestedOutputTokens;

    /** Auto 路由意图覆写（BALANCED / FAST / CHEAP / QUALITY / AGENT / VISION） */
    @Size(max = 64)
    private String intent;

    /** What-If 假设故障注入列表（最多 20 条） */
    @Valid
    @Size(max = 20, message = "故障注入最多 20 条")
    private List<FaultInjection> faultInjections;

    /**
     * What-If 假设故障注入配置
     */
    @Data
    public static class FaultInjection {
        /** 目标 Provider 编码（必填） */
        @Size(max = 128)
        private String providerCode;

        /** 目标模型名（可选，留空匹配该 Provider 下所有模型） */
        @Size(max = 256)
        private String targetModel;

        /**
         * 故障类型：
         * CIRCUIT_OPEN / RATE_LIMIT_429 / SERVER_ERROR_500 / TIMEOUT /
         * AUTH_ERROR_401 / BAD_REQUEST_400 / NOT_FOUND_404 /
         * CONTEXT_LENGTH_EXCEEDED / STREAM_MID_ERROR
         */
        private String faultType;

        /**
         * 仅 RATE_LIMIT_429 生效：连续多少个 Key 返回 429。
         * 为 null 或 <=0 时表示耗尽该 Provider 全部可用 Key（最终触发跨 Provider Failover）；
         * 为正数（如 1）且 Key 池足够时，表示降级切换备用 Key 后成功恢复。
         */
        private Integer rateLimitFailKeys;

        /** 自定义故障提示文案（可选） */
        @Size(max = 512)
        private String customMessage;
    }
}
