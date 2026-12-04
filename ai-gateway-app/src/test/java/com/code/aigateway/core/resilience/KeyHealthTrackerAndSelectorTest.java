package com.code.aigateway.core.resilience;

import com.code.aigateway.core.router.KeySelectionStrategy;
import com.code.aigateway.core.router.ProviderKeyEntry;
import com.code.aigateway.core.router.ProviderKeySelector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("KeyHealthTracker 冷却/隔离/限流头感知 与 ProviderKeySelector 亲和选择测试")
class KeyHealthTrackerAndSelectorTest {

    private KeyHealthTracker tracker;
    private ProviderKeySelector selector;
    private List<ProviderKeyEntry> keys;

    @BeforeEach
    void setUp() {
        tracker = new KeyHealthTracker();
        selector = new ProviderKeySelector();
        selector.setKeyHealthTracker(tracker);
        keys = List.of(
                new ProviderKeyEntry(1L, "sk-1", "sk-1****", 100, 0),
                new ProviderKeyEntry(2L, "sk-2", "sk-2****", 100, 1),
                new ProviderKeyEntry(3L, "sk-3", "sk-3****", 100, 2)
        );
    }

    @Test
    @DisplayName("解析 Retry-After 秒数与 OpenAI Go 风格 x-ratelimit-reset-requests")
    void parseRetryAfterHeaders() {
        HttpHeaders h1 = new HttpHeaders();
        h1.set(HttpHeaders.RETRY_AFTER, "42");
        assertEquals(42L, KeyHealthTracker.parseRetryAfterSeconds(h1));

        HttpHeaders h2 = new HttpHeaders();
        h2.set("x-ratelimit-reset-requests", "1m15s");
        assertEquals(75L, KeyHealthTracker.parseRetryAfterSeconds(h2));

        HttpHeaders h3 = new HttpHeaders();
        h3.set("x-ratelimit-reset-tokens", "500ms");
        assertEquals(1L, KeyHealthTracker.parseRetryAfterSeconds(h3));
    }

    @Test
    @DisplayName("429 冷却与 401 隔离自动跳过，全池冷却时安全兜底选最早恢复的 Key")
    void cooldownQuarantineAndSafetyOverride() {
        tracker.recordRateLimit("openai", 1L, 60L, "429");
        tracker.recordAuthOrQuotaFailure("openai", 2L, 401, "invalid key");

        assertTrue(tracker.isCoolingDown("openai", 1L));
        assertTrue(tracker.isCoolingDown("openai", 2L));
        assertFalse(tracker.isCoolingDown("openai", 3L));

        // 仅剩 Key 3 健康，FALLBACK/ROUND_ROBIN 均必须选中 Key 3
        for (int i = 0; i < 5; i++) {
            assertEquals(3L, selector.select("openai", keys, KeySelectionStrategy.FALLBACK).id());
        }

        // 所有 Key 全部冷却：Key 3 冷却最短 (5s)，安全兜底必须选 Key 3 而非返回 null
        tracker.recordRateLimit("openai", 3L, 5L, "short 429");
        ProviderKeyEntry override = selector.select("openai", keys, KeySelectionStrategy.FALLBACK);
        assertNotNull(override);
        assertEquals(3L, override.id());
    }

    @Test
    @DisplayName("响应头剩余额度 < 5% 时软降权，优先将流量导给配额充裕的健康 Key")
    void nearLimitSoftDeprioritization() {
        HttpHeaders lowHeaders = new HttpHeaders();
        lowHeaders.set("x-ratelimit-remaining-requests", "2");
        lowHeaders.set("x-ratelimit-limit-requests", "100");
        tracker.recordSuccess("openai", 1L, lowHeaders);

        assertTrue(tracker.isNearLimit("openai", 1L));
        assertFalse(tracker.isCoolingDown("openai", 1L));

        // FALLBACK 本应选 sortOrder=0 的 Key 1，因 Key 1 接近限流被软降权，应优先选 Key 2
        ProviderKeyEntry chosen = selector.select("openai", keys, KeySelectionStrategy.FALLBACK);
        assertEquals(2L, chosen.id());
    }

    @Test
    @DisplayName("selectWithAffinity 命中健康亲和 Key 时保持粘性，亲和 Key 冷却后自动切换")
    void affinityKeySelection() {
        // 即使策略是 FALLBACK（通常选 1），指定 preferredKeyId=2 时应粘住 2
        assertEquals(2L, selector.selectWithAffinity("openai", keys, KeySelectionStrategy.FALLBACK, 2L).id());

        // Key 2 进入 429 冷却后，应自动放弃粘性并切换至健康 Key 1
        tracker.recordRateLimit("openai", 2L, 30L, "429");
        assertEquals(1L, selector.selectWithAffinity("openai", keys, KeySelectionStrategy.FALLBACK, 2L).id());
    }
}
