package com.code.aigateway.admin.service;

import com.code.aigateway.admin.mapper.ApiKeyConfigMapper;
import com.code.aigateway.admin.mapper.ApiKeyDailyUsageMapper;
import com.code.aigateway.admin.model.dataobject.ApiKeyConfigDO;
import com.code.aigateway.admin.model.req.RoutePreviewReq;
import com.code.aigateway.admin.model.rsp.RoutePreviewRsp;
import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.core.capability.DefaultCapabilityChecker;
import com.code.aigateway.core.ratelimit.RateLimitService;
import com.code.aigateway.core.resilience.CircuitBreakerManager;
import com.code.aigateway.core.router.AutoRouteSelector;
import com.code.aigateway.core.router.ConfigBasedModelRouter;
import com.code.aigateway.core.router.KeySelectionStrategy;
import com.code.aigateway.core.router.PersistentModelRouter;
import com.code.aigateway.core.router.ProviderKeyEntry;
import com.code.aigateway.core.router.ProviderKeySelector;
import com.code.aigateway.core.router.RouteCandidate;
import com.code.aigateway.core.router.RoutingConfigSnapshot;
import com.code.aigateway.core.router.auto.AutoRouteRequestClassifier;
import com.code.aigateway.core.router.auto.AutoRouteScorer;
import com.code.aigateway.core.runtime.RoutingSnapshotHolder;
import com.code.aigateway.core.trace.TraceDetails;
import com.code.aigateway.sdk.AiGatewaySdk;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * RoutePreviewService 单元测试：覆盖只读预览、不推进轮询指针、能力过滤、RAW_JSON 与 What-If 故障推演。
 */
class RoutePreviewServiceTest {

    private RoutingSnapshotHolder snapshotHolder;
    private ProviderKeySelector keySelector;
    private CircuitBreakerManager circuitBreakerManager;
    private GatewayProperties gatewayProperties;
    private ApiKeyConfigMapper apiKeyConfigMapper;
    private ApiKeyDailyUsageMapper apiKeyDailyUsageMapper;
    private RateLimitService rateLimitService;
    private RoutePreviewService service;

    @BeforeEach
    void setUp() {
        snapshotHolder = new RoutingSnapshotHolder();
        keySelector = new ProviderKeySelector();
        gatewayProperties = new GatewayProperties();
        GatewayProperties.AuthProperties auth = new GatewayProperties.AuthProperties();
        auth.setEnabled(true);
        gatewayProperties.setAuth(auth);
        GatewayProperties.RateLimitProperties rl = new GatewayProperties.RateLimitProperties();
        rl.setEnabled(true);
        gatewayProperties.setRateLimit(rl);
        GatewayProperties.RetryProperties retry = new GatewayProperties.RetryProperties();
        retry.setMaxRetries(2);
        retry.setInitialIntervalMs(500);
        retry.setMaxIntervalMs(5000);
        gatewayProperties.setRetry(retry);
        GatewayProperties.CircuitBreakerProperties cbProps = new GatewayProperties.CircuitBreakerProperties();
        cbProps.setEnabled(true);
        gatewayProperties.setCircuitBreaker(cbProps);

        circuitBreakerManager = new CircuitBreakerManager(gatewayProperties);
        circuitBreakerManager.init();

        DefaultCapabilityChecker capabilityChecker = new DefaultCapabilityChecker();
        AutoRouteRequestClassifier classifier = new AutoRouteRequestClassifier();
        AutoRouteScorer scorer = new AutoRouteScorer();
        AutoRouteSelector autoSelector = new AutoRouteSelector(classifier, scorer, keySelector, capabilityChecker);
        ConfigBasedModelRouter yamlRouter = new ConfigBasedModelRouter(gatewayProperties);
        PersistentModelRouter persistentRouter = new PersistentModelRouter(snapshotHolder, yamlRouter, autoSelector, keySelector);

        apiKeyConfigMapper = mock(ApiKeyConfigMapper.class);
        apiKeyDailyUsageMapper = mock(ApiKeyDailyUsageMapper.class);
        rateLimitService = mock(RateLimitService.class);
        AiGatewaySdk sdk = new AiGatewaySdk(new ObjectMapper());

        service = new RoutePreviewService(
                snapshotHolder, persistentRouter, capabilityChecker, circuitBreakerManager,
                keySelector, classifier, gatewayProperties, apiKeyConfigMapper,
                apiKeyDailyUsageMapper, rateLimitService, sdk);

        snapshotHolder.update(buildTestSnapshot());
    }

    private RoutingConfigSnapshot buildTestSnapshot() {
        List<ProviderKeyEntry> openaiKeys = List.of(
                new ProviderKeyEntry(1L, "sk-openai-1", "sk-open***1111", "主账号", 100, 0),
                new ProviderKeyEntry(2L, "sk-openai-2", "sk-open***2222", "备用1", 100, 1)
        );
        List<ProviderKeyEntry> anthropicKeys = List.of(
                new ProviderKeyEntry(3L, "sk-ant-1", "sk-ant-***3333", "Claude主Key", 100, 0)
        );
        List<ProviderKeyEntry> randomKeys = List.of(
                new ProviderKeyEntry(4L, "sk-rand-1", "sk-rand****4444", "随机A", 300, 1),
                new ProviderKeyEntry(5L, "sk-rand-2", "sk-rand****5555", "随机B", 100, 0)
        );
        Map<String, RoutingConfigSnapshot.ProviderEntry> providers = Map.of(
                "openai-a", new RoutingConfigSnapshot.ProviderEntry(
                        "OPENAI", "openai-a", true, "https://api.openai.com",
                        openaiKeys, KeySelectionStrategy.ROUND_ROBIN, 60, 100,
                        List.of("openai-chat", "anthropic"), Map.of(), "full"),
                "anthropic-b", new RoutingConfigSnapshot.ProviderEntry(
                        "ANTHROPIC", "anthropic-b", true, "https://api.anthropic.com",
                        anthropicKeys, KeySelectionStrategy.FALLBACK, 60, 50,
                        List.of("openai-chat", "anthropic"), Map.of(), "full"),
                "random-c", new RoutingConfigSnapshot.ProviderEntry(
                        "OPENAI", "random-c", true, "https://api.openai.com",
                        randomKeys, KeySelectionStrategy.RANDOM, 60, 40,
                        List.of("openai-chat"), Map.of(), "full")
        );

        RouteCandidate c1 = RouteCandidate.builder()
                .providerType("OPENAI").providerCode("openai-a").targetModel("gpt-4o")
                .providerBaseUrl("https://api.openai.com").providerPriority(100)
                .supportedProtocols(List.of("openai-chat", "anthropic")).build();
        RouteCandidate c2 = RouteCandidate.builder()
                .providerType("ANTHROPIC").providerCode("anthropic-b").targetModel("claude-sonnet-4")
                .providerBaseUrl("https://api.anthropic.com").providerPriority(50)
                .supportedProtocols(List.of("openai-chat", "anthropic")).build();
        RouteCandidate c3 = RouteCandidate.builder()
                .providerType("OPENAI").providerCode("random-c").targetModel("gpt-4o-mini")
                .providerBaseUrl("https://api.openai.com").providerPriority(40)
                .supportedProtocols(List.of("openai-chat")).build();

        return new RoutingConfigSnapshot(
                Map.of("smart-gpt", List.of(c1, c2), "rand-alias", List.of(c3)),
                List.of(),
                providers,
                Map.of(),
                Map.of(),
                List.of(),
                7L,
                "unit-test"
        );
    }

    @Test
    void simulate_readOnlyDoesNotAdvanceRoundRobinPointer() {
        RoutePreviewReq req = new RoutePreviewReq();
        req.setProtocol("openai-chat");
        req.setModel("smart-gpt");

        RoutePreviewRsp first = service.simulate(req).block();
        RoutePreviewRsp second = service.simulate(req).block();

        assertNotNull(first);
        assertNotNull(second);
        assertEquals("READ_ONLY", first.getPreviewMode());
        assertEquals("SUCCESS", first.getOverallStatus());
        assertEquals("openai-a", first.getFinalProviderCode());
        assertEquals("EXACT", first.getTraceDetails().getRouteDecision().getBranch());
        assertEquals("sk-open***1111", first.getTraceDetails().getCandidateAttempts().get(0).getSelectedKeyMasked());
        // 连续两次预演都应命中同一个 Key，说明未推进轮询指针
        assertEquals("sk-open***1111", second.getTraceDetails().getCandidateAttempts().get(0).getSelectedKeyMasked());
        // 第二个候选作为备用处于 STANDBY
        assertEquals("STANDBY", first.getTraceDetails().getCandidateAttempts().get(1).getStatus());
    }

    @Test
    void simulate_capabilityCheckFiltersIncompatibleCandidate() {
        RoutePreviewReq req = new RoutePreviewReq();
        req.setProtocol("openai-chat");
        req.setModel("smart-gpt");
        req.setN(3); // Anthropic 不支持 n > 1

        RoutePreviewRsp rsp = service.simulate(req).block();
        assertNotNull(rsp);
        assertEquals("SUCCESS", rsp.getOverallStatus());
        assertEquals(1, rsp.getTraceDetails().getRouteDecision().getSelectedCandidates().size());
        assertEquals(1, rsp.getTraceDetails().getRouteDecision().getFilteredCandidates().size());
        TraceDetails.FilteredCandidate filtered = rsp.getTraceDetails().getRouteDecision().getFilteredCandidates().get(0);
        assertEquals("anthropic-b", filtered.getProviderCode());
        assertEquals("CAPABILITY_CHECK", filtered.getStage());
        assertEquals("n", filtered.getParam());
    }

    @Test
    void simulate_whatIf429KeyDegradationRecoveryAndExhaustionFailover() {
        // 场景 A：仅 1 个 Key 429，同通道有备用 Key，应内部降级成功恢复
        RoutePreviewReq reqRecover = new RoutePreviewReq();
        reqRecover.setProtocol("openai-chat");
        reqRecover.setModel("smart-gpt");
        RoutePreviewReq.FaultInjection f1 = new RoutePreviewReq.FaultInjection();
        f1.setProviderCode("openai-a");
        f1.setFaultType("RATE_LIMIT_429");
        f1.setRateLimitFailKeys(1);
        reqRecover.setFaultInjections(List.of(f1));

        RoutePreviewRsp rspRecover = service.simulate(reqRecover).block();
        assertNotNull(rspRecover);
        assertEquals("WHAT_IF", rspRecover.getPreviewMode());
        assertEquals("SUCCESS", rspRecover.getOverallStatus());
        assertEquals("openai-a", rspRecover.getFinalProviderCode());
        assertEquals(0, rspRecover.getTraceDetails().getTotalFailovers());
        assertEquals(1, rspRecover.getTraceDetails().getCandidateAttempts().get(0).getKeyDegradations().size());

        // 场景 B：所有 Key 均 429，应先内部降级 1 次，再 Failover 到 anthropic-b 成功
        f1.setRateLimitFailKeys(null);
        RoutePreviewRsp rspFailover = service.simulate(reqRecover).block();
        assertNotNull(rspFailover);
        assertEquals("SUCCESS", rspFailover.getOverallStatus());
        assertEquals("anthropic-b", rspFailover.getFinalProviderCode());
        assertEquals(1, rspFailover.getTraceDetails().getTotalFailovers());
        assertEquals("FAILED", rspFailover.getTraceDetails().getCandidateAttempts().get(0).getStatus());
        assertEquals("SWITCH_NEXT", rspFailover.getTraceDetails().getCandidateAttempts().get(0).getFailoverDecision().getAction());
        assertEquals("SUCCESS", rspFailover.getTraceDetails().getCandidateAttempts().get(1).getStatus());
    }

    @Test
    void simulate_whatIf500RetriesAndFailover_vs_401FastFail() {
        // 500 -> 退避重试 2 次 -> Failover 到第二个候选成功
        RoutePreviewReq req500 = new RoutePreviewReq();
        req500.setProtocol("openai-chat");
        req500.setModel("smart-gpt");
        RoutePreviewReq.FaultInjection f500 = new RoutePreviewReq.FaultInjection();
        f500.setProviderCode("openai-a");
        f500.setFaultType("SERVER_ERROR_500");
        req500.setFaultInjections(List.of(f500));

        RoutePreviewRsp rsp500 = service.simulate(req500).block();
        assertNotNull(rsp500);
        assertEquals("SUCCESS", rsp500.getOverallStatus());
        assertEquals("anthropic-b", rsp500.getFinalProviderCode());
        assertEquals(2, rsp500.getTraceDetails().getTotalRetries());
        assertEquals(2, rsp500.getTraceDetails().getCandidateAttempts().get(0).getRetryEvents().size());

        // 401 -> 快速失败，不重试、不 Failover，第二个候选保持 STANDBY
        RoutePreviewReq req401 = new RoutePreviewReq();
        req401.setProtocol("openai-chat");
        req401.setModel("smart-gpt");
        RoutePreviewReq.FaultInjection f401 = new RoutePreviewReq.FaultInjection();
        f401.setProviderCode("openai-a");
        f401.setFaultType("AUTH_ERROR_401");
        req401.setFaultInjections(List.of(f401));

        RoutePreviewRsp rsp401 = service.simulate(req401).block();
        assertNotNull(rsp401);
        assertEquals("ERROR", rsp401.getOverallStatus());
        assertEquals("UPSTREAM", rsp401.getTerminalStage());
        assertEquals("FAST_FAIL", rsp401.getTraceDetails().getCandidateAttempts().get(0).getFailoverDecision().getAction());
        assertEquals("STANDBY", rsp401.getTraceDetails().getCandidateAttempts().get(1).getStatus());
    }

    @Test
    void simulate_streamMidErrorIgnoredForNonStreamRequest() {
        RoutePreviewReq req = new RoutePreviewReq();
        req.setProtocol("openai-chat");
        req.setModel("smart-gpt");
        req.setStream(false);
        RoutePreviewReq.FaultInjection f = new RoutePreviewReq.FaultInjection();
        f.setProviderCode("openai-a");
        f.setFaultType("STREAM_MID_ERROR");
        req.setFaultInjections(List.of(f));

        // 非流式请求不适用“首 Token 后中断”，按正常成功演示
        RoutePreviewRsp nonStream = service.simulate(req).block();
        assertNotNull(nonStream);
        assertEquals("SUCCESS", nonStream.getOverallStatus());
        TraceDetails.CandidateAttempt attempt = nonStream.getTraceDetails().getCandidateAttempts().get(0);
        assertEquals("SUCCESS", attempt.getStatus());
        assertEquals("NONE", attempt.getFailoverDecision().getAction());
        assertTrue(attempt.getFailoverDecision().getReason().contains("不适用"));

        // 流式请求下才是 STREAM_ABORT
        req.setStream(true);
        RoutePreviewRsp stream = service.simulate(req).block();
        assertNotNull(stream);
        assertEquals("ERROR", stream.getOverallStatus());
        assertEquals("STREAMING", stream.getTerminalStage());
        assertEquals("STREAM_ABORT", stream.getTraceDetails().getCandidateAttempts().get(0).getFailoverDecision().getAction());
    }

    @Test
    void simulate_contextLengthExceededAfterCircuitOpen_reportsCircuitOpenLikeRealFailover() {
        // 与 FailoverStrategy.buildAllFailedException 对齐：候选中混有熔断跳过（非 actionable）时，
        // 最终错误码不是 CONTEXT_LENGTH_EXCEEDED 而是 PROVIDER_CIRCUIT_OPEN
        RoutePreviewReq req = new RoutePreviewReq();
        req.setProtocol("openai-chat");
        req.setModel("smart-gpt");
        RoutePreviewReq.FaultInjection circuit = new RoutePreviewReq.FaultInjection();
        circuit.setProviderCode("openai-a");
        circuit.setFaultType("CIRCUIT_OPEN");
        RoutePreviewReq.FaultInjection tooLong = new RoutePreviewReq.FaultInjection();
        tooLong.setProviderCode("anthropic-b");
        tooLong.setFaultType("CONTEXT_LENGTH_EXCEEDED");
        req.setFaultInjections(List.of(circuit, tooLong));

        RoutePreviewRsp rsp = service.simulate(req).block();
        assertNotNull(rsp);
        assertEquals("ERROR", rsp.getOverallStatus());
        assertEquals("FAILOVER", rsp.getTerminalStage());
        assertEquals("PROVIDER_CIRCUIT_OPEN", rsp.getErrorCode());

        // 所有候选都因上下文超限失败（actionable 且错误码唯一）时，透传 CONTEXT_LENGTH_EXCEEDED
        RoutePreviewReq.FaultInjection tooLongFirst = new RoutePreviewReq.FaultInjection();
        tooLongFirst.setProviderCode("openai-a");
        tooLongFirst.setFaultType("CONTEXT_LENGTH_EXCEEDED");
        RoutePreviewReq allTooLong = new RoutePreviewReq();
        allTooLong.setProtocol("openai-chat");
        allTooLong.setModel("smart-gpt");
        allTooLong.setFaultInjections(List.of(tooLongFirst, tooLong));
        RoutePreviewRsp allRsp = service.simulate(allTooLong).block();
        assertNotNull(allRsp);
        assertEquals("ERROR", allRsp.getOverallStatus());
        assertEquals("CONTEXT_LENGTH_EXCEEDED", allRsp.getErrorCode());
    }

    @Test
    void simulate_randomStrategyKeyPoolDoesNotClaimDegradationOrder() {
        RoutePreviewReq req = new RoutePreviewReq();
        req.setProtocol("openai-chat");
        req.setModel("rand-alias");

        RoutePreviewRsp rsp = service.simulate(req).block();
        assertNotNull(rsp);
        assertEquals("random-c", rsp.getFinalProviderCode());
        RoutePreviewRsp.CandidateKeyPoolPreview pool = rsp.getKeyPoolPreviews().get(0);
        assertEquals("RANDOM", pool.getStrategy());
        assertNotNull(pool.getDegradationOrderNote());
        assertTrue(pool.getDegradationOrderNote().contains("随机"));
        assertTrue(pool.getKeys().stream().allMatch(k -> k.getDegradationOrder() == null));
    }

    @Test
    void simulate_rawJsonAnthropicAndAdmissionRateLimitRejection() {
        ApiKeyConfigDO keyDO = new ApiKeyConfigDO();
        keyDO.setId(99L);
        keyDO.setName("prod-key");
        keyDO.setKeyPrefix("ak-prod99");
        keyDO.setKeyHash("hash-99");
        keyDO.setStatus("ACTIVE");
        keyDO.setRpmLimit(10);
        keyDO.setHourlyLimit(100);
        when(apiKeyConfigMapper.selectById(99L)).thenReturn(keyDO);
        when(rateLimitService.peekRateLimit(eq("hash-99"), eq(10), eq(100)))
                .thenReturn(Mono.just(new RateLimitService.RateLimitPeek(false, 10, 10, 0, 100, 20, 80, true)));

        RoutePreviewReq req = new RoutePreviewReq();
        req.setMode("RAW_JSON");
        req.setProtocol("anthropic");
        req.setApiKeyConfigId(99L);
        req.setRawJson("""
                {
                  "model": "smart-gpt",
                  "max_tokens": 1024,
                  "stream": true,
                  "messages": [{"role": "user", "content": "hello"}]
                }
                """);

        StepVerifier.create(service.simulate(req))
                .assertNext(rsp -> {
                    assertEquals("REJECTED", rsp.getOverallStatus());
                    assertEquals("RATE_LIMIT", rsp.getTerminalStage());
                    assertEquals("RATE_LIMITED", rsp.getErrorCode());
                    assertEquals("EXCEEDED", rsp.getTraceDetails().getAdmission().getRateLimitStatus());
                    // 虽然被限流拒绝，依然展示了后续会被跳过的路由规划
                    assertEquals(2, rsp.getTraceDetails().getRouteDecision().getSelectedCandidates().size());
                    assertEquals("SKIPPED", rsp.getTraceDetails().getCandidateAttempts().get(0).getStatus());
                })
                .verifyComplete();
    }
}
