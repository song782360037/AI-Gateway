package com.code.aigateway.core.trace;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 请求链路追踪详情
 * <p>
 * 记录每次请求的准入检查、路由决策（命中分支、排序依据、被淘汰候选）、
 * 以及所有候选提供商的执行尝试信息（熔断详情、Key 选择与降级、退避重试、Failover 原因等）。
 * 所有新增字段均为可选且向前兼容，老版本 JSON 可无缝反序列化。
 * </p>
 */
@Data
@NoArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class TraceDetails {

    /** 最终选择的提供商编码 */
    private String finalProviderCode;

    /** 最终选择的目标模型 */
    private String finalTargetModel;

    /** 总尝试次数 */
    private int totalAttempts;

    /** 总Failover次数 */
    private int totalFailovers;

    /** 总重试次数 */
    private int totalRetries;

    /** 熔断跳过次数 */
    private int circuitOpenSkippedCount;

    /** Key 选择策略：ROUND_ROBIN / RANDOM / FALLBACK */
    private String keySelectionStrategy;

    /** Key 选择原因说明（如：轮询第5次、加权随机权重200/500、降级排序号0） */
    private String keySelectionReason;

    /** 准入阶段追踪（鉴权、额度、限流） */
    private AdmissionTrace admission;

    /** 路由决策追踪（命中规则、候选排序、淘汰列表、Auto 画像与评分） */
    private RouteDecisionTrace routeDecision;

    /**
     * 每个候选提供商的尝试记录。
     * <p>
     * 使用 synchronizedList 替代 CopyOnWriteArrayList，因为：
     * 1. 候选数量通常很小（&lt;10），写操作频率低
     * 2. 序列化前需要加锁读取，避免并发修改导致数据不一致
     * 3. CopyOnWriteArrayList 的写操作会复制整个数组，在小数据量下反而开销更大
     * </p>
     */
    private final List<CandidateAttempt> candidateAttempts = Collections.synchronizedList(new ArrayList<>());

    /**
     * 添加候选尝试记录
     */
    public void addCandidateAttempt(CandidateAttempt attempt) {
        candidateAttempts.add(attempt);
    }

    /**
     * 获取候选尝试记录的快照（用于序列化，避免并发修改问题）
     */
    public List<CandidateAttempt> getCandidateAttemptsSnapshot() {
        synchronized (candidateAttempts) {
            return new ArrayList<>(candidateAttempts);
        }
    }

    /**
     * 按候选索引查找已有尝试记录。
     */
    public CandidateAttempt findCandidateAttempt(int index) {
        synchronized (candidateAttempts) {
            return candidateAttempts.stream()
                    .filter(attempt -> attempt.getIndex() == index)
                    .findFirst()
                    .orElse(null);
        }
    }

    /**
     * 生成用于落库/序列化的只读快照：拷贝汇总字段并固定候选尝试列表，
     * 子对象（准入、路由决策、候选尝试）按引用共享，序列化期间不再受后续写入影响。
     */
    public TraceDetails toLogSnapshot() {
        TraceDetails snapshot = new TraceDetails();
        snapshot.setFinalProviderCode(getFinalProviderCode());
        snapshot.setFinalTargetModel(getFinalTargetModel());
        snapshot.setTotalAttempts(getTotalAttempts());
        snapshot.setTotalFailovers(getTotalFailovers());
        snapshot.setTotalRetries(getTotalRetries());
        snapshot.setCircuitOpenSkippedCount(getCircuitOpenSkippedCount());
        snapshot.setKeySelectionStrategy(getKeySelectionStrategy());
        snapshot.setKeySelectionReason(getKeySelectionReason());
        snapshot.setAdmission(getAdmission());
        snapshot.setRouteDecision(getRouteDecision());
        for (CandidateAttempt attempt : getCandidateAttemptsSnapshot()) {
            snapshot.addCandidateAttempt(attempt);
        }
        return snapshot;
    }

    /**
     * 准入阶段追踪（鉴权 / 额度 / 限流）
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class AdmissionTrace {
        /** 是否开启网关鉴权 */
        private Boolean authEnabled;
        /** 鉴权状态：PASSED / FAILED / DISABLED / SKIPPED */
        private String authStatus;
        /** 网关 API Key 脱敏前缀 */
        private String apiKeyPrefix;
        /** 网关 API Key 名称 */
        private String apiKeyName;
        /** 鉴权拒绝原因 */
        private String authRejectReason;
        /** 额度状态：PASSED / EXCEEDED / NOT_CONFIGURED / SKIPPED */
        private String quotaStatus;
        /** 额度检查详情 */
        private String quotaDetail;
        /** 是否开启限流 */
        private Boolean rateLimitEnabled;
        /** 限流状态：PASSED / EXCEEDED / DISABLED / SKIPPED */
        private String rateLimitStatus;
        /** RPM 上限 */
        private Integer rpmLimit;
        /** RPM 剩余 */
        private Long rpmRemaining;
        /** 小时上限 */
        private Integer hourlyLimit;
        /** 小时剩余 */
        private Long hourlyRemaining;
        /** 限流详情 */
        private String rateLimitDetail;
    }

    /**
     * 路由决策追踪
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class RouteDecisionTrace {
        /** 原始请求模型名 */
        private String requestedModel;
        /** 入站协议标识 */
        private String requestProtocol;
        /** 运行时快照版本 */
        private Long snapshotVersion;
        /** 命中路由分支：EXACT / GLOB / REGEX / AUTO / YAML / PASSTHROUGH / FAILED */
        private String branch;
        /** 命中的具体规则（别名 / 通配模式 / 正则 / auto:routeKey / yaml / passthrough） */
        private String matchedRule;
        /** 选择与排序依据说明 */
        private String selectionBasis;
        /** Auto 智能路由请求画像 */
        private AutoProfileSnapshot autoProfile;
        /** 筛选前原始候选总数 */
        private Integer totalRawCandidates;
        /** 通过路由与能力校验的候选执行链（按执行顺序排列） */
        private List<PlannedCandidate> selectedCandidates;
        /** 被提前过滤或淘汰的候选及原因 */
        private List<FilteredCandidate> filteredCandidates;
    }

    /**
     * Auto 智能路由请求画像快照
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class AutoProfileSnapshot {
        /** 以下布尔/数值字段使用包装类型：为 false/0 时按 NON_NULL 语义省略，老版本 JSON 反序列化时为 null */
        private Boolean visionRequired;
        private Boolean toolsRequired;
        private Boolean toolChoiceRequired;
        private Boolean reasoningRequired;
        private Boolean jsonRequired;
        private Boolean streamRequired;
        private Integer estimatedInputTokens;
        private Integer requestedOutputTokens;
        private String complexity;
        private String intent;
    }

    /**
     * Auto 评分明细快照
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class AutoScoreSnapshot {
        private double totalScore;
        private double policyFitScore;
        private double taskFitScore;
        private double capabilityScore;
        private double priorityScore;
        private double reliabilityScore;
        private Integer scoreBias;
    }

    /**
     * 进入执行链的候选规划信息
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class PlannedCandidate {
        private int index;
        private String providerCode;
        private String providerType;
        private String targetModel;
        private Integer priority;
        private Integer weight;
        private Integer rank;
        private AutoScoreSnapshot autoScore;
        private String selectionReason;
        private Integer keyPoolSize;
        private String keySelectionStrategy;
        private String selectedKeyMasked;
        private String selectedKeyRemark;
        private String keySelectionReason;
        private ProtocolTransformInfo protocolTransform;
    }

    /**
     * 被过滤/淘汰的候选记录
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class FilteredCandidate {
        private String providerCode;
        private String providerType;
        private String targetModel;
        /** 淘汰阶段：PROVIDER_DISABLED / NO_API_KEY / PROTOCOL / AUTO_CAPABILITY / AUTO_CAPACITY / CAPABILITY_CHECK */
        private String stage;
        /** 淘汰原因说明 */
        private String reason;
        /** 触发拦截的协议参数（如 n / tools / input） */
        private String param;
    }

    /**
     * 协议转换与适配信息
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ProtocolTransformInfo {
        private boolean sameProtocol;
        private String requestProtocol;
        private String upstreamProtocol;
        private String summary;
        private List<String> notes;
    }

    /**
     * 熔断器诊断信息
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class CircuitBreakerInfo {
        /** 状态：CLOSED / OPEN / HALF_OPEN / DISABLED */
        private String state;
        /** 窗口失败率（百分比，-1 表示样本数不足） */
        private Float failureRate;
        /** 失败率阈值 */
        private Float failureRateThreshold;
        /** 慢调用率（百分比，-1 表示样本数不足） */
        private Float slowCallRate;
        /** 慢调用率阈值 */
        private Float slowCallRateThreshold;
        /** 当前窗口总调用数 */
        private Integer bufferedCalls;
        /** 当前窗口失败数 */
        private Integer failedCalls;
        /** 当前窗口慢调用数 */
        private Integer slowCalls;
        /** 最小样本数 */
        private Integer minimumNumberOfCalls;
        /** 熔断开启等待时长（毫秒） */
        private Long waitDurationInOpenStateMs;
        /** 距离半开探测剩余时长（毫秒） */
        private Long remainingOpenMs;
        /** 触发熔断/状态切换的原因说明 */
        private String triggerReason;
        /** 最近一次失败错误摘要 */
        private String lastErrorMessage;
        /** 最近一次失败时间戳 */
        private Long lastErrorTime;
        /** 是否为 What-If 假设注入 */
        private Boolean simulated;
    }

    /**
     * 同 Provider 内部 Key 降级事件（429 切换备用 Key）
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class KeyDegradationEvent {
        private int step;
        private String fromKeyMasked;
        private String fromKeyRemark;
        private String toKeyMasked;
        private String toKeyRemark;
        private Integer httpStatus;
        private String reason;
        private Long durationMs;
        private Long timestamp;
    }

    /**
     * 指数退避重试事件
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class RetryEvent {
        private int attempt;
        private int maxRetries;
        private String errorCode;
        private Integer httpStatus;
        private String reason;
        /** 名义退避间隔 min(initialIntervalMs * 2^(attempt-1), maxIntervalMs)；Reactor Retry.backoff 默认带 0.5 随机抖动，实际等待约为 0.5x~1.5x */
        private Long baseBackoffMs;
        private Long timestamp;
    }

    /**
     * Failover / 终止判定结论
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class FailoverDecision {
        /** 动作：NONE / SWITCH_NEXT / FAST_FAIL / STREAM_ABORT / ALL_FAILED */
        private String action;
        /** 判定原因 */
        private String reason;
        /** 切换到的下一候选提供商 */
        private String nextProviderCode;
        /** 切换到的下一候选模型 */
        private String nextTargetModel;
    }

    /**
     * 候选提供商尝试记录
     */
    @Data
    @NoArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class CandidateAttempt {

        /** 候选索引（从0开始） */
        private int index;

        /** 提供商编码 */
        private String providerCode;

        /** 提供商类型 */
        private String providerType;

        /** 目标模型 */
        private String targetModel;

        /** 尝试状态：SUCCESS / FAILED / CIRCUIT_OPEN / SKIPPED / STREAMING / STANDBY */
        private String status;

        /** 错误消息 */
        private String errorMessage;

        /** 上游HTTP状态码 */
        private Integer httpStatus;

        /** 上游错误类型 */
        private String errorType;

        /** 重试次数 */
        private int retryCount;

        /** 尝试开始时间（毫秒时间戳） */
        private Long attemptStartTime;

        /** 尝试耗时（毫秒） */
        private Long durationMs;

        /** 初始选中的 Key 脱敏标识 */
        private String selectedKeyMasked;

        /** 初始选中的 Key 备注 */
        private String selectedKeyRemark;

        /** Key 选择策略 */
        private String keySelectionStrategy;

        /** Key 选择原因 */
        private String keySelectionReason;

        /** 协议转换与直通信息 */
        private ProtocolTransformInfo protocolTransform;

        /** 熔断器状态与诊断详情 */
        private CircuitBreakerInfo circuitBreaker;

        /** 同 Provider 的 429 Key 降级记录 */
        private List<KeyDegradationEvent> keyDegradations;

        /** 指数退避重试记录 */
        private List<RetryEvent> retryEvents;

        /** Failover 或中止原因 */
        private FailoverDecision failoverDecision;

        /** 是否为 What-If 假设推演产生 */
        private Boolean simulated;

        public CandidateAttempt(int index, String providerCode, String targetModel) {
            this.index = index;
            this.providerCode = providerCode;
            this.targetModel = targetModel;
        }
    }
}
