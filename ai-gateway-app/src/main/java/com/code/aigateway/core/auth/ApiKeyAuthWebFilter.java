package com.code.aigateway.core.auth;

import com.code.aigateway.admin.mapper.ApiKeyConfigMapper;
import com.code.aigateway.admin.mapper.ApiKeyDailyUsageMapper;
import com.code.aigateway.admin.model.dataobject.ApiKeyConfigDO;
import com.code.aigateway.admin.model.dataobject.ApiKeyDailyUsageDO;
import com.code.aigateway.api.response.AnthropicErrorResponse;
import com.code.aigateway.api.response.GeminiErrorResponse;
import com.code.aigateway.api.response.OpenAiErrorResponse;
import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.sdk.model.ProtocolType;
import com.code.aigateway.core.protocol.ProtocolResolver;
import com.code.aigateway.core.ratelimit.RateLimitResult;
import com.code.aigateway.core.ratelimit.RateLimitService;
import com.code.aigateway.core.stats.RequestStatsCollector;
import com.code.aigateway.core.stats.RequestStatsContext;
import com.code.aigateway.core.trace.TraceDetails;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.concurrent.ConcurrentHashMap;

/**
 * API Key 认证 WebFilter（含限流）
 *
 * <p>拦截 /v1/** 和 /v1beta/** 路径，校验请求携带的 API Key，
 * 鉴权通过后检查限流策略。
 * <ul>
 *   <li>优先从 Authorization: Bearer ak-xxx 提取</li>
 *   <li>回退从 X-Api-Key: ak-xxx 提取</li>
 *   <li>gateway.auth.enabled = false 时放行所有请求</li>
 * </ul>
 * 原始 key 经 SHA-256 哈希后查库，明文永不落库。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class ApiKeyAuthWebFilter implements WebFilter {

    private static final String BEARER_PREFIX = "Bearer ";
    private static final String X_API_KEY = "X-Api-Key";
    private static final String X_GOOG_API_KEY = "x-goog-api-key";
    private static final int MAX_KEY_CACHE_SIZE = 4096;

    private final GatewayProperties gatewayProperties;
    private final ApiKeyConfigMapper apiKeyConfigMapper;
    private final ApiKeyDailyUsageMapper apiKeyDailyUsageMapper;
    private final ObjectMapper objectMapper;
    private final RateLimitService rateLimitService;
    private final RequestStatsCollector requestStatsCollector;

    /** API Key 配置本地短 TTL 缓存（减少热路径 MySQL 压力） */
    private final ConcurrentHashMap<String, CachedApiKey> apiKeyCache = new ConcurrentHashMap<>();

    private record CachedApiKey(ApiKeyConfigDO config, long expiresAtMs) {}

    /** 主动失效指定 Key 哈希的本地缓存（管理端禁用/修改 Key 时可调用） */
    public void evictApiKeyCache(String keyHash) {
        if (keyHash != null) {
            apiKeyCache.remove(keyHash);
        }
    }

    /** 清空全部本地 API Key 缓存 */
    public void clearApiKeyCache() {
        apiKeyCache.clear();
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        // 拦截 /v1/** 和 /v1beta/** 路径
        String path = exchange.getRequest().getPath().value();
        if (!path.startsWith("/v1/") && !path.startsWith("/v1beta/")) {
            return chain.filter(exchange);
        }

        RequestStatsContext context = exchange.getAttribute(RequestStatsContext.ATTRIBUTE_KEY);
        if (context != null) {
            context.setTerminalStage("AUTH");
        }

        // auth.enabled = false 时直接放行
        if (!isAuthEnabled()) {
            if (context != null) {
                context.setAuthStatus("DISABLED");
                TraceDetails.AdmissionTrace admission = getOrCreateAdmission(context);
                admission.setAuthEnabled(Boolean.FALSE);
                admission.setAuthStatus("DISABLED");
                admission.setQuotaStatus("SKIPPED");
                admission.setRateLimitStatus("SKIPPED");
            }
            return chain.filter(exchange);
        }

        if (context != null) {
            getOrCreateAdmission(context).setAuthEnabled(Boolean.TRUE);
        }

        // 提取 API Key
        String rawKey = extractApiKey(exchange);
        if (rawKey == null) {
            if (context != null) {
                context.setAuthStatus("FAILED");
                TraceDetails.AdmissionTrace admission = getOrCreateAdmission(context);
                admission.setAuthStatus("FAILED");
                admission.setAuthRejectReason("请求未携带合法的 ak- 前缀 API Key");
            }
            return writeAuthError(exchange, path, "Missing API key", true);
        }

        // SHA-256 哈希后优先命中短 TTL 本地缓存，未命中再切线程查库校验
        String keyHash = sha256Hex(rawKey);
        return lookupApiKeyConfig(keyHash)
                .flatMap(optConfig -> {
                    ApiKeyConfigDO config = optConfig.orElse(null);
                    if (config == null) {
                        if (context != null) {
                            context.setAuthStatus("FAILED");
                            TraceDetails.AdmissionTrace admission = getOrCreateAdmission(context);
                            admission.setAuthStatus("FAILED");
                            admission.setAuthRejectReason("API Key 不存在或已被删除");
                        }
                        return writeAuthError(exchange, path, "Invalid API key", false);
                    }
                    if (context != null) {
                        context.setApiKeyConfigId(config.getId());
                        context.setApiKeyPrefix(config.getKeyPrefix());
                        context.setApiKeyHash(config.getKeyHash());
                        TraceDetails.AdmissionTrace admission = getOrCreateAdmission(context);
                        admission.setApiKeyPrefix(config.getKeyPrefix());
                        admission.setApiKeyName(config.getName());
                    }
                    String validationError = validateConfig(config);
                    if (validationError != null) {
                        if (context != null) {
                            context.setAuthStatus("FAILED");
                            TraceDetails.AdmissionTrace admission = getOrCreateAdmission(context);
                            admission.setAuthStatus("FAILED");
                            admission.setAuthRejectReason(validationError);
                        }
                        return writeAuthError(exchange, path, validationError, false);
                    }
                    if (context != null) {
                        context.setAuthStatus("PASSED");
                        getOrCreateAdmission(context).setAuthStatus("PASSED");
                    }

                    // 鉴权通过，检查 Token/成本额度，再检查限流
                    return checkQuotaAndContinue(exchange, chain, path, config, context);
                });
    }

    /**
     * 限流检查 + 通过后继续过滤器链
     */
    private Mono<Void> checkRateLimitAndContinue(ServerWebExchange exchange, WebFilterChain chain,
                                                  String path, ApiKeyConfigDO config, RequestStatsContext context) {
        GatewayProperties.RateLimitProperties rlProps = gatewayProperties.getRateLimit();

        // 限流未启用或 Redis 不可用时直接放行
        if (rlProps == null || !rlProps.isEnabled()) {
            if (context != null) {
                context.setRateLimitTriggered(Boolean.FALSE);
                TraceDetails.AdmissionTrace admission = getOrCreateAdmission(context);
                admission.setRateLimitEnabled(Boolean.FALSE);
                admission.setRateLimitStatus("DISABLED");
            }
            return incrementAndContinue(exchange, chain, config);
        }

        // 读取 API Key 级别的限流配置，未配置则使用全局默认值
        int rpmLimit = config.getRpmLimit() != null ? config.getRpmLimit() : rlProps.getDefaultRpm();
        int hourlyLimit = config.getHourlyLimit() != null ? config.getHourlyLimit() : rlProps.getDefaultHourlyRpm();

        return rateLimitService.checkRateLimit(config.getKeyHash(), rpmLimit, hourlyLimit)
                .flatMap(result -> {
                    // 设置限流响应头（无论是否超限）
                    ServerHttpResponse response = exchange.getResponse();
                    response.getHeaders().set("X-RateLimit-Limit", String.valueOf(result.limit()));
                    response.getHeaders().set("X-RateLimit-Remaining", String.valueOf(Math.max(0, result.remaining())));
                    response.getHeaders().set("X-RateLimit-Reset", String.valueOf(result.resetAtEpochSeconds()));

                    if (!result.allowed()) {
                        log.warn("[API Key限流] keyPrefix={}, 已超限 limit={}, remaining={}",
                                config.getKeyPrefix(), result.limit(), result.remaining());
                        if (context != null) {
                            context.setRateLimitTriggered(Boolean.TRUE);
                            context.setRateLimitReason("limit=" + result.limit() + ", remaining=" + result.remaining());
                            context.setTerminalStage("RATE_LIMIT");
                            TraceDetails.AdmissionTrace admission = getOrCreateAdmission(context);
                            admission.setRateLimitEnabled(Boolean.TRUE);
                            admission.setRateLimitStatus("EXCEEDED");
                            admission.setRpmLimit(rpmLimit);
                            admission.setHourlyLimit(hourlyLimit);
                            admission.setRateLimitDetail("触发限流：limit=" + result.limit() + "，remaining=" + result.remaining());
                        }
                        return writeRateLimitError(exchange, path, result);
                    }

                    if (context != null) {
                        context.setRateLimitTriggered(Boolean.FALSE);
                        TraceDetails.AdmissionTrace admission = getOrCreateAdmission(context);
                        admission.setRateLimitEnabled(Boolean.TRUE);
                        admission.setRateLimitStatus("PASSED");
                        admission.setRpmLimit(rpmLimit);
                        admission.setHourlyLimit(hourlyLimit);
                        admission.setRateLimitDetail("通过（当前严格窗口剩余 " + result.remaining() + "/" + result.limit() + "）");
                    }
                    // 可选 TPM 限流预检与并发流数限制（配置 > 0 时启用）
                    long tpmLimit = rlProps.getDefaultTpm();
                    int maxConcurrent = rlProps.getDefaultMaxConcurrent();
                    int globalMaxConcurrent = rlProps.getGlobalMaxConcurrent();
                    Mono<Void> proceed = Mono.defer(() -> {
                        boolean trackPerKey = maxConcurrent > 0;
                        if ((maxConcurrent > 0 || globalMaxConcurrent > 0)
                                && !rateLimitService.tryAcquireConcurrency(config.getKeyHash(), maxConcurrent, globalMaxConcurrent)) {
                            RateLimitResult concResult = new RateLimitResult(false,
                                    maxConcurrent > 0 ? maxConcurrent : globalMaxConcurrent,
                                    0, Instant.now().getEpochSecond() + 5);
                            if (context != null) {
                                context.setRateLimitTriggered(Boolean.TRUE);
                                context.setRateLimitReason("concurrency limit exceeded");
                                context.setTerminalStage("RATE_LIMIT");
                            }
                            return writeRateLimitError(exchange, path, concResult);
                        }
                        Mono<Void> next = incrementAndContinue(exchange, chain, config);
                        if (maxConcurrent > 0 || globalMaxConcurrent > 0) {
                            return next.doFinally(sig -> rateLimitService.releaseConcurrency(config.getKeyHash(), trackPerKey));
                        }
                        return next;
                    });
                    if (tpmLimit > 0) {
                        return rateLimitService.checkTpmLimit(config.getKeyHash(), tpmLimit)
                                .flatMap(tpmResult -> {
                                    if (!tpmResult.allowed()) {
                                        if (context != null) {
                                            context.setRateLimitTriggered(Boolean.TRUE);
                                            context.setRateLimitReason("TPM limit exceeded: " + tpmLimit);
                                            context.setTerminalStage("RATE_LIMIT");
                                        }
                                        return writeRateLimitError(exchange, path, tpmResult);
                                    }
                                    return proceed;
                                });
                    }
                    return proceed;
                });
    }

    /** 递增使用计数并继续过滤器链（增加 onErrorResume 容错，避免 DB 抖动破坏已成功的 HTTP 响应） */
    private Mono<Void> incrementAndContinue(ServerWebExchange exchange, WebFilterChain chain, ApiKeyConfigDO config) {
        exchange.getResponse().beforeCommit(() ->
                Mono.fromRunnable(() -> apiKeyConfigMapper.incrementUsedCount(config.getId()))
                        .subscribeOn(Schedulers.boundedElastic())
                        .onErrorResume(ex -> {
                            log.warn("[API Key计数] 递增使用次数失败（不影响响应）: keyId={}, err={}",
                                    config.getId(), ex.getMessage());
                            return Mono.empty();
                        })
                        .then()
        );
        return chain.filter(exchange);
    }

    /** 查询 API Key 配置：启用了 TTL>0 且非无配置缓存时优先命中短 TTL 本地缓存 */
    private Mono<java.util.Optional<ApiKeyConfigDO>> lookupApiKeyConfig(String keyHash) {
        GatewayProperties.RateLimitProperties rlProps = gatewayProperties.getRateLimit();
        long ttlSeconds = rlProps != null ? rlProps.getApiKeyCacheTtlSeconds() : 0L;
        if (ttlSeconds > 0) {
            CachedApiKey cached = apiKeyCache.get(keyHash);
            long now = System.currentTimeMillis();
            if (cached != null && now < cached.expiresAtMs()) {
                return Mono.just(java.util.Optional.ofNullable(cached.config()));
            }
        }
        return Mono.fromCallable(() -> java.util.Optional.ofNullable(apiKeyConfigMapper.selectByHash(keyHash)))
                .subscribeOn(Schedulers.boundedElastic())
                .doOnNext(opt -> {
                    // 仅缓存有效且未配置总额度/次数硬上限（或短 TTL 5s）的配置，避免超卖
                    if (ttlSeconds > 0 && opt.isPresent()) {
                        ApiKeyConfigDO cfg = opt.get();
                        boolean hasTightLimit = cfg.getTotalLimit() != null
                                || cfg.getTotalTokenLimit() != null
                                || cfg.getTotalCostLimit() != null;
                        long effectiveTtlMs = hasTightLimit ? Math.min(ttlSeconds, 5L) * 1000L : ttlSeconds * 1000L;
                        if (apiKeyCache.size() >= MAX_KEY_CACHE_SIZE) {
                            long now = System.currentTimeMillis();
                            apiKeyCache.entrySet().removeIf(e -> e.getValue().expiresAtMs() <= now);
                        }
                        apiKeyCache.put(keyHash, new CachedApiKey(cfg, System.currentTimeMillis() + effectiveTtlMs));
                    }
                });
    }

    // ==================== Token / 成本额度检查 ====================

    /**
     * 检查 API Key 的 Token/成本额度。
     * <p>
     * 若未配置任何额度则直接进入限流检查；
     * 否则先查累计额度（已随配置加载），再在配置了每日额度时查询当日用量。
     * </p>
     */
    private Mono<Void> checkQuotaAndContinue(ServerWebExchange exchange, WebFilterChain chain,
                                             String path, ApiKeyConfigDO config, RequestStatsContext context) {
        boolean hasQuota = config.getTotalTokenLimit() != null || config.getDailyTokenLimit() != null
                || config.getTotalCostLimit() != null || config.getDailyCostLimit() != null;
        if (!hasQuota) {
            if (context != null) {
                getOrCreateAdmission(context).setQuotaStatus("NOT_CONFIGURED");
            }
            return checkRateLimitAndContinue(exchange, chain, path, config, context);
        }

        String totalExceeded = checkTotalQuota(config);
        if (totalExceeded != null) {
            log.warn("[API Key额度] keyPrefix={}, 已超累计额度: {}", config.getKeyPrefix(), totalExceeded);
            if (context != null) {
                TraceDetails.AdmissionTrace admission = getOrCreateAdmission(context);
                admission.setQuotaStatus("EXCEEDED");
                admission.setQuotaDetail(totalExceeded);
            }
            return writeQuotaError(exchange, path, totalExceeded, context);
        }

        boolean hasDaily = config.getDailyTokenLimit() != null || config.getDailyCostLimit() != null;
        if (!hasDaily) {
            if (context != null) {
                getOrCreateAdmission(context).setQuotaStatus("PASSED");
            }
            return checkRateLimitAndContinue(exchange, chain, path, config, context);
        }

        return Mono.fromCallable(() ->
                        apiKeyDailyUsageMapper.selectByConfigIdAndDate(config.getId(), LocalDate.now()))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(usage -> {
                    String dailyExceeded = checkDailyQuota(config, usage);
                    if (dailyExceeded != null) {
                        log.warn("[API Key额度] keyPrefix={}, 已超每日额度: {}", config.getKeyPrefix(), dailyExceeded);
                        if (context != null) {
                            TraceDetails.AdmissionTrace admission = getOrCreateAdmission(context);
                            admission.setQuotaStatus("EXCEEDED");
                            admission.setQuotaDetail(dailyExceeded);
                        }
                        return writeQuotaError(exchange, path, dailyExceeded, context);
                    }
                    if (context != null) {
                        getOrCreateAdmission(context).setQuotaStatus("PASSED");
                    }
                    return checkRateLimitAndContinue(exchange, chain, path, config, context);
                })
                .onErrorResume(ex -> {
                    // 每日用量查询失败时放行，避免影响主链路
                    log.warn("[API Key额度] 每日用量查询失败，放行: {}", ex.getMessage());
                    if (context != null) {
                        TraceDetails.AdmissionTrace admission = getOrCreateAdmission(context);
                        admission.setQuotaStatus("PASSED");
                        admission.setQuotaDetail("每日用量查询异常，按 fail-open 放行");
                    }
                    return checkRateLimitAndContinue(exchange, chain, path, config, context);
                });
    }

    /** 检查累计额度，返回 null 表示通过 */
    private String checkTotalQuota(ApiKeyConfigDO config) {
        if (config.getTotalTokenLimit() != null && config.getUsedTokenCount() != null
                && config.getUsedTokenCount() >= config.getTotalTokenLimit()) {
            return "API key token quota exceeded";
        }
        if (config.getTotalCostLimit() != null && config.getUsedCost() != null
                && config.getUsedCost().compareTo(config.getTotalCostLimit()) >= 0) {
            return "API key cost quota exceeded";
        }
        return null;
    }

    /** 检查每日额度，返回 null 表示通过 */
    private String checkDailyQuota(ApiKeyConfigDO config, ApiKeyDailyUsageDO usage) {
        long usedTokens = usage != null && usage.getUsedTokenCount() != null
                ? usage.getUsedTokenCount() : 0L;
        BigDecimal usedCost = usage != null && usage.getUsedCost() != null
                ? usage.getUsedCost() : BigDecimal.ZERO;
        if (config.getDailyTokenLimit() != null && usedTokens >= config.getDailyTokenLimit()) {
            return "API key daily token quota exceeded";
        }
        if (config.getDailyCostLimit() != null && usedCost.compareTo(config.getDailyCostLimit()) >= 0) {
            return "API key daily cost quota exceeded";
        }
        return null;
    }

    /** 返回 429，按协议构建额度不足错误响应 */
    private Mono<Void> writeQuotaError(ServerWebExchange exchange, String path,
                                       String message, RequestStatsContext context) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        response.getHeaders().set(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);

        ProtocolType protocol = ProtocolResolver.fromPath(path);
        if (context != null) {
            context.setResponseProtocol(protocol);
            context.setRateLimitTriggered(Boolean.TRUE);
            context.setRateLimitReason(message);
            context.setTerminalStage("QUOTA");
        }
        byte[] bytes = toJsonBytes(buildQuotaError(protocol, message));
        return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)))
                .doOnSuccess(unused -> requestStatsCollector.collectRejected(context, "QUOTA_EXCEEDED", message));
    }

    /** 按协议构建额度不足错误响应体 */
    private Object buildQuotaError(ProtocolType protocol, String message) {
        return switch (protocol) {
            case ANTHROPIC -> new AnthropicErrorResponse(
                    "error", new AnthropicErrorResponse.ErrorDetail("rate_limit_error", message)
            );
            case GEMINI -> new GeminiErrorResponse(
                    new GeminiErrorResponse.ErrorDetail(429, message, "RESOURCE_EXHAUSTED")
            );
            default -> new OpenAiErrorResponse(
                    new OpenAiErrorResponse.Error(message, "insufficient_quota", "QUOTA_EXCEEDED", null)
            );
        };
    }

    /** 检查 auth 开关 */
    private boolean isAuthEnabled() {
        return gatewayProperties.getAuth() != null && gatewayProperties.getAuth().isEnabled();
    }

    /** 提取 API Key，支持 Authorization: Bearer、X-Api-Key、Gemini x-goog-api-key 头及 ?key= 参数 */
    private String extractApiKey(ServerWebExchange exchange) {
        String authHeader = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authHeader != null && authHeader.startsWith(BEARER_PREFIX)) {
            String token = authHeader.substring(BEARER_PREFIX.length()).trim();
            if (token.startsWith("ak-")) {
                return token;
            }
        }

        String apiKey = exchange.getRequest().getHeaders().getFirst(X_API_KEY);
        if (apiKey != null && apiKey.trim().startsWith("ak-")) {
            return apiKey.trim();
        }

        // Gemini 官方 SDK 请求头认证
        String googKey = exchange.getRequest().getHeaders().getFirst(X_GOOG_API_KEY);
        if (googKey != null && googKey.trim().startsWith("ak-")) {
            return googKey.trim();
        }

        // Gemini REST 兼容查询参数 ?key=ak-xxx
        String queryKey = exchange.getRequest().getQueryParams().getFirst("key");
        if (queryKey != null && queryKey.trim().startsWith("ak-")) {
            return queryKey.trim();
        }
        return null;
    }

    /** 校验 key 配置状态，返回 null 表示通过 */
    private String validateConfig(ApiKeyConfigDO config) {
        if (!"ACTIVE".equals(config.getStatus())) {
            return "API key is disabled";
        }
        if (config.getExpireTime() != null && config.getExpireTime().isBefore(LocalDateTime.now())) {
            return "API key has expired";
        }
        if (config.getTotalLimit() != null && config.getUsedCount() >= config.getTotalLimit()) {
            return "API key usage limit exceeded";
        }
        return null;
    }

    /**
     * 根据路径推断协议类型，返回对应格式的 401 错误。
     *
     * @param missingKey true 表示请求完全未携带 API Key（多为扫描/探测流量），不计入请求统计；
     *                    携带了 Key 但校验失败仍记为 REJECTED，便于排查泄露/误配
     */
    private Mono<Void> writeAuthError(ServerWebExchange exchange, String path, String message,
                                      boolean missingKey) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        response.getHeaders().set(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);

        ProtocolType protocol = ProtocolResolver.fromPath(path);
        RequestStatsContext context = exchange.getAttribute(RequestStatsContext.ATTRIBUTE_KEY);
        if (context != null) {
            context.setResponseProtocol(protocol);
        }
        byte[] bytes = toJsonBytes(buildProtocolError(protocol, message));
        Mono<Void> write = response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)));
        if (missingKey) {
            return write;
        }
        return write.doOnSuccess(unused -> requestStatsCollector.collectRejected(context, "AUTH_FAILED", message));
    }

    /** 返回 429 Too Many Requests，携带符合 RFC 9110 规范的相对秒数 Retry-After */
    private Mono<Void> writeRateLimitError(ServerWebExchange exchange, String path, RateLimitResult result) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        response.getHeaders().set(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
        long retryAfterSeconds = Math.max(1L, result.resetAtEpochSeconds() - Instant.now().getEpochSecond());
        response.getHeaders().set(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds));

        ProtocolType protocol = ProtocolResolver.fromPath(path);
        RequestStatsContext context = exchange.getAttribute(RequestStatsContext.ATTRIBUTE_KEY);
        if (context != null) {
            context.setResponseProtocol(protocol);
        }
        Object errorBody = buildRateLimitError(protocol, result);
        byte[] bytes = toJsonBytes(errorBody);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)))
                .doOnSuccess(unused -> requestStatsCollector.collectRejected(context, "RATE_LIMITED",
                        "Rate limit exceeded. Limit: " + result.limit() + ", remaining: " + result.remaining()));
    }

    /** 按协议构建限流错误响应 */
    private Object buildRateLimitError(ProtocolType protocol, RateLimitResult result) {
        String message = "Rate limit exceeded. Limit: " + result.limit() + ", remaining: " + result.remaining();
        return switch (protocol) {
            case ANTHROPIC -> new AnthropicErrorResponse(
                    "error", new AnthropicErrorResponse.ErrorDetail("rate_limit_error", message)
            );
            case GEMINI -> new GeminiErrorResponse(
                    new GeminiErrorResponse.ErrorDetail(429, message, "RESOURCE_EXHAUSTED")
            );
            default -> new OpenAiErrorResponse(
                    new OpenAiErrorResponse.Error(message, "rate_limit_error", "RATE_LIMITED", null)
            );
        };
    }

    /** 按协议构建认证错误响应体 */
    private Object buildProtocolError(ProtocolType protocol, String message) {
        return switch (protocol) {
            case ANTHROPIC -> new AnthropicErrorResponse(
                    "error", new AnthropicErrorResponse.ErrorDetail("authentication_error", message)
            );
            case GEMINI -> new GeminiErrorResponse(
                    new GeminiErrorResponse.ErrorDetail(401, message, "UNAUTHENTICATED")
            );
            default -> new OpenAiErrorResponse(
                    new OpenAiErrorResponse.Error(message, "authentication_error", "AUTH_FAILED", null)
            );
        };
    }

    /** SHA-256 哈希转 hex */
    private String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashBytes);
        } catch (Exception e) {
            log.error("[API Key认证] SHA-256 哈希计算失败", e);
            throw new RuntimeException("Hash computation failed", e);
        }
    }

    private TraceDetails.AdmissionTrace getOrCreateAdmission(RequestStatsContext context) {
        TraceDetails details = context.getOrCreateTraceDetails();
        TraceDetails.AdmissionTrace admission = details.getAdmission();
        if (admission == null) {
            admission = new TraceDetails.AdmissionTrace();
            details.setAdmission(admission);
        }
        return admission;
    }

    private byte[] toJsonBytes(Object obj) {
        try {
            return objectMapper.writeValueAsBytes(obj);
        } catch (JsonProcessingException e) {
            return "{\"error\":{\"message\":\"Unauthorized\",\"type\":\"authentication_error\",\"code\":\"AUTH_FAILED\"}}"
                    .getBytes(StandardCharsets.UTF_8);
        }
    }
}
