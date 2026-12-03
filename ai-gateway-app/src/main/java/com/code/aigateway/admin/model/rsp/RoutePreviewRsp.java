package com.code.aigateway.admin.model.rsp;

import com.code.aigateway.core.trace.TraceDetails;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 全链路路由预览与假设故障推演响应对象
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class RoutePreviewRsp {

    /** 推演模式：READ_ONLY / WHAT_IF */
    private String previewMode;

    /** 快照是否已加载 */
    private boolean snapshotLoaded;

    /** 运行时快照版本 */
    private Long snapshotVersion;

    /** 运行时快照来源 */
    private String snapshotSource;

    /** 请求协议（规范化） */
    private String requestProtocol;

    /** 请求模型名 */
    private String requestedModel;

    /** 是否流式 */
    private boolean stream;

    /** 是否启用思考 */
    private Boolean thinkingEnabled;

    /** 思考深度描述 */
    private String thinkingDepth;

    /** 预期最终状态：SUCCESS / ERROR / REJECTED */
    private String overallStatus;

    /** 预期终止阶段：AUTH / QUOTA / RATE_LIMIT / ROUTING / FAILOVER / UPSTREAM / STREAMING */
    private String terminalStage;

    /** 预期错误码 */
    private String errorCode;

    /** 预期错误信息 */
    private String errorMessage;

    /** 最终预期命中的提供商编码 */
    private String finalProviderCode;

    /** 最终预期命中的提供商类型 */
    private String finalProviderType;

    /** 最终预期命中的目标模型 */
    private String finalTargetModel;

    /** 请求解析摘要（方便 RAW_JSON 模式核对解析出的特征） */
    private ParsedRequestSummary parsedRequest;

    /** 与真实请求日志完全一致的全链路追踪结构 */
    private TraceDetails traceDetails;

    /** 每个进入执行链候选的 API Key 池预览 */
    private List<CandidateKeyPoolPreview> keyPoolPreviews;

    /** 生效的 What-If 故障数量 */
    private int activeFaultCount;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ParsedRequestSummary {
        private String model;
        private String protocol;
        private boolean stream;
        private int messageCount;
        private int toolCount;
        private boolean hasVision;
        private boolean hasReasoning;
        private boolean jsonOutput;
        private Integer n;
        private int estimatedInputTokens;
        private Integer requestedOutputTokens;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class CandidateKeyPoolPreview {
        private int index;
        private String providerCode;
        private String targetModel;
        private String strategy;
        private String selectionReason;
        private int totalKeys;
        private String initialKeyMasked;
        private String initialKeyRemark;
        private List<KeyItem> keys;
        /** 429 降级顺序说明；RANDOM 策略下真实为随机选择，不标降级序号 */
        private String degradationOrderNote;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class KeyItem {
        private long id;
        private String masked;
        private String remark;
        private int weight;
        private int sortOrder;
        /** 权重百分比（仅 RANDOM 策略有值） */
        private Double weightPercent;
        /** 是否预计首选 */
        private boolean initialSelected;
        /** 429 降级次序（1 开始，0 或 null 表示首选或超出最大 5 次降级上限） */
        private Integer degradationOrder;
    }
}
