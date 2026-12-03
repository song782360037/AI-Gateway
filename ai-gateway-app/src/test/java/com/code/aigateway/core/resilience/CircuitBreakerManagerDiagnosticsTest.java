package com.code.aigateway.core.resilience;

import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.core.trace.TraceDetails;
import com.code.aigateway.sdk.error.ErrorCode;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CircuitBreakerManager 诊断信息测试：验证熔断打开时的失败率、阈值、最近错误与重置清理。
 */
class CircuitBreakerManagerDiagnosticsTest {

    @Test
    void getDiagnostics_recordsFailureRateAndLastErrorWhenCircuitOpens() {
        GatewayProperties props = new GatewayProperties();
        GatewayProperties.CircuitBreakerProperties cbProps = new GatewayProperties.CircuitBreakerProperties();
        cbProps.setEnabled(true);
        cbProps.setSlidingWindowSize(4);
        cbProps.setMinimumNumberOfCalls(4);
        cbProps.setFailureRateThreshold(50.0f);
        cbProps.setWaitDurationInOpenStateMs(30000);
        props.setCircuitBreaker(cbProps);

        CircuitBreakerManager manager = new CircuitBreakerManager(props);
        manager.init();

        CircuitBreaker cb = manager.getOrCreate("openai-a", "gpt-4o");
        GatewayException err = new GatewayException(ErrorCode.PROVIDER_SERVER_ERROR, "upstream overloaded", null, 503, "server_error");
        for (int i = 0; i < 4; i++) {
            cb.onError(120, java.util.concurrent.TimeUnit.MILLISECONDS, err);
        }

        TraceDetails.CircuitBreakerInfo info = manager.getDiagnostics("openai-a", "gpt-4o");
        assertEquals("OPEN", info.getState());
        assertEquals(100.0f, info.getFailureRate());
        assertEquals(4, info.getBufferedCalls());
        assertEquals(4, info.getFailedCalls());
        assertNotNull(info.getTriggerReason());
        assertTrue(info.getTriggerReason().contains("失败率"));
        assertNotNull(info.getLastErrorMessage());
        assertTrue(info.getLastErrorMessage().contains("503"));
        assertNotNull(info.getRemainingOpenMs());
        assertTrue(info.getRemainingOpenMs() > 0);
        assertEquals(1, manager.listAbnormalCircuits().size());

        assertTrue(manager.resetCircuit("openai-a", "gpt-4o"));
        assertEquals("CLOSED", manager.getDiagnostics("openai-a", "gpt-4o").getState());
        assertTrue(manager.listAbnormalCircuits().isEmpty());
    }

    @Test
    void retainDiagnostics_evictsStatesOfProvidersMissingFromSnapshot() {
        GatewayProperties props = new GatewayProperties();
        GatewayProperties.CircuitBreakerProperties cbProps = new GatewayProperties.CircuitBreakerProperties();
        cbProps.setEnabled(true);
        props.setCircuitBreaker(cbProps);

        CircuitBreakerManager manager = new CircuitBreakerManager(props);
        manager.init();

        GatewayException err = new GatewayException(ErrorCode.PROVIDER_SERVER_ERROR, "boom");
        manager.getOrCreate("openai-a", "gpt-4o").onError(10, java.util.concurrent.TimeUnit.MILLISECONDS, err);
        manager.getOrCreate("gone-b", "old-model").onError(10, java.util.concurrent.TimeUnit.MILLISECONDS, err);

        // 快照刷新后只剩 openai-a：gone-b 的诊断状态应被清理，openai-a 的保留
        assertEquals(1, manager.retainDiagnostics(java.util.List.of("openai-a")));
        assertNotNull(manager.getDiagnostics("openai-a", "gpt-4o").getLastErrorMessage());
        assertNull(manager.getDiagnostics("gone-b", "old-model").getLastErrorMessage());
        // 幂等：再次清理无条目可删
        assertEquals(0, manager.retainDiagnostics(java.util.List.of("openai-a")));
    }
}
