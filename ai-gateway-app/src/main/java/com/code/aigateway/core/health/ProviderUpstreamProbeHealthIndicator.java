package com.code.aigateway.core.health;

import com.code.aigateway.admin.model.rsp.ConnectionTestResult;
import com.code.aigateway.admin.service.ProviderConnectionTestService;
import com.code.aigateway.core.router.RoutingConfigSnapshot;
import com.code.aigateway.core.runtime.RoutingSnapshotHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.ReactiveHealthIndicator;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 上游提供商真实连通性探测（零 token 消耗：GET /models 类接口）。
 * <p>
 * 与 {@link ProviderHealthIndicator}（只看本地快照与熔断状态）互补，本指标会真正请求上游，
 * 用于 readiness 探针：所有启用的提供商都不可达时视为 DOWN，部分不可达为 DEGRADED。
 * 结果按提供商缓存 {@code gateway.health.upstream-probe.cache-ttl-seconds} 秒，
 * 并发请求共享同一个进行中的探测，避免健康检查对上游造成探测风暴。
 * </p>
 */
@Slf4j
@Component
public class ProviderUpstreamProbeHealthIndicator implements ReactiveHealthIndicator {

    private static final int PROBE_CONCURRENCY = 4;

    private final RoutingSnapshotHolder routingSnapshotHolder;
    private final ProviderConnectionTestService connectionTestService;
    private final long cacheTtlSeconds;
    private final boolean enabled;

    /** 进行中的探测，按 providerCode 去重 */
    private final Map<String, Mono<ProbeResult>> inFlight = new ConcurrentHashMap<>();
    /** 已完成的探测结果缓存 */
    private final Map<String, CachedProbe> cache = new ConcurrentHashMap<>();

    public ProviderUpstreamProbeHealthIndicator(
            RoutingSnapshotHolder routingSnapshotHolder,
            ProviderConnectionTestService connectionTestService,
            @Value("${gateway.health.upstream-probe.enabled:true}") boolean enabled,
            @Value("${gateway.health.upstream-probe.cache-ttl-seconds:60}") long cacheTtlSeconds) {
        this.routingSnapshotHolder = routingSnapshotHolder;
        this.connectionTestService = connectionTestService;
        this.enabled = enabled;
        this.cacheTtlSeconds = Math.max(1, cacheTtlSeconds);
    }

    @Override
    public Mono<Health> health() {
        if (!enabled) {
            return Mono.just(Health.unknown().withDetail("reason", "upstream probe disabled").build());
        }
        RoutingConfigSnapshot snapshot = routingSnapshotHolder.get();
        if (snapshot == null) {
            return Mono.just(Health.down().withDetail("reason", "routing snapshot not loaded").build());
        }

        Map<String, RoutingConfigSnapshot.ProviderEntry> enabled = snapshot.getProviderMap().entrySet().stream()
                .filter(e -> e.getValue() != null && e.getValue().enabled())
                .collect(LinkedHashMap::new, (m, e) -> m.put(e.getKey(), e.getValue()), LinkedHashMap::putAll);
        if (enabled.isEmpty()) {
            cache.clear();
            return Mono.just(Health.down()
                    .withDetail("reason", "no enabled providers")
                    .withDetail("totalProviders", 0)
                    .build());
        }
        // 清理已删除或已禁用的提供商缓存，避免长周期内存泄漏
        cache.keySet().retainAll(enabled.keySet());

        return reactor.core.publisher.Flux.fromIterable(enabled.keySet())
                .flatMap(code -> probeCached(code).map(r -> Map.entry(code, r)), PROBE_CONCURRENCY)
                .collectList()
                .map(results -> aggregate(results, snapshot));
    }

    private Health aggregate(java.util.List<Map.Entry<String, ProbeResult>> results, RoutingConfigSnapshot snapshot) {
        long reachable = results.stream().filter(e -> e.getValue().success()).count();
        int total = results.size();
        Map<String, Object> details = new LinkedHashMap<>();
        for (Map.Entry<String, ProbeResult> e : results) {
            ProbeResult r = e.getValue();
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("status", r.success() ? "UP" : "DOWN");
            d.put("latencyMs", r.latencyMs());
            d.put("checkedAt", r.checkedAt().toString());
            if (!r.success()) {
                d.put("reason", r.message());
            }
            details.put(e.getKey(), d);
        }

        Health.Builder builder = reachable == 0 ? Health.down()
                : reachable < total ? Health.status("DEGRADED")
                : Health.up();
        return builder
                .withDetail("totalProviders", total)
                .withDetail("reachableProviders", reachable)
                .withDetail("cacheTtlSeconds", cacheTtlSeconds)
                .withDetail("snapshotVersion", snapshot.getVersion())
                .withDetail("providers", details)
                .build();
    }

    /** 命中缓存直接返回；否则发起探测，并让并发调用方共享同一个 Mono */
    private Mono<ProbeResult> probeCached(String providerCode) {
        CachedProbe cached = cache.get(providerCode);
        if (cached != null && cached.isValid(cacheTtlSeconds)) {
            return Mono.just(cached.result);
        }
        Mono<ProbeResult> existing = inFlight.get(providerCode);
        if (existing != null) {
            return existing;
        }
        Mono<ProbeResult> started = probe(providerCode)
                .doFinally(signal -> inFlight.remove(providerCode))
                .cache(Duration.ofSeconds(cacheTtlSeconds));
        Mono<ProbeResult> previous = inFlight.putIfAbsent(providerCode, started);
        return previous != null ? previous : started;
    }

    private Mono<ProbeResult> probe(String providerCode) {
        return Mono.fromCallable(() -> connectionTestService.loadTestContextByProviderCode(providerCode))
                // 配置与 Key 从数据库读取（阻塞），切到弹性线程；探测本身复用连接测试的协议分发逻辑
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(ctx -> {
                    if (ctx == null) {
                        String reason = connectionTestService.getLoadFailureReason();
                        return Mono.just(new ProbeResult(false, 0, reason, Instant.now()));
                    }
                    return connectionTestService.executeTest(ctx)
                            .timeout(Duration.ofSeconds(30))
                            .map(result -> new ProbeResult(result.isSuccess(), result.getLatencyMs(),
                                    result.getErrorMessage(), Instant.now()));
                })
                .onErrorResume(ex -> {
                    log.warn("[上游探测] 提供商 {} 探测异常: {}", providerCode, ex.toString());
                    return Mono.just(new ProbeResult(false, 0, ex.getMessage(), Instant.now()));
                })
                .doOnNext(r -> cache.put(providerCode, new CachedProbe(r, Instant.now())));
    }

    record ProbeResult(boolean success, long latencyMs, String message, Instant checkedAt) {
    }

    private record CachedProbe(ProbeResult result, Instant at) {
        boolean isValid(long ttlSeconds) {
            return Duration.between(at, Instant.now()).getSeconds() < ttlSeconds;
        }
    }
}
