package com.code.aigateway.admin.model.rsp;

import com.code.aigateway.core.trace.TraceDetails;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 路由预览页面辅助选项（模型建议、通道、网关 API Key、当前熔断中的通道等）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class RoutePreviewOptionsRsp {

    private boolean snapshotLoaded;
    private Long snapshotVersion;
    private String snapshotSource;
    private boolean authEnabled;
    private boolean rateLimitEnabled;
    private boolean circuitBreakerEnabled;
    private int defaultMaxRetries;
    private List<ModelOption> models;
    private List<ProviderOption> providers;
    private List<ApiKeyOption> apiKeys;
    private List<OpenCircuitItem> openCircuits;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ModelOption {
        /** 模型名或模式 */
        private String value;
        /** 分类：AUTO / EXACT / GLOB / REGEX / SUPPORTED */
        private String category;
        /** 辅助说明 */
        private String hint;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ProviderOption {
        private String providerCode;
        private String providerType;
        private int priority;
        private String keySelectionStrategy;
        private int keyCount;
        /** 是否无需 API Key（authMode=NONE） */
        private boolean noAuth;
        private List<String> supportedProtocols;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ApiKeyOption {
        private Long id;
        private String name;
        private String keyPrefix;
        private String status;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class OpenCircuitItem {
        private String providerCode;
        private String targetModel;
        private TraceDetails.CircuitBreakerInfo diagnostics;
    }
}
