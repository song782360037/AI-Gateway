package com.code.aigateway.core.router;

import com.code.aigateway.core.resilience.KeyHealthTracker;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 提供商 API Key 选择策略组件
 *
 * <p>支持三种策略：轮询（ROUND_ROBIN）、加权随机（RANDOM）、降级（FALLBACK）。
 * 轮询状态使用内存 AtomicInteger，不持久化，重启后重置。</p>
 */
@Slf4j
@Component
public class ProviderKeySelector {

    /** providerCode -> 轮询计数器 */
    private final ConcurrentHashMap<String, AtomicInteger> roundRobinCounters = new ConcurrentHashMap<>();

    @Autowired(required = false)
    private KeyHealthTracker keyHealthTracker;

    public void setKeyHealthTracker(KeyHealthTracker keyHealthTracker) {
        this.keyHealthTracker = keyHealthTracker;
    }

    /**
     * Key 预演/选择结果（含可读说明和 429 降级顺序）
     */
    public record KeySelectionPreview(
            ProviderKeyEntry selected,
            String reason,
            List<ProviderKeyEntry> degradationOrder
    ) {}

    /**
     * 根据策略从 Key 列表中选择一个 Key（自动跳过冷却/隔离 Key，优先选择配额充裕的健康 Key）。
     */
    public ProviderKeyEntry select(String providerCode, List<ProviderKeyEntry> keys, KeySelectionStrategy strategy) {
        return selectWithAffinity(providerCode, keys, strategy, null);
    }

    /**
     * 支持 Prompt Cache 粘性亲和的 Key 选择：
     * 若 {@code preferredKeyId} 存在且当前未处于冷却/隔离期，则优先命中同一 Key 以最大化上游缓存命中率；
     * 否则按健康度分层（充裕健康 > 接近限流健康 > 最早恢复的冷却 Key）执行策略选择。
     */
    public ProviderKeyEntry selectWithAffinity(String providerCode,
                                               List<ProviderKeyEntry> keys,
                                               KeySelectionStrategy strategy,
                                               Long preferredKeyId) {
        if (keys == null || keys.isEmpty()) {
            return null;
        }
        if (keys.size() == 1) {
            return keys.get(0);
        }

        // 1. 若命中粘性亲和 Key 且未冷却，直接复用该 Key（保持 Prompt Cache 命中）
        if (preferredKeyId != null && preferredKeyId > 0) {
            for (ProviderKeyEntry entry : keys) {
                if (entry.id() == preferredKeyId
                        && (keyHealthTracker == null || !keyHealthTracker.isCoolingDown(providerCode, entry.id()))) {
                    return entry;
                }
            }
        }

        // 2. 按实时健康度过滤候选池
        List<ProviderKeyEntry> candidatePool = filterHealthyKeys(providerCode, keys);
        if (candidatePool.size() == 1) {
            return candidatePool.get(0);
        }

        KeySelectionStrategy s = strategy != null ? strategy : KeySelectionStrategy.ROUND_ROBIN;
        return switch (s) {
            case ROUND_ROBIN -> selectRoundRobin(providerCode, candidatePool);
            case RANDOM -> selectWeightedRandom(candidatePool);
            case FALLBACK -> selectFallback(candidatePool);
        };
    }

    /** 过滤出健康可用 Key：优先充裕健康 Key → 其次低压健康 Key → 全部冷却时兜底选最早恢复的 Key */
    private List<ProviderKeyEntry> filterHealthyKeys(String providerCode, List<ProviderKeyEntry> keys) {
        if (keyHealthTracker == null || providerCode == null) {
            return keys;
        }
        List<ProviderKeyEntry> healthy = new ArrayList<>();
        List<ProviderKeyEntry> nearLimit = new ArrayList<>();
        for (ProviderKeyEntry k : keys) {
            if (keyHealthTracker.isCoolingDown(providerCode, k.id())) {
                continue;
            }
            if (keyHealthTracker.isNearLimit(providerCode, k.id())) {
                nearLimit.add(k);
            } else {
                healthy.add(k);
            }
        }
        if (!healthy.isEmpty()) {
            return healthy;
        }
        if (!nearLimit.isEmpty()) {
            return nearLimit;
        }
        // 安全兜底（Safety Override）：所有 Key 均在冷却时选冷却最早到期的 Key，避免全池饿死
        ProviderKeyEntry earliest = keys.stream()
                .min(Comparator.comparingLong(k -> keyHealthTracker.cooldownRemainingMs(providerCode, k.id())))
                .orElse(keys.get(0));
        return List.of(earliest);
    }

    /**
     * 只读预览下一次会选中的 Key（绝不推进轮询计数器，用于预请求查看）。
     */
    public KeySelectionPreview peek(String providerCode, List<ProviderKeyEntry> keys, KeySelectionStrategy strategy) {
        if (keys == null || keys.isEmpty()) {
            return new KeySelectionPreview(null, "无可用 API Key", List.of());
        }
        KeySelectionStrategy s = strategy != null ? strategy : KeySelectionStrategy.ROUND_ROBIN;
        if (keys.size() == 1) {
            ProviderKeyEntry only = keys.get(0);
            return new KeySelectionPreview(only, "仅配置 1 个可用 Key", List.of());
        }

        ProviderKeyEntry selected;
        String reason;
        switch (s) {
            case ROUND_ROBIN -> {
                AtomicInteger counter = roundRobinCounters.get(providerCode);
                int raw = counter != null ? counter.get() : 0;
                int index = (raw & Integer.MAX_VALUE) % keys.size();
                selected = keys.get(index);
                reason = String.format("轮询策略（当前指针 #%d，共 %d 个 Key，预计命中第 %d 个）",
                        raw, keys.size(), index + 1);
            }
            case RANDOM -> {
                int totalWeight = keys.stream().mapToInt(ProviderKeyEntry::weight).sum();
                selected = keys.stream()
                        .max(Comparator.comparingInt(ProviderKeyEntry::weight)
                                .thenComparing(Comparator.comparingInt(ProviderKeyEntry::sortOrder).reversed()))
                        .orElse(keys.get(0));
                if (totalWeight > 0) {
                    double pct = selected.weight() * 100.0 / totalWeight;
                    reason = String.format("加权随机（共 %d 个 Key，示例按最高权重 %d/%d ≈ %.1f%% 展示）",
                            keys.size(), selected.weight(), totalWeight, pct);
                } else {
                    reason = String.format("均匀随机（共 %d 个 Key，各占 %.1f%%）",
                            keys.size(), 100.0 / keys.size());
                }
            }
            case FALLBACK -> {
                selected = selectFallback(keys);
                reason = String.format("降级策略（按 sortOrder 升序优先命中 sortOrder=%d，共 %d 个 Key）",
                        selected.sortOrder(), keys.size());
            }
            default -> {
                selected = keys.get(0);
                reason = "默认选择首个可用 Key";
            }
        }

        List<ProviderKeyEntry> degradationOrder = buildDegradationOrder(keys, selected, s);
        return new KeySelectionPreview(selected, reason, degradationOrder);
    }

    /**
     * 为线上真实选中的 Key 生成可读的选择说明。
     */
    public String describeSelection(List<ProviderKeyEntry> keys, KeySelectionStrategy strategy, ProviderKeyEntry selected) {
        if (selected == null) {
            return null;
        }
        int total = keys != null ? keys.size() : 1;
        if (total <= 1) {
            return "仅配置 1 个可用 Key";
        }
        KeySelectionStrategy s = strategy != null ? strategy : KeySelectionStrategy.ROUND_ROBIN;
        return switch (s) {
            case ROUND_ROBIN -> {
                int idx = keys != null ? keys.indexOf(selected) : -1;
                yield idx >= 0
                        ? String.format("轮询策略命中第 %d/%d 个 Key", idx + 1, total)
                        : String.format("轮询策略（共 %d 个 Key）", total);
            }
            case RANDOM -> {
                int totalWeight = keys != null ? keys.stream().mapToInt(ProviderKeyEntry::weight).sum() : selected.weight();
                if (totalWeight > 0) {
                    double pct = selected.weight() * 100.0 / totalWeight;
                    yield String.format("加权随机命中（权重 %d/%d，占比 %.1f%%）", selected.weight(), totalWeight, pct);
                }
                yield String.format("均匀随机命中（共 %d 个 Key）", total);
            }
            case FALLBACK -> String.format("降级策略按序命中（sortOrder=%d，共 %d 个 Key）", selected.sortOrder(), total);
        };
    }

    /**
     * 计算 429 限流时的备用 Key 降级顺序（最多 5 个，与 AbstractProviderClient.MAX_KEY_DEGRADATION_RETRIES 一致）。
     * <p>
     * 仅用于预演展示：
     * <ul>
     *   <li>FALLBACK / ROUND_ROBIN：真实 {@code pickNextKey} 按 sortOrder 升序选择，此处顺序与真实一致；</li>
     *   <li>RANDOM：真实 {@code pickNextKey} 在剩余 Key 中随机选择，此处给出的只是按 sortOrder 排列的近似顺序。</li>
     * </ul>
     * </p>
     */
    public List<ProviderKeyEntry> buildDegradationOrder(List<ProviderKeyEntry> allKeys,
                                                        ProviderKeyEntry initialKey,
                                                        KeySelectionStrategy strategy) {
        if (allKeys == null || allKeys.size() <= 1) {
            return List.of();
        }
        long initialId = initialKey != null ? initialKey.id() : -1L;
        List<ProviderKeyEntry> remaining = new ArrayList<>();
        for (ProviderKeyEntry entry : allKeys) {
            if (entry.id() != initialId) {
                remaining.add(entry);
            }
        }
        if (strategy == KeySelectionStrategy.RANDOM) {
            // 真实降级为随机选择，顺序无意义；保持 Key 池配置顺序返回，避免让读者误以为是确定性顺序
            List<ProviderKeyEntry> ordered = new ArrayList<>(remaining);
            return List.copyOf(ordered.subList(0, Math.min(5, ordered.size())));
        }
        remaining.sort(Comparator.comparingInt(ProviderKeyEntry::sortOrder).thenComparingLong(ProviderKeyEntry::id));
        int maxRetries = Math.min(5, remaining.size());
        return List.copyOf(remaining.subList(0, maxRetries));
    }

    /** 该策略下的 429 Key 降级顺序是否可预先确定（RANDOM 为随机，只能展示近似） */
    public static boolean isDegradationOrderDeterministic(KeySelectionStrategy strategy) {
        return strategy != KeySelectionStrategy.RANDOM;
    }

    private ProviderKeyEntry selectRoundRobin(String providerCode, List<ProviderKeyEntry> keys) {
        AtomicInteger counter = roundRobinCounters.computeIfAbsent(providerCode, k -> new AtomicInteger(0));
        // 使用 & Integer.MAX_VALUE 避免 Math.abs(Integer.MIN_VALUE) 仍为负数
        int index = (counter.getAndIncrement() & Integer.MAX_VALUE) % keys.size();
        return keys.get(index);
    }

    private ProviderKeyEntry selectWeightedRandom(List<ProviderKeyEntry> keys) {
        if (keys.size() == 1) {
            return keys.get(0);
        }
        int totalWeight = keys.stream().mapToInt(ProviderKeyEntry::weight).sum();
        if (totalWeight <= 0) {
            // 所有权重非正，退化为均匀随机
            return keys.get(ThreadLocalRandom.current().nextInt(keys.size()));
        }
        int r = ThreadLocalRandom.current().nextInt(totalWeight);
        int cumulative = 0;
        for (ProviderKeyEntry key : keys) {
            cumulative += key.weight();
            if (r < cumulative) {
                return key;
            }
        }
        return keys.get(keys.size() - 1);
    }

    /**
     * 清理不再存在于快照中的 Provider 轮询计数器，避免内存泄漏。
     *
     * @param activeProviderCodes 当前快照中活跃的 Provider 编码集合
     */
    public void cleanupStaleCounters(java.util.Set<String> activeProviderCodes) {
        roundRobinCounters.keySet().retainAll(activeProviderCodes);
        if (keyHealthTracker != null) {
            keyHealthTracker.cleanupStaleProviders(activeProviderCodes);
        }
    }

    private ProviderKeyEntry selectFallback(List<ProviderKeyEntry> keys) {
        return keys.stream()
                .min(Comparator.comparingInt(ProviderKeyEntry::sortOrder))
                .orElse(keys.get(0));
    }
}
