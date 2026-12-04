package com.code.aigateway.core.auth;

import com.code.aigateway.admin.mapper.ApiKeyConfigMapper;
import com.code.aigateway.admin.mapper.ApiKeyDailyUsageMapper;
import com.code.aigateway.admin.model.dataobject.ApiKeyConfigDO;
import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.core.ratelimit.RateLimitResult;
import com.code.aigateway.core.ratelimit.RateLimitService;
import com.code.aigateway.core.stats.RequestStatsCollector;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("ApiKeyAuthWebFilter Gemini 鉴权 / Retry-After 相对秒数 与 RateLimitService 降级/并发测试")
class ApiKeyAuthEnhancementTest {

    private ApiKeyConfigMapper apiKeyConfigMapper;
    private ApiKeyDailyUsageMapper apiKeyDailyUsageMapper;
    private RateLimitService rateLimitService;
    private RequestStatsCollector statsCollector;
    private GatewayProperties props;
    private ApiKeyAuthWebFilter filter;

    @BeforeEach
    void setUp() {
        apiKeyConfigMapper = mock(ApiKeyConfigMapper.class);
        apiKeyDailyUsageMapper = mock(ApiKeyDailyUsageMapper.class);
        rateLimitService = mock(RateLimitService.class);
        statsCollector = mock(RequestStatsCollector.class);
        props = new GatewayProperties();
        GatewayProperties.AuthProperties auth = new GatewayProperties.AuthProperties();
        auth.setEnabled(true);
        props.setAuth(auth);
        GatewayProperties.RateLimitProperties rl = new GatewayProperties.RateLimitProperties();
        rl.setEnabled(true);
        rl.setApiKeyCacheTtlSeconds(0); // 关闭缓存方便单测隔离
        props.setRateLimit(rl);
        filter = new ApiKeyAuthWebFilter(props, apiKeyConfigMapper, apiKeyDailyUsageMapper,
                new ObjectMapper(), rateLimitService, statsCollector);
    }

    @Test
    @DisplayName("支持 Gemini 官方 SDK 的 x-goog-api-key 请求头和 ?key= 查询参数鉴权")
    void shouldAuthenticateGeminiHeaderAndQueryParam() {
        ApiKeyConfigDO cfg = new ApiKeyConfigDO();
        cfg.setId(1L);
        cfg.setKeyHash("hash");
        cfg.setKeyPrefix("ak-gem");
        cfg.setStatus("ACTIVE");
        cfg.setUsedCount(0L);
        when(apiKeyConfigMapper.selectByHash(anyString())).thenReturn(cfg);
        when(rateLimitService.checkRateLimit(anyString(), anyInt(), anyInt()))
                .thenReturn(Mono.just(new RateLimitResult(true, 60, 59, Instant.now().getEpochSecond() + 60)));

        // 1. x-goog-api-key header
        AtomicBoolean called1 = new AtomicBoolean(false);
        MockServerWebExchange ex1 = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1beta/models/gemini-2.5-pro:generateContent")
                        .header("x-goog-api-key", "ak-gemini-header-token")
                        .build());
        WebFilterChain chain1 = e -> { called1.set(true); return Mono.empty(); };
        StepVerifier.create(filter.filter(ex1, chain1)).verifyComplete();
        assertTrue(called1.get(), "x-goog-api-key should pass auth");

        // 2. ?key= query param
        AtomicBoolean called2 = new AtomicBoolean(false);
        MockServerWebExchange ex2 = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1beta/models/gemini-2.5-pro:generateContent?key=ak-gemini-query-token")
                        .build());
        WebFilterChain chain2 = e -> { called2.set(true); return Mono.empty(); };
        StepVerifier.create(filter.filter(ex2, chain2)).verifyComplete();
        assertTrue(called2.get(), "?key= query param should pass auth");
    }

    @Test
    @DisplayName("429 响应的 Retry-After 头必须是 RFC 9110 相对秒数，而非 Unix Epoch 时间戳")
    void rateLimitRetryAfterMustBeRelativeSeconds() {
        ApiKeyConfigDO cfg = new ApiKeyConfigDO();
        cfg.setId(1L);
        cfg.setKeyHash("hash-rl");
        cfg.setKeyPrefix("ak-rl");
        cfg.setStatus("ACTIVE");
        cfg.setUsedCount(0L);
        when(apiKeyConfigMapper.selectByHash(anyString())).thenReturn(cfg);
        long resetAt = Instant.now().getEpochSecond() + 45;
        when(rateLimitService.checkRateLimit(anyString(), anyInt(), anyInt()))
                .thenReturn(Mono.just(new RateLimitResult(false, 60, 0, resetAt)));

        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer ak-test-rl")
                        .build());

        StepVerifier.create(filter.filter(exchange, e -> Mono.empty())).verifyComplete();
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, exchange.getResponse().getStatusCode());
        String retryAfter = exchange.getResponse().getHeaders().getFirst(HttpHeaders.RETRY_AFTER);
        assertNotNull(retryAfter);
        long seconds = Long.parseLong(retryAfter);
        assertTrue(seconds >= 1 && seconds <= 60, "Retry-After should be relative seconds (~45), got " + seconds);
    }

    @Test
    @DisplayName("RateLimitService: Redis 故障时自动降级到本地内存限流，并支持并发上限控制")
    @SuppressWarnings("unchecked")
    void rateLimitLocalFallbackAndConcurrencyControl() {
        ReactiveStringRedisTemplate brokenRedis = mock(ReactiveStringRedisTemplate.class);
        when(brokenRedis.execute(any(), anyList(), anyList()))
                .thenReturn(Flux.error(new RuntimeException("Redis down")));

        RateLimitService svc = new RateLimitService(brokenRedis);

        // RPM=2，Redis 挂了后本地降级桶应放行前 2 次、拦截第 3 次
        assertTrue(svc.checkRateLimit("k1", 2, 100).block().allowed());
        assertTrue(svc.checkRateLimit("k1", 2, 100).block().allowed());
        assertFalse(svc.checkRateLimit("k1", 2, 100).block().allowed());

        // 并发流控制：单 Key 最多 2 并发，释放后可重新获取
        assertTrue(svc.tryAcquireConcurrency("k1", 2, 10));
        assertTrue(svc.tryAcquireConcurrency("k1", 2, 10));
        assertFalse(svc.tryAcquireConcurrency("k1", 2, 10));
        svc.releaseConcurrency("k1", true);
        assertTrue(svc.tryAcquireConcurrency("k1", 2, 10));
        svc.releaseConcurrency("k1", true);
        svc.releaseConcurrency("k1", true);
    }
}
