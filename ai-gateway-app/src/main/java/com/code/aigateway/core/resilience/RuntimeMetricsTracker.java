package com.code.aigateway.core.resilience;

import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 运行时通道性能与可靠性追踪器（EWMA 滑动指数加权平均）。
 * <p>
 * 借鉴 OpenRouter / Portkey / TensorZero 的动态评分理念：
 * 按 {@code providerCode:model} 维度追踪最近请求的 EWMA 延迟（优先 TTFT，其次总耗时）与 EWMA 成功率，
 * 为 {@code AutoRouteScorer} 提供实时动态修正信号，使故障或高延迟通道自动降权。
 * </p>
 */
@Component
public class RuntimeMetricsTracker {

    /** EWMA 平滑因子 alpha（近期样本占比 20%） */
    private static final double ALPHA = 0.20;
    /** 达到最小样本数后才参与动态评分修正，避免冷启动噪声 */
    private static final long MIN_SAMPLES = 5L;
    /** 指标过期时间（10 分钟无流量后自动失效，恢复静态评分） */
    private static final long STALE_TTL_MS = 10 * 60 * 1000L;
    private static final int MAX_ENTRIES = 2000;

    public record DynamicScoreSnapshot(double latencyScore, double reliabilityScore, long samples) {}

    private static final class MetricsEntry {
        double ewmaLatencyMs;
        double ewmaSuccessRate;
        long samples;
        long lastUpdatedMs;
    }

    private final ConcurrentHashMap<String, MetricsEntry> entries = new ConcurrentHashMap<>();

    /** 记录一次成功调用的延迟（毫秒，流式建议传 TTFT，非流式传总耗时） */
    public void recordSuccess(String providerCode, String targetModel, long latencyMs) {
        if (providerCode == null || targetModel == null || latencyMs < 0) {
            return;
        }
        update(providerCode + ":" + targetModel, Math.max(1L, latencyMs), 1.0);
    }

    /** 记录一次失败调用（仅记录上游故障，不记录客户端参数错） */
    public void recordFailure(String providerCode, String targetModel) {
        if (providerCode == null || targetModel == null) {
            return;
        }
        update(providerCode + ":" + targetModel, -1L, 0.0);
    }

    /**
     * 获取当前实时评分快照（0~100 分制）；样本不足或数据已过期时返回 null。
     */
    public DynamicScoreSnapshot getSnapshot(String providerCode, String targetModel) {
        if (providerCode == null || targetModel == null) {
            return null;
        }
        MetricsEntry entry = entries.get(providerCode + ":" + targetModel);
        if (entry == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        synchronized (entry) {
            if (entry.samples < MIN_SAMPLES || (now - entry.lastUpdatedMs) > STALE_TTL_MS) {
                return null;
            }
            double reliabilityScore = Math.max(0.0, Math.min(100.0, entry.ewmaSuccessRate * 100.0));
            // 延迟映射为 0~100 分：<=500ms 满分 100，每增加 150ms 降 1 分，>=15500ms 为 0 分
            double latencyScore = entry.ewmaLatencyMs <= 0
                    ? 50.0
                    : Math.max(0.0, Math.min(100.0, 100.0 - Math.max(0.0, entry.ewmaLatencyMs - 500.0) / 150.0));
            return new DynamicScoreSnapshot(latencyScore, reliabilityScore, entry.samples);
        }
    }

    public void cleanupStaleProviders(Set<String> activeProviders) {
        if (activeProviders == null) {
            return;
        }
        entries.keySet().removeIf(k -> {
            int sep = k.indexOf(':');
            return sep <= 0 || !activeProviders.contains(k.substring(0, sep));
        });
    }

    private void update(String key, long latencyMs, double successSample) {
        long now = System.currentTimeMillis();
        if (entries.size() >= MAX_ENTRIES && !entries.containsKey(key)) {
            entries.entrySet().removeIf(e -> (now - e.getValue().lastUpdatedMs) > STALE_TTL_MS);
        }
        MetricsEntry entry = entries.computeIfAbsent(key, ignored -> new MetricsEntry());
        synchronized (entry) {
            if (entry.samples == 0 || (now - entry.lastUpdatedMs) > STALE_TTL_MS) {
                entry.ewmaSuccessRate = successSample;
                entry.ewmaLatencyMs = latencyMs > 0 ? latencyMs : 0;
                entry.samples = 1;
            } else {
                entry.ewmaSuccessRate = ALPHA * successSample + (1.0 - ALPHA) * entry.ewmaSuccessRate;
                if (latencyMs > 0) {
                    entry.ewmaLatencyMs = entry.ewmaLatencyMs <= 0
                            ? latencyMs
                            : ALPHA * latencyMs + (1.0 - ALPHA) * entry.ewmaLatencyMs;
                }
                entry.samples++;
            }
            entry.lastUpdatedMs = now;
        }
    }
}
