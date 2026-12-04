package com.code.aigateway.admin.controller;

import com.code.aigateway.admin.service.RuntimeConfigRefreshService;
import com.code.aigateway.common.result.R;
import com.code.aigateway.core.resilience.CircuitBreakerManager;
import com.code.aigateway.core.router.RoutingConfigSnapshot;
import com.code.aigateway.core.runtime.RedisRoutingCacheService;
import com.code.aigateway.core.runtime.RoutingSnapshotHolder;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 运行时配置管理接口（全链路异步化，避免在 Netty EventLoop 执行阻塞 JDBC/Redis 调用）
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/admin/runtime-config")
public class RuntimeConfigController {

    private final RuntimeConfigRefreshService runtimeConfigRefreshService;
    private final RoutingSnapshotHolder routingSnapshotHolder;
    private final RedisRoutingCacheService redisRoutingCacheService;
    private final CircuitBreakerManager circuitBreakerManager;

    /**
     * 手动复位指定 Provider 或 Provider+Model 的熔断器（恢复被误熔断的通道）
     */
    @PostMapping("/circuit-breaker/reset")
    public Mono<R<Boolean>> resetCircuitBreaker(@RequestParam String providerCode,
                                                @RequestParam(required = false) String model) {
        return Mono.fromCallable(() -> {
            if (model != null && !model.isBlank()) {
                circuitBreakerManager.resetCircuit(providerCode, model);
            } else {
                circuitBreakerManager.resetProviderCircuits(providerCode);
            }
            return R.ok(true);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 手动全量重载运行时配置
     */
    @PostMapping("/reload")
    public Mono<R<Boolean>> reload() {
        return Mono.fromCallable(() -> R.ok(runtimeConfigRefreshService.reloadFromDb("admin-manual")))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 查看当前运行时状态
     */
    @GetMapping("/status")
    public Mono<R<Map<String, Object>>> status() {
        return Mono.fromCallable(() -> {
            RoutingConfigSnapshot snapshot = routingSnapshotHolder.get();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("hasSnapshot", snapshot != null);
            result.put("dirty", routingSnapshotHolder.isDirty() || redisRoutingCacheService.isDirty());

            if (snapshot != null) {
                result.put("version", snapshot.getVersion());
                result.put("source", snapshot.getSource());
                result.put("createdAt", Instant.ofEpochMilli(snapshot.getCreatedAt()).toString());
                result.put("aliasCount", snapshot.getCandidatesMapSize());
                result.put("providerCount", snapshot.getProviderMap().size());
            }
            Long remoteVersion = redisRoutingCacheService.getVersion();
            if (remoteVersion != null) {
                result.put("remoteVersion", remoteVersion);
            }
            return R.ok(result);
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
