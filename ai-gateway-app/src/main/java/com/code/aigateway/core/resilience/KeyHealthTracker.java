package com.code.aigateway.core.resilience;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 上游 API Key 级健康度、冷却（Cooldown）与主动限流感知组件。
 * <p>
 * 借鉴 LiteLLM / Bifrost / New API 最佳实践：
 * <ul>
 *   <li>429 限流：解析上游 {@code Retry-After} / {@code x-ratelimit-reset-*}，将该 Key 冷却至恢复时间
 *       （无响应头时按 30s → 60s → 120s 指数退避，上限 300s），并尽力写入 Redis 供多实例共享。</li>
 *   <li>401/402/403 凭证失效或余额耗尽：临时隔离该 Key（默认 10 分钟），让同池其余健康 Key 接管流量。</li>
 *   <li>主动限流感知：解析正常响应头 {@code x-ratelimit-remaining-requests} / {@code anthropic-ratelimit-requests-remaining}，
 *       当剩余额度低于 5% 时软降权，避免主动撞 429 墙。</li>
 * </ul>
 * </p>
 */
@Slf4j
@Component
public class KeyHealthTracker {

    private static final long DEFAULT_COOLDOWN_SECONDS = 30L;
    private static final long MAX_COOLDOWN_SECONDS = 300L;
    private static final long QUARANTINE_SECONDS = 600L;
    private static final long NEAR_LIMIT_TTL_MS = 15_000L;
    private static final double NEAR_LIMIT_RATIO = 0.05;
    private static final String REDIS_KEY_PREFIX = "gateway:key:cooldown:";
    private static final Pattern DURATION_PART = Pattern.compile("(\\d+(?:\\.\\d+)?)(ms|s|m|h)");

    private final ConcurrentHashMap<String, KeyState> states = new ConcurrentHashMap<>();

    @Autowired(required = false)
    private StringRedisTemplate stringRedisTemplate;

    private static final class KeyState {
        volatile long cooldownUntilMs;
        volatile long nearLimitUntilMs;
        volatile int consecutiveRateLimits;
        volatile boolean quarantined;
        volatile String lastReason;
    }

    /** 记录 Key 遇到 429 限流，进入跨请求冷却 */
    public void recordRateLimit(String providerCode, Long keyId, Long retryAfterSeconds, String reason) {
        if (providerCode == null || keyId == null || keyId <= 0) {
            return;
        }
        String compositeKey = buildKey(providerCode, keyId);
        KeyState state = states.computeIfAbsent(compositeKey, ignored -> new KeyState());
        int streak = ++state.consecutiveRateLimits;
        long cooldownSec;
        if (retryAfterSeconds != null && retryAfterSeconds > 0) {
            cooldownSec = Math.min(retryAfterSeconds, MAX_COOLDOWN_SECONDS);
        } else {
            cooldownSec = Math.min(DEFAULT_COOLDOWN_SECONDS << Math.min(streak - 1, 4), MAX_COOLDOWN_SECONDS);
        }
        long untilMs = System.currentTimeMillis() + cooldownSec * 1000L;
        state.cooldownUntilMs = Math.max(state.cooldownUntilMs, untilMs);
        state.lastReason = reason != null ? reason : "HTTP 429 rate limited";
        syncCooldownToRedis(compositeKey, cooldownSec);
        log.warn("[Key冷却] provider={}, keyId={}, 冷却 {}s (连续429={}次), reason={}",
                providerCode, keyId, cooldownSec, streak, state.lastReason);
    }

    /** 记录 Key 遇到 401/402/403 认证失效或余额耗尽，临时隔离避免持续命中坏 Key */
    public void recordAuthOrQuotaFailure(String providerCode, Long keyId, int httpStatus, String reason) {
        if (providerCode == null || keyId == null || keyId <= 0) {
            return;
        }
        String compositeKey = buildKey(providerCode, keyId);
        KeyState state = states.computeIfAbsent(compositeKey, ignored -> new KeyState());
        long untilMs = System.currentTimeMillis() + QUARANTINE_SECONDS * 1000L;
        state.cooldownUntilMs = Math.max(state.cooldownUntilMs, untilMs);
        state.quarantined = true;
        state.lastReason = "HTTP " + httpStatus + (reason != null && !reason.isBlank() ? ": " + reason : "");
        syncCooldownToRedis(compositeKey, QUARANTINE_SECONDS);
        log.error("[Key隔离] provider={}, keyId={}, HTTP {}, 隔离 {}s 以避开失效/欠费 Key, reason={}",
                providerCode, keyId, httpStatus, QUARANTINE_SECONDS, state.lastReason);
    }

    /** 记录 Key 成功调用并解析上游限流响应头，重置连续限流计数并感知剩余配额压力 */
    public void recordSuccess(String providerCode, Long keyId, HttpHeaders headers) {
        if (providerCode == null || keyId == null || keyId <= 0) {
            return;
        }
        String compositeKey = buildKey(providerCode, keyId);
        KeyState state = states.get(compositeKey);
        if (state != null) {
            state.consecutiveRateLimits = 0;
            state.quarantined = false;
        }
        if (headers == null || headers.isEmpty()) {
            return;
        }
        if (isHeaderNearLimit(headers, "x-ratelimit-remaining-requests", "x-ratelimit-limit-requests")
                || isHeaderNearLimit(headers, "x-ratelimit-remaining-tokens", "x-ratelimit-limit-tokens")
                || isHeaderNearLimit(headers, "anthropic-ratelimit-requests-remaining", "anthropic-ratelimit-requests-limit")
                || isHeaderNearLimit(headers, "anthropic-ratelimit-tokens-remaining", "anthropic-ratelimit-tokens-limit")) {
            KeyState s = states.computeIfAbsent(compositeKey, ignored -> new KeyState());
            s.nearLimitUntilMs = System.currentTimeMillis() + NEAR_LIMIT_TTL_MS;
            log.debug("[Key限流感知] provider={}, keyId={} 剩余配额低于 {}%，临时软降权 {}ms",
                    providerCode, keyId, (int) (NEAR_LIMIT_RATIO * 100), NEAR_LIMIT_TTL_MS);
        }
    }

    /** 检查 Key 当前是否处于冷却或隔离期 */
    public boolean isCoolingDown(String providerCode, Long keyId) {
        return cooldownRemainingMs(providerCode, keyId) > 0;
    }

    /** 获取 Key 剩余冷却时间（毫秒），0 表示当前健康可用 */
    public long cooldownRemainingMs(String providerCode, Long keyId) {
        if (providerCode == null || keyId == null || keyId <= 0) {
            return 0L;
        }
        String compositeKey = buildKey(providerCode, keyId);
        long now = System.currentTimeMillis();
        KeyState state = states.get(compositeKey);
        if (state != null && state.cooldownUntilMs > now) {
            return state.cooldownUntilMs - now;
        }
        // 轻量检查 Redis 中其他实例写入的冷却 TTL（仅当本地未冷却时）
        if (stringRedisTemplate != null) {
            try {
                Long ttlMs = stringRedisTemplate.getExpire(REDIS_KEY_PREFIX + compositeKey, TimeUnit.MILLISECONDS);
                if (ttlMs != null && ttlMs > 0) {
                    KeyState synced = states.computeIfAbsent(compositeKey, ignored -> new KeyState());
                    synced.cooldownUntilMs = now + ttlMs;
                    return ttlMs;
                }
            } catch (Exception ignored) {
                // Redis 异常降级到本地状态，绝不阻塞路由热路径
            }
        }
        return 0L;
    }

    /** 检查 Key 当前是否接近上游限流阈值（软降权，不强制拒绝） */
    public boolean isNearLimit(String providerCode, Long keyId) {
        if (providerCode == null || keyId == null || keyId <= 0) {
            return false;
        }
        KeyState state = states.get(buildKey(providerCode, keyId));
        return state != null && state.nearLimitUntilMs > System.currentTimeMillis();
    }

    /** 清理已下线 Provider 的状态条目 */
    public void cleanupStaleProviders(Set<String> activeProviders) {
        if (activeProviders == null) {
            return;
        }
        states.keySet().removeIf(k -> {
            int sep = k.indexOf(':');
            return sep <= 0 || !activeProviders.contains(k.substring(0, sep));
        });
    }

    /**
     * 解析上游响应头中的建议等待秒数（兼容 Retry-After 整数秒、RFC 1123 HTTP-Date、
     * 以及 OpenAI x-ratelimit-reset-requests 如 "1m30s" / "500ms"）。
     */
    public static Long parseRetryAfterSeconds(HttpHeaders headers) {
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        String retryAfter = headers.getFirst(HttpHeaders.RETRY_AFTER);
        if (retryAfter != null && !retryAfter.isBlank()) {
            String trimmed = retryAfter.trim();
            try {
                long sec = (long) Math.ceil(Double.parseDouble(trimmed));
                return Math.max(1L, sec);
            } catch (NumberFormatException ignored) {
                try {
                    ZonedDateTime date = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME);
                    long diffSec = date.toEpochSecond() - (System.currentTimeMillis() / 1000L);
                    return Math.max(1L, diffSec);
                } catch (Exception ignored2) {
                    // 非标准格式，继续回退解析 x-ratelimit-reset
                }
            }
        }
        String resetReq = headers.getFirst("x-ratelimit-reset-requests");
        if (resetReq == null || resetReq.isBlank()) {
            resetReq = headers.getFirst("x-ratelimit-reset-tokens");
        }
        if (resetReq != null && !resetReq.isBlank()) {
            return parseGoDurationSeconds(resetReq.trim());
        }
        return null;
    }

    private static Long parseGoDurationSeconds(String raw) {
        Matcher matcher = DURATION_PART.matcher(raw);
        double totalSeconds = 0.0;
        boolean matched = false;
        while (matcher.find()) {
            matched = true;
            double val = Double.parseDouble(matcher.group(1));
            switch (matcher.group(2)) {
                case "ms" -> totalSeconds += val / 1000.0;
                case "s" -> totalSeconds += val;
                case "m" -> totalSeconds += val * 60.0;
                case "h" -> totalSeconds += val * 3600.0;
                default -> {}
            }
        }
        return matched ? Math.max(1L, (long) Math.ceil(totalSeconds)) : null;
    }

    private boolean isHeaderNearLimit(HttpHeaders headers, String remainingHeader, String limitHeader) {
        String remStr = headers.getFirst(remainingHeader);
        String limStr = headers.getFirst(limitHeader);
        if (remStr == null || limStr == null) {
            return false;
        }
        try {
            long remaining = Long.parseLong(remStr.trim());
            long limit = Long.parseLong(limStr.trim());
            return limit > 0 && (remaining == 0 || ((double) remaining / limit) <= NEAR_LIMIT_RATIO);
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private void syncCooldownToRedis(String compositeKey, long ttlSeconds) {
        if (stringRedisTemplate == null || ttlSeconds <= 0) {
            return;
        }
        try {
            stringRedisTemplate.opsForValue().set(REDIS_KEY_PREFIX + compositeKey, "1", ttlSeconds, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // Redis 故障不影响本地冷却
        }
    }

    private static String buildKey(String providerCode, Long keyId) {
        return providerCode + ":" + keyId;
    }
}
