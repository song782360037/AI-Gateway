package com.code.aigateway.core.resilience;

import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.core.GatewayMetadataKeys;
import com.code.aigateway.core.controller.DeferredStreamResponse;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.core.router.AutoRouteSelector;
import com.code.aigateway.core.router.ConfigBasedModelRouter;
import com.code.aigateway.core.router.KeySelectionStrategy;
import com.code.aigateway.core.router.PersistentModelRouter;
import com.code.aigateway.core.router.PromptCacheAffinityRouter;
import com.code.aigateway.core.router.ProviderKeyEntry;
import com.code.aigateway.core.router.ProviderKeySelector;
import com.code.aigateway.core.router.RouteCandidate;
import com.code.aigateway.core.router.RouteResult;
import com.code.aigateway.core.router.RoutingConfigSnapshot;
import com.code.aigateway.core.router.auto.AutoRequestProfile;
import com.code.aigateway.core.router.auto.AutoRouteScore;
import com.code.aigateway.core.router.auto.AutoRouteScorer;
import com.code.aigateway.core.runtime.RoutingSnapshotHolder;
import com.code.aigateway.core.stats.RequestStatsContext;
import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.model.UnifiedRequest;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

@DisplayName("熔断异常隔离、延迟 HTTP 200 流式桥接、Prompt Cache 粘性与动态评分测试")
class ResilienceAndRoutingEnhancementTest {

    @Test
    @DisplayName("CircuitBreakerManager: 客户端 400/404 不计入熔断，上游 5xx 触发熔断")
    void circuitBreakerIgnoresClientErrorsAndTripsOnServerErrors() {
        GatewayProperties props = new GatewayProperties();
        GatewayProperties.CircuitBreakerProperties cbProps = new GatewayProperties.CircuitBreakerProperties();
        cbProps.setEnabled(true);
        cbProps.setMinimumNumberOfCalls(4);
        cbProps.setSlidingWindowSize(4);
        cbProps.setFailureRateThreshold(50f);
        props.setCircuitBreaker(cbProps);

        CircuitBreakerManager manager = new CircuitBreakerManager(props);
        manager.init();

        CircuitBreaker cb = manager.getOrCreate("openai-a", "gpt-4o");

        // 连续 6 次上游 400 / 404 不应触发熔断
        for (int i = 0; i < 6; i++) {
            ErrorCode errCode = (i % 2 == 0) ? ErrorCode.PROVIDER_BAD_REQUEST : ErrorCode.PROVIDER_RESOURCE_NOT_FOUND;
            Mono<String> badReq = Mono.<String>error(new GatewayException(errCode, "client error"))
                    .transformDeferred(CircuitBreakerOperator.of(cb));
            StepVerifier.create(badReq).expectError(GatewayException.class).verify();
        }
        assertFalse(manager.isCircuitOpen("openai-a", "gpt-4o"), "400/404 must not open circuit breaker");

        // 连续 4 次上游 5xx 应触发熔断
        for (int i = 0; i < 4; i++) {
            Mono<String> srvErr = Mono.<String>error(new GatewayException(ErrorCode.PROVIDER_ERROR, "upstream 500"))
                    .transformDeferred(CircuitBreakerOperator.of(cb));
            StepVerifier.create(srvErr).expectError(GatewayException.class).verify();
        }
        assertTrue(manager.isCircuitOpen("openai-a", "gpt-4o"), "5xx errors must open circuit breaker");
        assertEquals(CircuitBreaker.State.OPEN, cb.getState());
    }

    @Test
    @DisplayName("DeferredStreamResponse: 首帧前错误直接外抛；首帧后返回 200 并转发全部帧与下游取消信号")
    @SuppressWarnings("unchecked")
    void deferredStreamResponseBehavior() {
        // 1. 首帧前出错：Mono 直接 error，不提前提交 200
        GatewayException rateLimitEx = new GatewayException(ErrorCode.RATE_LIMITED, "429", null, 429, "rate_limit", 12L);
        StepVerifier.create(DeferredStreamResponse.wrap(Flux.error(rateLimitEx), MediaType.TEXT_EVENT_STREAM))
                .expectErrorSatisfies(ex -> {
                    assertInstanceOf(GatewayException.class, ex);
                    assertEquals(12L, ((GatewayException) ex).getRetryAfterSeconds());
                })
                .verify();

        // 2. 正常流：收到首帧后提交 200，所有帧完整下发
        ResponseEntity<?> resp = DeferredStreamResponse.wrap(Flux.just("f1", "f2", "f3"), MediaType.TEXT_EVENT_STREAM).block();
        assertNotNull(resp);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        Flux<String> body = (Flux<String>) resp.getBody();
        StepVerifier.create(body).expectNext("f1", "f2", "f3").verifyComplete();

        // 3. 下游取消传播到上游
        AtomicBoolean upstreamCancelled = new AtomicBoolean(false);
        Flux<String> infinite = Flux.just("first").concatWith(Flux.<String>never())
                .doOnCancel(() -> upstreamCancelled.set(true));
        ResponseEntity<?> resp2 = DeferredStreamResponse.wrap(infinite, MediaType.TEXT_EVENT_STREAM).block();
        assertNotNull(resp2);
        StepVerifier.create(((Flux<String>) resp2.getBody()).take(1))
                .expectNext("first")
                .verifyComplete();
        assertTrue(upstreamCancelled.get(), "downstream cancel must dispose upstream");
    }

    @Test
    @DisplayName("PromptCacheAffinityRouter + PersistentModelRouter: 亲和优先级、同优先级轮转负载均衡与粘性提升")
    void stickyRoutingAndEqualPriorityLoadBalancing() {
        PromptCacheAffinityRouter affinityRouter = new PromptCacheAffinityRouter();

        // 优先级：prompt_cache_key > session header
        UnifiedRequest reqWithBoth = new UnifiedRequest();
        reqWithBoth.setModel("claude-sonnet-4-6");
        reqWithBoth.setRequestProtocol("anthropic");
        reqWithBoth.setNativeHistory(Map.of("prompt_cache_key", "cache-key-1"));
        RequestStatsContext stats = new RequestStatsContext();
        stats.setInboundHeader("x-session-id", "sess-99");
        reqWithBoth.setInternalContext(new HashMap<>(Map.of(GatewayMetadataKeys.STATS_CONTEXT, stats)));
        assertEquals("pck:claude-sonnet-4-6:cache-key-1", affinityRouter.resolveAffinityKey(reqWithBoth));

        // 仅会话头
        UnifiedRequest reqSession = new UnifiedRequest();
        reqSession.setModel("claude-sonnet-4-6");
        reqSession.setRequestProtocol("anthropic");
        reqSession.setInternalContext(new HashMap<>(Map.of(GatewayMetadataKeys.STATS_CONTEXT, stats)));
        String sessKey = affinityRouter.resolveAffinityKey(reqSession);
        assertEquals("sess:claude-sonnet-4-6:sess-99", sessKey);

        // 构建两个同优先级 (priority=10) 候选通道
        RouteCandidate c1 = RouteCandidate.builder()
                .providerType("anthropic").providerCode("p-1").targetModel("claude-sonnet-4-6")
                .providerBaseUrl("https://p1.test").providerPriority(10).supportedProtocols(List.of("ANTHROPIC")).build();
        RouteCandidate c2 = RouteCandidate.builder()
                .providerType("anthropic").providerCode("p-2").targetModel("claude-sonnet-4-6")
                .providerBaseUrl("https://p2.test").providerPriority(10).supportedProtocols(List.of("ANTHROPIC")).build();

        Map<String, RoutingConfigSnapshot.ProviderEntry> providerMap = new LinkedHashMap<>();
        providerMap.put("p-1", new RoutingConfigSnapshot.ProviderEntry(
                "anthropic", "p-1", true, "https://p1.test",
                List.of(new ProviderKeyEntry(11L, "k11", "k11***", 100, 0)),
                KeySelectionStrategy.ROUND_ROBIN, 60, 10, List.of("ANTHROPIC"), Map.of(), "full"));
        providerMap.put("p-2", new RoutingConfigSnapshot.ProviderEntry(
                "anthropic", "p-2", true, "https://p2.test",
                List.of(new ProviderKeyEntry(21L, "k21", "k21***", 100, 0),
                        new ProviderKeyEntry(22L, "k22", "k22***", 100, 1)),
                KeySelectionStrategy.FALLBACK, 60, 10, List.of("ANTHROPIC"), Map.of(), "full"));

        RoutingSnapshotHolder holder = new RoutingSnapshotHolder();
        holder.update(new RoutingConfigSnapshot(
                Map.of("claude-sonnet-4-6", List.of(c1, c2)), List.of(), providerMap,
                Map.of(), Map.of(), List.of(), 1L, "test"));

        PersistentModelRouter router = new PersistentModelRouter(
                holder, mock(ConfigBasedModelRouter.class), mock(AutoRouteSelector.class), new ProviderKeySelector());
        ReflectionTestUtils.setField(router, "promptCacheAffinityRouter", affinityRouter);

        // 无粘性时，同优先级多通道自动轮转负载均衡
        UnifiedRequest plain = new UnifiedRequest();
        plain.setModel("claude-sonnet-4-6");
        plain.setRequestProtocol("anthropic");
        String first = router.routeAll(plain).get(0).getProviderName();
        String second = router.routeAll(plain).get(0).getProviderName();
        assertNotEquals(first, second, "equal-priority providers should round-robin balance");

        // 记录亲和绑定到 (p-2, keyId=22L)，后续同会话请求必须稳定命中 p-2 且使用 Key 22
        affinityRouter.recordBinding(sessKey, "p-2", 22L);
        for (int i = 0; i < 4; i++) {
            List<RouteResult> results = router.routeAll(reqSession);
            assertEquals("p-2", results.get(0).getProviderName());
            assertEquals(22L, results.get(0).getProviderKeyId());
        }
    }

    @Test
    @DisplayName("RuntimeMetricsTracker + AutoRouteScorer: 冷启动不干扰静态分，样本充足后按 70/30 融合实时可靠性与延迟")
    void runtimeMetricsDynamicScoring() {
        RuntimeMetricsTracker tracker = new RuntimeMetricsTracker();
        AutoRouteScorer scorer = new AutoRouteScorer();
        ReflectionTestUtils.setField(scorer, "runtimeMetricsTracker", tracker);

        RouteCandidate candidate = RouteCandidate.builder()
                .providerCode("openai-main")
                .targetModel("gpt-4o")
                .qualityScore(80)
                .latencyScore(90)
                .costScore(70)
                .reliabilityScore(100)
                .providerPriority(10)
                .build();
        AutoRequestProfile fastProfile = new AutoRequestProfile(
                false, false, false, false, false, false, 100, 100,
                AutoRequestProfile.Complexity.NORMAL, AutoRequestProfile.Intent.FAST);

        // 仅 3 条样本（<5 冷启动保护）：保持纯静态评分
        for (int i = 0; i < 3; i++) {
            tracker.recordFailure("openai-main", "gpt-4o");
        }
        AutoRouteScore coldScore = scorer.score(candidate, fastProfile);
        assertEquals(100.0, coldScore.reliabilityScore(), 0.001);
        assertEquals(90.0, coldScore.policyFitScore(), 0.001);

        // 再追加 3 次失败（共 6 次失败，EWMA 成功率 = 0%）：可靠性应被动态拉低至 100 * 0.7 + 0 * 0.3 = 70
        for (int i = 0; i < 3; i++) {
            tracker.recordFailure("openai-main", "gpt-4o");
        }
        AutoRouteScore degradedScore = scorer.score(candidate, fastProfile);
        assertEquals(70.0, degradedScore.reliabilityScore(), 0.001);
        assertTrue(degradedScore.totalScore() < coldScore.totalScore());
    }
}
