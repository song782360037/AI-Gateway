package com.code.aigateway.core.runtime;

import com.code.aigateway.admin.service.RuntimeConfigRefreshService;
import com.code.aigateway.core.router.RoutingConfigSnapshot;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 多实例运行时配置同步调度器。
 * <p>
 * 解决多节点部署时“A 节点修改配置后仅 A 节点刷新本地快照，B 节点一直用旧快照”的配置漂移问题：
 * 定期轻量读取 Redis 中的 {@code KEY_CONFIG_VERSION} 与 {@code KEY_DIRTY_FLAG}，
 * 发现远端版本高于本地快照或存在脏标记时，自动触发从 DB 重载最新配置（包含解密后的明文 Key）。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RuntimeConfigSyncScheduler {

    private final RoutingSnapshotHolder routingSnapshotHolder;
    private final RedisRoutingCacheService redisRoutingCacheService;
    private final RuntimeConfigRefreshService runtimeConfigRefreshService;

    @Value("${gateway.runtime-sync.enabled:true}")
    private boolean enabled;

    @Scheduled(fixedDelayString = "${gateway.runtime-sync.poll-interval-ms:5000}",
            initialDelayString = "${gateway.runtime-sync.initial-delay-ms:10000}")
    public void syncIfBehind() {
        if (!enabled) {
            return;
        }
        try {
            RoutingConfigSnapshot local = routingSnapshotHolder.get();
            Long remoteVersion = redisRoutingCacheService.getVersion();
            boolean dirty = routingSnapshotHolder.isDirty() || redisRoutingCacheService.isDirty();

            boolean behind = local == null
                    || (remoteVersion != null && remoteVersion > local.getVersion());
            if (!behind && !dirty) {
                return;
            }
            log.info("[多实例配置同步] 检测到配置变更，触发重载: localVersion={}, remoteVersion={}, dirty={}",
                    local != null ? local.getVersion() : null, remoteVersion, dirty);
            runtimeConfigRefreshService.reloadFromDb("multi-node-sync");
        } catch (Exception ex) {
            log.warn("[多实例配置同步] 同步检测异常: {}", ex.getMessage());
        }
    }
}
