package com.code.aigateway.core.ratelimit;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 分布式多维度限流服务（RPM + RPH + TPM + 并发流数）
 * <p>
 * 升级要点（借鉴 Envoy AI Gateway / Bifrost / Higress）：
 * <ul>
 *   <li>协同原子双窗口 Lua 脚本：分钟/小时窗口同时校验，仅全部通过才递增，彻底消除互相误扣；</li>
 *   <li>Redis 故障时自动降级到本地内存固定窗口限流，避免完全 fail-open 引发雪崩；</li>
 *   <li>支持 API Key 级 TPM（Tokens Per Minute）限流与 In-Flight 并发流上限保护。</li>
 * </ul>
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RateLimitService {

    private static final int MAX_LOCAL_BUCKETS = 10_000;

    private final ReactiveStringRedisTemplate redisTemplate;

    /** 原子双窗口协同 Lua 脚本（不互相误扣） */
    private final DefaultRedisScript<List> multiWindowScript = loadScript("scripts/rate_limit_multi.lua");

    /** Redis 故障时的本地降级计数桶 */
    private final ConcurrentHashMap<String, LocalWindowCounter> localFallbackCounters = new ConcurrentHashMap<>();

    /** API Key 维度在途并发计数 */
    private final ConcurrentHashMap<String, AtomicInteger> inFlightByKey = new ConcurrentHashMap<>();
    /** 全局在途并发计数 */
    private final AtomicInteger globalInFlight = new AtomicInteger(0);

    private static final class LocalWindowCounter {
        volatile long windowId;
        final AtomicLong count = new AtomicLong(0);

        LocalWindowCounter(long windowId) {
            this.windowId = windowId;
        }
    }

    /**
     * 检查 API Key 的 RPM / RPH 限流状态（单次原子 Lua，不互相误扣）。
     */
    public Mono<RateLimitResult> checkRateLimit(String keyHash, int rpmLimit, int hourlyLimit) {
        long nowEpochSeconds = Instant.now().getEpochSecond();
        long minuteWindow = nowEpochSeconds / 60;
        long hourWindow = nowEpochSeconds / 3600;
        String minuteKey = "rate_limit:" + keyHash + ":m:" + minuteWindow;
        String hourKey = "rate_limit:" + keyHash + ":h:" + hourWindow;
        long minuteReset = (minuteWindow + 1) * 60;
        long hourReset = (hourWindow + 1) * 3600;

        return redisTemplate.execute(multiWindowScript,
                        List.of(minuteKey, hourKey),
                        List.of(String.valueOf(rpmLimit), "60", String.valueOf(hourlyLimit), "3600"))
                .next()
                .map(raw -> {
                    @SuppressWarnings("unchecked")
                    List<Long> values = (List<Long>) raw;
                    boolean allowed = values.get(0) == 1L;
                    long mCount = values.get(1);
                    long hCount = values.get(2);
                    long mRem = rpmLimit > 0 ? Math.max(0L, rpmLimit - mCount) : Long.MAX_VALUE;
                    long hRem = hourlyLimit > 0 ? Math.max(0L, hourlyLimit - hCount) : Long.MAX_VALUE;
                    boolean minuteTighter = mRem <= hRem;
                    long limit = minuteTighter ? rpmLimit : hourlyLimit;
                    long remaining = minuteTighter ? mRem : hRem;
                    long resetAt = minuteTighter ? minuteReset : hourReset;
                    return new RateLimitResult(allowed, limit, remaining, resetAt);
                })
                .onErrorResume(ex -> {
                    log.warn("[限流] Redis 检查失败，降级到本地限流保护: {}", ex.getMessage());
                    return Mono.just(checkLocalFallback(keyHash, rpmLimit, minuteWindow, minuteReset));
                });
    }

    /**
     * 检查 API Key 的每分钟 Token 上限（TPM）。
     */
    public Mono<RateLimitResult> checkTpmLimit(String keyHash, long tpmLimit) {
        if (tpmLimit <= 0) {
            return Mono.just(new RateLimitResult(true, 0, Long.MAX_VALUE, Instant.now().getEpochSecond() + 60));
        }
        long nowEpochSeconds = Instant.now().getEpochSecond();
        long minuteWindow = nowEpochSeconds / 60;
        long resetAt = (minuteWindow + 1) * 60;
        String tpmKey = "rate_limit:tpm:" + keyHash + ":" + minuteWindow;
        return readCounter(tpmKey)
                .map(used -> {
                    boolean allowed = used < tpmLimit;
                    long remaining = Math.max(0L, tpmLimit - used);
                    return new RateLimitResult(allowed, tpmLimit, remaining, resetAt);
                })
                .onErrorResume(ex -> Mono.just(new RateLimitResult(true, tpmLimit, tpmLimit, resetAt)));
    }

    /**
     * 请求完成后累加实际消耗 Token 到当前分钟 TPM 桶。
     */
    public void recordTpmUsage(String keyHash, long tokens) {
        if (keyHash == null || tokens <= 0 || redisTemplate == null) {
            return;
        }
        long minuteWindow = Instant.now().getEpochSecond() / 60;
        String tpmKey = "rate_limit:tpm:" + keyHash + ":" + minuteWindow;
        redisTemplate.opsForValue().increment(tpmKey, tokens)
                .flatMap(val -> val != null && val == tokens
                        ? redisTemplate.expire(tpmKey, Duration.ofSeconds(90))
                        : Mono.just(true))
                .subscribe(ignored -> {}, ex -> log.debug("[TPM限流] 累加 Token 失败: {}", ex.getMessage()));
    }

    /**
     * 尝试申请在途并发配额（单 Key 并发上限 + 全局过载保护并发上限）。
     * 返回 true 表示放行，调用方必须在 doFinally 中调用 {@link #releaseConcurrency(String)}。
     */
    public boolean tryAcquireConcurrency(String keyHash, int maxPerKey, int globalMax) {
        if (globalMax > 0) {
            int g = globalInFlight.incrementAndGet();
            if (g > globalMax) {
                globalInFlight.decrementAndGet();
                return false;
            }
        } else {
            globalInFlight.incrementAndGet();
        }
        if (keyHash != null && maxPerKey > 0) {
            AtomicInteger counter = inFlightByKey.computeIfAbsent(keyHash, ignored -> new AtomicInteger(0));
            int cur = counter.incrementAndGet();
            if (cur > maxPerKey) {
                counter.decrementAndGet();
                globalInFlight.decrementAndGet();
                return false;
            }
        }
        return true;
    }

    /** 释放在途并发配额 */
    public void releaseConcurrency(String keyHash, boolean trackPerKey) {
        globalInFlight.updateAndGet(v -> Math.max(0, v - 1));
        if (trackPerKey && keyHash != null) {
            AtomicInteger counter = inFlightByKey.get(keyHash);
            if (counter != null) {
                int remaining = counter.updateAndGet(v -> Math.max(0, v - 1));
                if (remaining == 0 && inFlightByKey.size() > MAX_LOCAL_BUCKETS) {
                    inFlightByKey.remove(keyHash, counter);
                }
            }
        }
    }

    public int getGlobalInFlight() {
        return globalInFlight.get();
    }

    /**
     * 只读预览当前 API Key 的限流余量（仅 GET，不递增计数、不写 Redis）。
     */
    public Mono<RateLimitPeek> peekRateLimit(String keyHash, int rpmLimit, int hourlyLimit) {
        long nowEpochSeconds = Instant.now().getEpochSecond();
        long minuteWindow = nowEpochSeconds / 60;
        String minuteKey = "rate_limit:" + keyHash + ":m:" + minuteWindow;
        long hourWindow = nowEpochSeconds / 3600;
        String hourKey = "rate_limit:" + keyHash + ":h:" + hourWindow;

        Mono<Long> minuteUsed = readCounter(minuteKey);
        Mono<Long> hourUsed = readCounter(hourKey);

        return Mono.zip(minuteUsed, hourUsed)
                .map(tuple -> {
                    long mUsed = tuple.getT1();
                    long hUsed = tuple.getT2();
                    long mRemaining = Math.max(0L, rpmLimit - mUsed);
                    long hRemaining = Math.max(0L, hourlyLimit - hUsed);
                    boolean allowed = mUsed < rpmLimit && hUsed < hourlyLimit;
                    return new RateLimitPeek(allowed, rpmLimit, mUsed, mRemaining, hourlyLimit, hUsed, hRemaining, true);
                })
                .onErrorResume(ex -> {
                    log.warn("[限流预览] Redis 只读查询失败: {}", ex.getMessage());
                    return Mono.just(new RateLimitPeek(true, rpmLimit, 0, rpmLimit, hourlyLimit, 0, hourlyLimit, false));
                });
    }

    private RateLimitResult checkLocalFallback(String keyHash, int rpmLimit, long minuteWindow, long minuteReset) {
        if (rpmLimit <= 0) {
            return new RateLimitResult(true, rpmLimit, rpmLimit, minuteReset);
        }
        if (localFallbackCounters.size() > MAX_LOCAL_BUCKETS) {
            localFallbackCounters.entrySet().removeIf(e -> e.getValue().windowId < minuteWindow);
        }
        LocalWindowCounter counter = localFallbackCounters.compute(keyHash, (k, existing) -> {
            if (existing == null || existing.windowId != minuteWindow) {
                return new LocalWindowCounter(minuteWindow);
            }
            return existing;
        });
        long cur = counter.count.incrementAndGet();
        boolean allowed = cur <= rpmLimit;
        return new RateLimitResult(allowed, rpmLimit, Math.max(0L, rpmLimit - cur), minuteReset);
    }

    private Mono<Long> readCounter(String key) {
        return redisTemplate.opsForValue().get(key)
                .map(val -> {
                    try {
                        return Long.parseLong(val);
                    } catch (NumberFormatException ignored) {
                        return 0L;
                    }
                })
                .defaultIfEmpty(0L);
    }

    public record RateLimitPeek(
            boolean allowed,
            int rpmLimit,
            long rpmUsed,
            long rpmRemaining,
            int hourlyLimit,
            long hourlyUsed,
            long hourlyRemaining,
            boolean redisAvailable
    ) {}

    private DefaultRedisScript<List> loadScript(String location) {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(location));
        script.setResultType(List.class);
        return script;
    }
}
