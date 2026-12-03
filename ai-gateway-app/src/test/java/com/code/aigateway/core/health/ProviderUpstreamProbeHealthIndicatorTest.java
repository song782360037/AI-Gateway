package com.code.aigateway.core.health;

import com.code.aigateway.admin.model.rsp.ConnectionTestResult;
import com.code.aigateway.admin.service.ProviderConnectionTestService;
import com.code.aigateway.core.router.RoutingConfigSnapshot;
import com.code.aigateway.core.router.RoutingConfigSnapshot.ProviderEntry;
import com.code.aigateway.core.runtime.RoutingSnapshotHolder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;
import reactor.test.StepVerifier;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProviderUpstreamProbeHealthIndicatorTest {

    private final RoutingSnapshotHolder snapshotHolder = mock(RoutingSnapshotHolder.class);
    private final ProviderConnectionTestService connectionTestService = mock(ProviderConnectionTestService.class);

    private ProviderUpstreamProbeHealthIndicator indicator(long ttlSeconds) {
        return new ProviderUpstreamProbeHealthIndicator(snapshotHolder, connectionTestService, true, ttlSeconds);
    }

    private void snapshot(Map<String, ProviderEntry> providers) {
        when(snapshotHolder.get()).thenReturn(new RoutingConfigSnapshot(
                Map.of(), List.of(), providers, Map.of(), Map.of(), List.of(), 7L, "test"));
    }

    private ProviderEntry provider(String code, boolean enabled) {
        return new ProviderEntry("OPENAI", code, enabled, "https://example.invalid", List.of(), null, 10, 1,
                List.of("OPENAI"), Map.of(), null);
    }

    private void probeResult(String code, boolean success, long latencyMs) {
        ProviderConnectionTestService.TestContext ctx =
                new ProviderConnectionTestService.TestContext(code, null, "https://example.invalid", "k");
        when(connectionTestService.loadTestContextByProviderCode(code)).thenReturn(ctx);
        when(connectionTestService.executeTest(ctx)).thenReturn(reactor.core.publisher.Mono.just(
                success ? ConnectionTestResult.builder().success(true).latencyMs(latencyMs).build()
                        : ConnectionTestResult.builder().success(false).errorMessage("boom").errorType("NETWORK").build()));
    }

    @Test
    @DisplayName("快照未加载：DOWN")
    void snapshotNotLoaded() {
        when(snapshotHolder.get()).thenReturn(null);
        StepVerifier.create(indicator(60).health()).assertNext(h -> {
            assertThat(h.getStatus()).isEqualTo(Status.DOWN);
            assertThat(h.getDetails()).containsEntry("reason", "routing snapshot not loaded");
        }).verifyComplete();
    }

    @Test
    @DisplayName("没有启用的提供商：DOWN 并说明原因")
    void noEnabledProviders() {
        snapshot(Map.of("disabled", provider("disabled", false)));
        StepVerifier.create(indicator(60).health()).assertNext(h -> {
            assertThat(h.getStatus()).isEqualTo(Status.DOWN);
            assertThat(h.getDetails()).containsEntry("reason", "no enabled providers");
        }).verifyComplete();
    }

    @Test
    @DisplayName("全部可达：UP；禁用的提供商不探测")
    void allReachable() {
        snapshot(new LinkedHashMap<>(Map.of("a", provider("a", true), "b", provider("b", true), "off", provider("off", false))));
        probeResult("a", true, 120);
        probeResult("b", true, 80);

        StepVerifier.create(indicator(60).health()).assertNext(h -> {
            assertThat(h.getStatus()).isEqualTo(Status.UP);
            assertThat(h.getDetails()).containsEntry("totalProviders", 2).containsEntry("reachableProviders", 2L);
            @SuppressWarnings("unchecked")
            Map<String, Map<String, Object>> providers = (Map<String, Map<String, Object>>) h.getDetails().get("providers");
            assertThat(providers).containsOnlyKeys("a", "b");
            assertThat(providers.get("a")).containsEntry("status", "UP").containsEntry("latencyMs", 120L);
        }).verifyComplete();
        verify(connectionTestService, times(0)).loadTestContextByProviderCode("off");
    }

    @Test
    @DisplayName("部分不可达：DEGRADED；全部不可达：DOWN")
    void partialAndTotalFailure() {
        snapshot(new LinkedHashMap<>(Map.of("a", provider("a", true), "b", provider("b", true))));
        probeResult("a", true, 120);
        probeResult("b", false, 0);

        StepVerifier.create(indicator(60).health()).assertNext(h -> assertThat(h.getStatus())
                .isEqualTo(new Status("DEGRADED"))).verifyComplete();
        Health degraded = indicator(60).health().block();
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> providers = (Map<String, Map<String, Object>>) degraded.getDetails().get("providers");
        assertThat(providers.get("b")).containsEntry("reason", "boom");

        ProviderUpstreamProbeHealthIndicator allDown = indicator(60);
        probeResult("a", false, 0);
        // 换新的 provider code 避开缓存
        snapshot(new LinkedHashMap<>(Map.of("c", provider("c", true))));
        when(connectionTestService.loadTestContextByProviderCode("c")).thenReturn(null);
        when(connectionTestService.getLoadFailureReason()).thenReturn("无可用 API Key");
        StepVerifier.create(allDown.health()).assertNext(h -> {
            assertThat(h.getStatus()).isEqualTo(Status.DOWN);
            assertThat(h.getDetails()).containsEntry("reachableProviders", 0L);
        }).verifyComplete();
    }

    @Test
    @DisplayName("TTL 内复用缓存，不重复探测")
    void cachesWithinTtl() {
        snapshot(Map.of("a", provider("a", true)));
        probeResult("a", true, 120);

        ProviderUpstreamProbeHealthIndicator indicator = indicator(60);
        indicator.health().block();
        indicator.health().block();

        verify(connectionTestService, times(1)).executeTest(any());
    }

    @Test
    @DisplayName("探测抛出异常时按不可达处理，不影响整体响应")
    void probeErrorIsDown() {
        snapshot(Map.of("a", provider("a", true)));
        when(connectionTestService.loadTestContextByProviderCode("a")).thenThrow(new IllegalStateException("db down"));

        StepVerifier.create(indicator(60).health()).assertNext(h -> assertThat(h.getStatus()).isEqualTo(Status.DOWN))
                .verifyComplete();
    }
}
