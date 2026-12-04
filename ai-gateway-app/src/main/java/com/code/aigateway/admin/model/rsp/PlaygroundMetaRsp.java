package com.code.aigateway.admin.model.rsp;

import com.code.aigateway.core.stats.RequestStatsContext;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Playground 请求的路由归因信息：命中的 Provider / 目标模型 / Key 与治理计数。
 * <p>在流结束后从 {@link RequestStatsContext} 读取，此时各计数已终态。</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PlaygroundMetaRsp {

    /** 链路追踪 ID，可用于在请求日志中定位本次请求 */
    private String requestId;

    private String providerCode;

    private String providerType;

    private String targetModel;

    /** 脱敏后的上游 API Key（前8后4） */
    private String providerApiKeyMasked;

    private Long providerKeyId;

    private Integer candidateCount;

    private Integer attemptCount;

    private Integer failoverCount;

    private Integer retryCount;

    private Integer circuitOpenSkippedCount;

    private Long firstTokenLatencyMs;

    private long durationMs;

    public static PlaygroundMetaRsp from(RequestStatsContext context, String requestId) {
        PlaygroundMetaRsp meta = new PlaygroundMetaRsp();
        meta.setRequestId(requestId);
        if (context != null) {
            meta.setProviderCode(context.getFinalProviderCode());
            meta.setProviderType(context.getFinalProviderType());
            meta.setTargetModel(context.getFinalTargetModel());
            meta.setProviderApiKeyMasked(context.getProviderApiKeyMasked());
            meta.setProviderKeyId(context.getProviderKeyId());
            meta.setCandidateCount(context.getCandidateCount());
            meta.setAttemptCount(context.getAttemptCount());
            meta.setFailoverCount(context.getFailoverCount());
            meta.setRetryCount(context.getRetryCount());
            meta.setCircuitOpenSkippedCount(context.getCircuitOpenSkippedCount());
            meta.setFirstTokenLatencyMs(context.getFirstTokenLatencyMs());
            meta.setDurationMs(context.elapsedMs());
        }
        return meta;
    }
}
