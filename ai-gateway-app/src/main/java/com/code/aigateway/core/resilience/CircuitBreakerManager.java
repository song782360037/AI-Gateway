package com.code.aigateway.core.resilience;

import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.core.trace.TraceDetails;
import com.code.aigateway.sdk.error.ErrorCode;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.circuitbreaker.event.CircuitBreakerOnErrorEvent;
import io.github.resilience4j.circuitbreaker.event.CircuitBreakerOnSlowCallRateExceededEvent;
import io.github.resilience4j.circuitbreaker.event.CircuitBreakerOnFailureRateExceededEvent;
import io.github.resilience4j.circuitbreaker.event.CircuitBreakerOnStateTransitionEvent;
import io.github.resilience4j.core.registry.RegistryEventConsumer;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 熔断器管理器
 * <p>
 * 为每个 AI Provider 的每个模型维护独立的熔断器实例。
 * 基于 resilience4j CircuitBreakerRegistry 动态创建和管理。
 * 熔断维度：providerCode + model（如 openai-main:gpt-4），
 * 避免单个模型失败导致同一 Provider 下所有模型被熔断。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CircuitBreakerManager {

    private static final String KEY_SEPARATOR = ":";

    /** disabled 实例的前缀，避免被聚合查询误计 */
    private static final String DISABLED_PREFIX = "_disabled_";

    private final GatewayProperties gatewayProperties;
    private CircuitBreakerRegistry registry;

    /** providerCode:model -> 最近熔断事件诊断状态（仅内存） */
    private final ConcurrentHashMap<String, CircuitDiagnosticState> diagnosticStates = new ConcurrentHashMap<>();

    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    @PostConstruct
    public void init() {
        GatewayProperties.CircuitBreakerProperties props = gatewayProperties.getCircuitBreaker();
        io.github.resilience4j.circuitbreaker.CircuitBreakerConfig config;

        if (props != null && props.isEnabled()) {
            config = io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.custom()
                    // 仅将上游健康故障计入熔断；客户端参数错/404/权限/上下文超限不计入，防止恶意或坏请求误杀健康通道
                    .ignoreException(CircuitBreakerManager::isNonHealthFailure)
                    .slidingWindowSize(props.getSlidingWindowSize())
                    .failureRateThreshold(props.getFailureRateThreshold())
                    .slowCallDurationThreshold(java.time.Duration.ofMillis(props.getSlowCallDurationMs()))
                    .slowCallRateThreshold(props.getSlowCallRateThreshold())
                    .waitDurationInOpenState(java.time.Duration.ofMillis(props.getWaitDurationInOpenStateMs()))
                    .permittedNumberOfCallsInHalfOpenState(props.getPermittedNumberOfCallsInHalfOpenState())
                    .minimumNumberOfCalls(props.getMinimumNumberOfCalls())
                    .build();
        } else {
            config = io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.ofDefaults();
        }

        // 通过 RegistryEventConsumer 在每个熔断器创建时注册事件监听
        registry = CircuitBreakerRegistry.of(config, List.of(new RegistryEventConsumer<>() {
            @Override
            public void onEntryAddedEvent(io.github.resilience4j.core.registry.EntryAddedEvent<CircuitBreaker> event) {
                registerListeners(event.getAddedEntry());
            }

            @Override
            public void onEntryRemovedEvent(io.github.resilience4j.core.registry.EntryRemovedEvent<CircuitBreaker> event) {
                // 无需处理
            }

            @Override
            public void onEntryReplacedEvent(io.github.resilience4j.core.registry.EntryReplacedEvent<CircuitBreaker> event) {
                registerListeners(event.getNewEntry());
            }
        }));

        if (meterRegistry != null) {
            TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry).bindTo(meterRegistry);
        }

        log.info("[熔断器] 初始化完成，熔断维度: provider+model，配置: slidingWindowSize={}, failureRateThreshold={}%, metricsBound={}",
                config.getSlidingWindowSize(), config.getFailureRateThreshold(), meterRegistry != null);
    }

    /**
     * 构建复合 key：providerCode:model
     */
    private String buildKey(String providerCode, String model) {
        return providerCode + KEY_SEPARATOR + model;
    }

    /**
     * 获取或创建指定 provider+model 的熔断器
     *
     * @param providerCode Provider 编码（如 openai-main）
     * @param model        目标模型名（如 gpt-4）
     * @return 熔断器实例
     */
    public CircuitBreaker getOrCreate(String providerCode, String model) {
        GatewayProperties.CircuitBreakerProperties props = gatewayProperties.getCircuitBreaker();
        if (props == null || !props.isEnabled()) {
            // 使用独立前缀，避免被 isAnyCircuitOpen/getProviderSummary 聚合误计
            return registry.circuitBreaker(DISABLED_PREFIX + buildKey(providerCode, model),
                    io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.custom()
                            .ignoreException(CircuitBreakerManager::isNonHealthFailure)
                            .slidingWindowSize(1)
                            .failureRateThreshold(100)
                            .build());
        }
        String key = buildKey(providerCode, model);
        if (registry.find(key).isEmpty()) {
            evictIfOverLimit(props.getMaxRegistryEntries());
        }
        return registry.circuitBreaker(key);
    }

    /** 防止透传模式传入海量随机模型名导致 CircuitBreakerRegistry 无限增长 OOM */
    private void evictIfOverLimit(int maxEntries) {
        int limit = maxEntries > 0 ? maxEntries : 2000;
        var all = registry.getAllCircuitBreakers();
        if (all.size() < limit) {
            return;
        }
        int toRemove = Math.max(1, all.size() - limit + Math.max(1, limit / 10));
        int removed = 0;
        for (CircuitBreaker cb : all) {
            if (removed >= toRemove) {
                break;
            }
            if (cb.getState() == CircuitBreaker.State.CLOSED) {
                registry.remove(cb.getName());
                diagnosticStates.remove(cb.getName());
                removed++;
            }
        }
        if (removed > 0) {
            log.info("[熔断器] 注册表条目达上限({})，已驱逐 {} 个 CLOSED 熔断器防内存泄漏", limit, removed);
        }
    }

    /**
     * 检查指定 provider+model 的熔断器是否打开
     */
    public boolean isCircuitOpen(String providerCode, String model) {
        GatewayProperties.CircuitBreakerProperties props = gatewayProperties.getCircuitBreaker();
        if (props == null || !props.isEnabled()) {
            return false;
        }
        CircuitBreaker cb = registry.find(buildKey(providerCode, model)).orElse(null);
        if (cb == null) {
            return false;
        }
        return cb.getState() == CircuitBreaker.State.OPEN;
    }

    /**
     * 判断是否为非上游健康故障（不应计入熔断器失败率）。
     * 客户端参数错误、404 资源不存在、上下文超限、网关自身鉴权/限流均不反映上游服务宕机。
     */
    private static boolean isNonHealthFailure(Throwable error) {
        if (!(error instanceof GatewayException ge) || ge.getErrorCode() == null) {
            return false;
        }
        return switch (ge.getErrorCode()) {
            case INVALID_REQUEST,
                 AUTH_FAILED,
                 MODEL_NOT_FOUND,
                 CAPABILITY_NOT_SUPPORTED,
                 RATE_LIMITED,
                 CONTEXT_LENGTH_EXCEEDED,
                 PROVIDER_BAD_REQUEST,
                 PROVIDER_RESOURCE_NOT_FOUND -> true;
            default -> false;
        };
    }

    /**
     * 获取指定 provider+model 的熔断器状态描述
     */
    public String getState(String providerCode, String model) {
        CircuitBreaker cb = registry.find(buildKey(providerCode, model)).orElse(null);
        if (cb == null) {
            return "CLOSED";
        }
        return cb.getState().name();
    }

    /**
     * 获取指定 provider+model 的熔断器指标
     */
    public CircuitBreaker.Metrics getMetrics(String providerCode, String model) {
        CircuitBreaker cb = registry.find(buildKey(providerCode, model)).orElse(null);
        if (cb == null) {
            return null;
        }
        return cb.getMetrics();
    }

    /**
     * 重置指定 Provider 下所有模型的熔断器状态为 CLOSED。
     * <p>
     * 适用于优先级变更后需要主动恢复的场景：当管理员将某个 Provider
     * 提升为最高优先级时，可调用此方法清除该 Provider 历史遗留的熔断状态，
     * 使其能立即接受新请求而非等待半开探测周期。
     * </p>
     *
     * @param providerCode Provider 编码
     * @return 重置的熔断器数量
     */
    public long resetProviderCircuits(String providerCode) {
        long resetCount = 0;
        for (CircuitBreaker cb : registry.getAllCircuitBreakers()) {
            if (isCircuitBreakerOfProvider(cb.getName(), providerCode)
                    && cb.getState() != CircuitBreaker.State.CLOSED) {
                cb.reset();
                diagnosticStates.remove(cb.getName());
                resetCount++;
                log.info("[熔断器] 手动重置 provider+model={}, 状态 -> CLOSED", cb.getName());
            }
        }
        return resetCount;
    }

    /**
     * 重置指定 provider+model 的熔断器状态为 CLOSED。
     *
     * @param providerCode Provider 编码
     * @param model        目标模型名
     * @return true 表示重置成功（熔断器存在且非 CLOSED），false 表示无需重置
     */
    public boolean resetCircuit(String providerCode, String model) {
        String key = buildKey(providerCode, model);
        CircuitBreaker cb = registry.find(key).orElse(null);
        if (cb == null || cb.getState() == CircuitBreaker.State.CLOSED) {
            return false;
        }
        cb.reset();
        diagnosticStates.remove(key);
        log.info("[熔断器] 手动重置 provider+model={}, 状态 -> CLOSED", cb.getName());
        return true;
    }

    /**
     * 获取指定 provider+model 的熔断器完整诊断信息，供链路追踪和路由预览展示。
     */
    public TraceDetails.CircuitBreakerInfo getDiagnostics(String providerCode, String model) {
        GatewayProperties.CircuitBreakerProperties props = gatewayProperties.getCircuitBreaker();
        if (props == null || !props.isEnabled()) {
            return TraceDetails.CircuitBreakerInfo.builder()
                    .state("DISABLED")
                    .triggerReason("熔断器未启用")
                    .build();
        }
        String key = buildKey(providerCode, model);
        CircuitBreaker cb = registry != null ? registry.find(key).orElse(null) : null;
        long waitMs = props.getWaitDurationInOpenStateMs();
        if (cb == null) {
            return TraceDetails.CircuitBreakerInfo.builder()
                    .state("CLOSED")
                    .failureRate(-1f)
                    .failureRateThreshold(props.getFailureRateThreshold())
                    .slowCallRate(-1f)
                    .slowCallRateThreshold(props.getSlowCallRateThreshold())
                    .bufferedCalls(0)
                    .failedCalls(0)
                    .slowCalls(0)
                    .minimumNumberOfCalls(props.getMinimumNumberOfCalls())
                    .waitDurationInOpenStateMs(waitMs)
                    .build();
        }

        CircuitBreaker.Metrics metrics = cb.getMetrics();
        CircuitDiagnosticState diag = diagnosticStates.get(key);
        Long remainingOpenMs = null;
        if (cb.getState() == CircuitBreaker.State.OPEN && diag != null && diag.openedAtMs > 0) {
            long elapsed = Math.max(0L, System.currentTimeMillis() - diag.openedAtMs);
            remainingOpenMs = Math.max(0L, waitMs - elapsed);
        }

        String triggerReason = buildTriggerReason(cb.getState(), metrics, props, diag, remainingOpenMs);

        return TraceDetails.CircuitBreakerInfo.builder()
                .state(cb.getState().name())
                .failureRate(metrics.getFailureRate())
                .failureRateThreshold(props.getFailureRateThreshold())
                .slowCallRate(metrics.getSlowCallRate())
                .slowCallRateThreshold(props.getSlowCallRateThreshold())
                .bufferedCalls(metrics.getNumberOfBufferedCalls())
                .failedCalls(metrics.getNumberOfFailedCalls())
                .slowCalls(metrics.getNumberOfSlowCalls())
                .minimumNumberOfCalls(props.getMinimumNumberOfCalls())
                .waitDurationInOpenStateMs(waitMs)
                .remainingOpenMs(remainingOpenMs)
                .triggerReason(triggerReason)
                .lastErrorMessage(diag != null ? diag.lastErrorMessage : null)
                .lastErrorTime(diag != null && diag.lastErrorTime > 0 ? diag.lastErrorTime : null)
                .build();
    }

    /**
     * 列出当前处于 OPEN / HALF_OPEN 状态的全部熔断器诊断条目（用于路由预览和监控提示）。
     */
    public List<CircuitStatusEntry> listAbnormalCircuits() {
        GatewayProperties.CircuitBreakerProperties props = gatewayProperties.getCircuitBreaker();
        if (props == null || !props.isEnabled() || registry == null) {
            return List.of();
        }
        java.util.ArrayList<CircuitStatusEntry> list = new java.util.ArrayList<>();
        for (CircuitBreaker cb : registry.getAllCircuitBreakers()) {
            String name = cb.getName();
            if (name.startsWith(DISABLED_PREFIX)) {
                continue;
            }
            if (cb.getState() == CircuitBreaker.State.OPEN || cb.getState() == CircuitBreaker.State.HALF_OPEN) {
                int sep = name.indexOf(KEY_SEPARATOR);
                if (sep > 0 && sep + 1 < name.length()) {
                    String providerCode = name.substring(0, sep);
                    String targetModel = name.substring(sep + 1);
                    list.add(new CircuitStatusEntry(providerCode, targetModel, getDiagnostics(providerCode, targetModel)));
                }
            }
        }
        return list;
    }

    public record CircuitStatusEntry(String providerCode, String targetModel, TraceDetails.CircuitBreakerInfo diagnostics) {}

    /**
     * 清理已不在运行时快照中的 provider+model 诊断状态（仅内存条目，不影响熔断器实例本身）。
     * 在配置刷新导致快照替换后调用，避免已删除的 Provider/模型在内存中无限累积。
     *
     * @param providerCodes 新快照中仍存在的 Provider 编码集合
     * @return 被移除的诊断条目数
     */
    public int retainDiagnostics(java.util.Collection<String> providerCodes) {
        java.util.Set<String> retained = providerCodes != null ? java.util.Set.copyOf(providerCodes) : java.util.Set.of();
        int before = diagnosticStates.size();
        diagnosticStates.keySet().removeIf(name -> {
            if (name.startsWith(DISABLED_PREFIX)) {
                return true;
            }
            int sep = name.indexOf(KEY_SEPARATOR);
            return sep <= 0 || !retained.contains(name.substring(0, sep));
        });
        int removed = before - diagnosticStates.size();
        // 同步清理 CircuitBreakerRegistry 中已下线 Provider 的熔断器实例，彻底消除内存泄漏
        if (registry != null) {
            List<String> staleNames = new java.util.ArrayList<>();
            for (CircuitBreaker cb : registry.getAllCircuitBreakers()) {
                String name = cb.getName();
                if (name.startsWith(DISABLED_PREFIX)) {
                    staleNames.add(name);
                    continue;
                }
                int sep = name.indexOf(KEY_SEPARATOR);
                if (sep <= 0 || !retained.contains(name.substring(0, sep))) {
                    staleNames.add(name);
                }
            }
            for (String stale : staleNames) {
                registry.remove(stale);
            }
        }
        if (removed > 0) {
            log.info("[熔断器] 清理 {} 条已下线 Provider/模型的诊断状态", removed);
        }
        return removed;
    }

    private String buildTriggerReason(CircuitBreaker.State state,
                                      CircuitBreaker.Metrics metrics,
                                      GatewayProperties.CircuitBreakerProperties props,
                                      CircuitDiagnosticState diag,
                                      Long remainingOpenMs) {
        if (state == CircuitBreaker.State.OPEN) {
            StringBuilder sb = new StringBuilder();
            if (diag != null && diag.lastTriggerReason != null) {
                sb.append(diag.lastTriggerReason);
            } else if (metrics.getFailureRate() >= props.getFailureRateThreshold()) {
                sb.append(String.format("失败率 %.1f%% 达到阈值 %.1f%%（窗口 %d 次中 %d 次失败）",
                        metrics.getFailureRate(), props.getFailureRateThreshold(),
                        metrics.getNumberOfBufferedCalls(), metrics.getNumberOfFailedCalls()));
            } else if (metrics.getSlowCallRate() >= props.getSlowCallRateThreshold()) {
                sb.append(String.format("慢调用率 %.1f%% 达到阈值 %.1f%%（窗口 %d 次中 %d 次慢调用）",
                        metrics.getSlowCallRate(), props.getSlowCallRateThreshold(),
                        metrics.getNumberOfBufferedCalls(), metrics.getNumberOfSlowCalls()));
            } else {
                sb.append("熔断器处于打开状态");
            }
            if (remainingOpenMs != null) {
                sb.append("，预计 ").append(Math.max(1L, (remainingOpenMs + 999) / 1000)).append("s 后进入半开探测");
            }
            return sb.toString();
        }
        if (state == CircuitBreaker.State.HALF_OPEN) {
            return String.format("半开探测中（允许 %d 次试探调用）", props.getPermittedNumberOfCallsInHalfOpenState());
        }
        return null;
    }

    /**
     * 获取指定 Provider 的熔断器聚合摘要（单次遍历）
     * <p>
     * 用于健康检查，一次遍历同时计算：是否有任意模型熔断打开、
     * 已打开熔断的模型数、总模型熔断器数。
     * </p>
     * <p>
     * 注意：使用精确匹配而非前缀匹配，避免当一个 providerCode 是另一个的前缀时
     * （如 "openai" 与 "openai-main"）发生跨提供商熔断状态泄漏。
     * </p>
     *
     * @param providerCode Provider 编码
     * @return 聚合摘要，熔断未启用时返回全零的摘要（anyOpen=false）
     */
    public ProviderCircuitSummary getProviderSummary(String providerCode) {
        GatewayProperties.CircuitBreakerProperties props = gatewayProperties.getCircuitBreaker();
        if (props == null || !props.isEnabled()) {
            return ProviderCircuitSummary.EMPTY;
        }

        long totalCount = 0;
        long openCount = 0;

        for (CircuitBreaker cb : registry.getAllCircuitBreakers()) {
            // 精确匹配：提取 CB 名称中的 providerCode 部分，确保不会因前缀重叠导致跨提供商泄漏
            if (isCircuitBreakerOfProvider(cb.getName(), providerCode)) {
                totalCount++;
                if (cb.getState() == CircuitBreaker.State.OPEN) {
                    openCount++;
                }
            }
        }

        return new ProviderCircuitSummary(openCount > 0, openCount, totalCount);
    }

    /**
     * 判断熔断器名称是否属于指定 Provider。
     * <p>
     * CB 名称格式为 "providerCode:model"，需要精确匹配 providerCode 部分，
     * 而非简单的前缀匹配，避免 "openai" 与 "openai-main" 等编码前缀重叠导致误判。
     * 同时排除 disabled 前缀的虚拟熔断器。
     * </p>
     *
     * @param cbName       熔断器注册表中的名称
     * @param providerCode Provider 编码
     * @return 是否属于指定 Provider
     */
    private boolean isCircuitBreakerOfProvider(String cbName, String providerCode) {
        // 跳过 disabled 虚拟熔断器（前缀 "_disabled_"）
        if (cbName.startsWith(DISABLED_PREFIX)) {
            return false;
        }
        // 精确匹配：提取 CB 名称中第一个分隔符之前的 providerCode 部分，与入参严格相等
        // 例如 providerCode="openai" 只匹配 "openai:gpt-4"，不匹配 "openai-main:gpt-4"
        int separatorIndex = cbName.indexOf(KEY_SEPARATOR);
        if (separatorIndex <= 0) {
            return false;
        }
        return cbName.substring(0, separatorIndex).equals(providerCode);
    }

    /**
     * Provider 熔断器聚合摘要
     */
    public record ProviderCircuitSummary(boolean anyOpen, long openCount, long totalCount) {
        /** 熔断未启用时的空摘要 */
        static final ProviderCircuitSummary EMPTY = new ProviderCircuitSummary(false, 0, 0);
    }

    private void onCircuitBreakerError(CircuitBreakerOnErrorEvent event) {
        String name = event.getCircuitBreakerName();
        if (!name.startsWith(DISABLED_PREFIX)) {
            CircuitDiagnosticState state = diagnosticStates.computeIfAbsent(name, k -> new CircuitDiagnosticState());
            state.lastErrorMessage = formatThrowable(event.getThrowable());
            state.lastErrorTime = System.currentTimeMillis();
        }
        log.debug("[熔断器] provider+model={}, 记录一次失败: {}",
                name, event.getThrowable().getMessage());
    }

    private void onFailureRateExceeded(CircuitBreakerOnFailureRateExceededEvent event) {
        String name = event.getCircuitBreakerName();
        if (name.startsWith(DISABLED_PREFIX)) {
            return;
        }
        GatewayProperties.CircuitBreakerProperties props = gatewayProperties.getCircuitBreaker();
        float threshold = props != null ? props.getFailureRateThreshold() : 50.0f;
        CircuitDiagnosticState state = diagnosticStates.computeIfAbsent(name, k -> new CircuitDiagnosticState());
        state.lastTriggerReason = String.format("失败率 %.1f%% 超过阈值 %.1f%%", event.getFailureRate(), threshold);
    }

    private void onSlowCallRateExceeded(CircuitBreakerOnSlowCallRateExceededEvent event) {
        String name = event.getCircuitBreakerName();
        if (name.startsWith(DISABLED_PREFIX)) {
            return;
        }
        GatewayProperties.CircuitBreakerProperties props = gatewayProperties.getCircuitBreaker();
        float threshold = props != null ? props.getSlowCallRateThreshold() : 80.0f;
        CircuitDiagnosticState state = diagnosticStates.computeIfAbsent(name, k -> new CircuitDiagnosticState());
        state.lastTriggerReason = String.format("慢调用率 %.1f%% 超过阈值 %.1f%%", event.getSlowCallRate(), threshold);
    }

    private void onStateTransition(CircuitBreakerOnStateTransitionEvent event) {
        String name = event.getCircuitBreakerName();
        CircuitBreaker.State toState = event.getStateTransition().getToState();
        if (!name.startsWith(DISABLED_PREFIX)) {
            CircuitDiagnosticState state = diagnosticStates.computeIfAbsent(name, k -> new CircuitDiagnosticState());
            if (toState == CircuitBreaker.State.OPEN) {
                state.openedAtMs = System.currentTimeMillis();
            } else if (toState == CircuitBreaker.State.CLOSED) {
                state.openedAtMs = 0L;
                state.lastTriggerReason = null;
            }
        }
        log.warn("[熔断器] provider+model={}, 状态变更: {} -> {}",
                name,
                event.getStateTransition().getFromState(),
                toState);
    }

    private String formatThrowable(Throwable ex) {
        if (ex == null) {
            return null;
        }
        if (ex instanceof GatewayException gw) {
            StringBuilder sb = new StringBuilder();
            if (gw.getUpstreamHttpStatus() != null) {
                sb.append("HTTP ").append(gw.getUpstreamHttpStatus()).append(" ");
            }
            if (gw.getUpstreamErrorType() != null && !gw.getUpstreamErrorType().isBlank()) {
                sb.append("[").append(gw.getUpstreamErrorType()).append("] ");
            }
            String msg = gw.getMessage();
            if (msg != null) {
                sb.append(msg.length() > 160 ? msg.substring(0, 160) + "..." : msg);
            }
            return sb.toString().trim();
        }
        String msg = ex.getMessage();
        if (msg == null || msg.isBlank()) {
            return ex.getClass().getSimpleName();
        }
        return msg.length() > 160 ? msg.substring(0, 160) + "..." : msg;
    }

    /** 为单个熔断器实例注册事件监听器 */
    private void registerListeners(CircuitBreaker cb) {
        cb.getEventPublisher()
                .onError(this::onCircuitBreakerError)
                .onFailureRateExceeded(this::onFailureRateExceeded)
                .onSlowCallRateExceeded(this::onSlowCallRateExceeded)
                .onStateTransition(this::onStateTransition);
    }

    private static final class CircuitDiagnosticState {
        volatile String lastErrorMessage;
        volatile long lastErrorTime;
        volatile long openedAtMs;
        volatile String lastTriggerReason;
    }
}
