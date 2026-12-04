package com.code.aigateway.core.stats;

import com.code.aigateway.core.trace.TraceDetails;
import com.code.aigateway.sdk.model.ProtocolType;
import com.code.aigateway.core.router.RouteResult;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 当前请求的统计上下文
 * <p>
 * 通过 WebFilter 写入 ServerWebExchange attributes，供 Controller、Service、异常处理器共享。
 * </p>
 */
@Getter
@Setter
public class RequestStatsContext {

    /** exchange attribute key */
    public static final String ATTRIBUTE_KEY = RequestStatsContext.class.getName();

    /** 请求开始时间（毫秒） */
    private long startTimeMs;

    /** 来源 IP */
    private String sourceIp;

    /** 请求链路追踪 ID */
    private String correlationId;

    /** 请求路径 */
    private String requestPath;

    /** HTTP 方法 */
    private String httpMethod;

    /** 统计请求信息（协议无关接口） */
    private StatsRequestInfo requestInfo;

    /** 响应协议类型（由 controller 设置） */
    private ProtocolType responseProtocol;

    /** 路由结果，成功路由后填充 */
    private RouteResult routeResult;

    /** API Key 配置 ID */
    private Long apiKeyConfigId;

    /** API Key 前缀（脱敏） */
    private String apiKeyPrefix;

    /** API Key SHA-256 哈希（运行时临时用于 TPM 限流记账，不持久化） */
    private transient String apiKeyHash;

    /** 本次请求使用的提供商 API Key（脱敏，前8后4） */
    private String providerApiKeyMasked;

    /** 本次请求使用的 provider_api_key 记录 ID，用于日志查询时关联备注 */
    private Long providerKeyId;

    /** 鉴权状态：DISABLED / PASSED / FAILED */
    private String authStatus;

    /** 是否命中限流 */
    private Boolean rateLimitTriggered;

    /** 限流原因 */
    private String rateLimitReason;

    /** 候选路由数 */
    private Integer candidateCount;

    /** 候选尝试次数（线程安全累加） */
    @Getter(AccessLevel.NONE)
    private final AtomicInteger attemptCount = new AtomicInteger(0);

    /** Failover 次数（线程安全累加） */
    @Getter(AccessLevel.NONE)
    private final AtomicInteger failoverCount = new AtomicInteger(0);

    /** 熔断打开跳过次数（线程安全累加） */
    @Getter(AccessLevel.NONE)
    private final AtomicInteger circuitOpenSkippedCount = new AtomicInteger(0);

    /** 重试次数（线程安全累加） */
    @Getter(AccessLevel.NONE)
    private final AtomicInteger retryCount = new AtomicInteger(0);

    /** 最终提供商编码 */
    private String finalProviderCode;

    /** 最终提供商类型 */
    private String finalProviderType;

    /** 最终目标模型 */
    private String finalTargetModel;

    /** 上游 HTTP 状态码 */
    private Integer upstreamHttpStatus;

    /** 上游错误类型 */
    private String upstreamErrorType;

    /** 链路终止阶段：AUTH / RATE_LIMIT / ROUTING / FAILOVER / UPSTREAM / STREAMING / UNKNOWN */
    private String terminalStage;

    /** 是否开启思考 */
    private Boolean thinkingEnabled;

    /** 思考深度（budgetTokens或effort） */
    private String thinkingDepth;

    /** 是否映射思考（ReasoningSemanticMapper） */
    private Boolean thinkingMapped;

    /** 首token响应时间（毫秒） */
    private Long firstTokenLatencyMs;

    /** 详细链路追踪信息（JSON格式） */
    private String traceDetailsJson;

    /** 链路追踪详情对象（运行时临时使用，不持久化） */
    private transient TraceDetails traceDetails;

    /** 当前候选尝试期间采集到的 Key 降级事件缓冲区（按候选开始时清空、结束时归档到 CandidateAttempt） */
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private final transient List<TraceDetails.KeyDegradationEvent> currentAttemptKeyDegradations =
            Collections.synchronizedList(new ArrayList<>());

    /** 当前候选尝试期间采集到的退避重试事件缓冲区 */
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private final transient List<TraceDetails.RetryEvent> currentAttemptRetryEvents =
            Collections.synchronizedList(new ArrayList<>());

    /** 重置单候选事件缓冲区（开始尝试新候选前调用） */
    public void resetCurrentAttemptEvents() {
        currentAttemptKeyDegradations.clear();
        currentAttemptRetryEvents.clear();
    }

    /** 追加一次同 Provider 429 Key 降级事件 */
    public void recordKeyDegradation(TraceDetails.KeyDegradationEvent event) {
        if (event != null) {
            currentAttemptKeyDegradations.add(event);
        }
    }

    /** 追加一次指数退避重试事件 */
    public void recordRetryEvent(TraceDetails.RetryEvent event) {
        if (event != null) {
            currentAttemptRetryEvents.add(event);
        }
    }

    /** 获取当前候选已记录的 Key 降级事件快照 */
    public List<TraceDetails.KeyDegradationEvent> snapshotCurrentKeyDegradations() {
        synchronized (currentAttemptKeyDegradations) {
            return currentAttemptKeyDegradations.isEmpty() ? null : new ArrayList<>(currentAttemptKeyDegradations);
        }
    }

    /** 获取当前候选已记录的重试事件快照 */
    public List<TraceDetails.RetryEvent> snapshotCurrentRetryEvents() {
        synchronized (currentAttemptRetryEvents) {
            return currentAttemptRetryEvents.isEmpty() ? null : new ArrayList<>(currentAttemptRetryEvents);
        }
    }

    /** 获取或创建 TraceDetails 实例 */
    public TraceDetails getOrCreateTraceDetails() {
        if (traceDetails == null) {
            traceDetails = new TraceDetails();
        }
        return traceDetails;
    }

    /** 入站请求中允许透传到上游的协议头（运行时临时使用，不持久化）。键为小写 header 名。 */
    @Setter(AccessLevel.NONE)
    private final transient Map<String, String> inboundHeaders = new ConcurrentHashMap<>();

    /** 记录一个需要透传到上游的入站协议头。 */
    public void setInboundHeader(String name, String value) {
        if (name != null && value != null && !value.isBlank()) {
            inboundHeaders.put(name.toLowerCase(), value);
        }
    }

    /** 读取一个入站协议头，不存在时返回 null。 */
    public String getInboundHeader(String name) {
        return name == null ? null : inboundHeaders.get(name.toLowerCase());
    }

    /** 是否已经完成过一次统计采集，使用 AtomicBoolean 保证线程安全 */
    private final AtomicBoolean collected = new AtomicBoolean(false);

    /**
     * 原子地标记当前请求已经完成统计采集。
     *
     * @return true 表示本次成功占位，false 表示之前已采集过
     */
    public boolean tryMarkCollected() {
        return collected.compareAndSet(false, true);
    }

    /**
     * 计算当前请求已消耗的时间（毫秒）
     */
    public long elapsedMs() {
        return Math.max(0L, System.currentTimeMillis() - startTimeMs);
    }

    /**
     * 累加候选尝试次数。
     */
    public void incrementAttemptCount() {
        attemptCount.incrementAndGet();
    }

    /**
     * 累加 Failover 次数。
     */
    public void incrementFailoverCount() {
        failoverCount.incrementAndGet();
    }

    /**
     * 累加熔断跳过次数。
     */
    public void incrementCircuitOpenSkippedCount() {
        circuitOpenSkippedCount.incrementAndGet();
    }

    /**
     * 累加重试次数。
     */
    public void incrementRetryCount() {
        retryCount.incrementAndGet();
    }

    /**
     * 获取候选尝试次数（兼容 Lombok getter）。
     */
    public Integer getAttemptCount() {
        return attemptCount.get();
    }

    /**
     * 获取 Failover 次数。
     */
    public Integer getFailoverCount() {
        return failoverCount.get();
    }

    /**
     * 获取熔断跳过次数。
     */
    public Integer getCircuitOpenSkippedCount() {
        return circuitOpenSkippedCount.get();
    }

    /**
     * 获取重试次数。
     */
    public Integer getRetryCount() {
        return retryCount.get();
    }
}
