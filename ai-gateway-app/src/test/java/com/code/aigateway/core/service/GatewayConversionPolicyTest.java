package com.code.aigateway.core.service;

import com.code.aigateway.core.capability.DefaultCapabilityChecker;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.core.protocol.ProtocolAdapter;
import com.code.aigateway.core.resilience.FailoverStrategy;
import com.code.aigateway.core.router.ModelRouter;
import com.code.aigateway.core.router.RouteResult;
import com.code.aigateway.core.stats.ActiveRequestTracker;
import com.code.aigateway.core.stats.RequestStatsCollector;
import com.code.aigateway.core.stats.RequestStatsContext;
import com.code.aigateway.provider.ProviderClient;
import com.code.aigateway.provider.ProviderClientFactory;
import com.code.aigateway.provider.ProviderType;
import com.code.aigateway.provider.util.ProviderTestUtil;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class GatewayConversionPolicyTest {
    private final ModelRouter router = mock(ModelRouter.class);
    private final RequestStatsCollector stats = mock(RequestStatsCollector.class);
    private final ProviderClientFactory factory = mock(ProviderClientFactory.class);
    private final ChatGatewayService gateway = new ChatGatewayService(router, new DefaultCapabilityChecker(),
            factory, stats, new FailoverStrategy(ProviderTestUtil.noopCircuitBreakerManager()),
            mock(ActiveRequestTracker.class), new ObjectMapper());
    private final RouteResult chat = RouteResult.builder().providerName("chat").providerType(ProviderType.OPENAI)
            .targetModel("model").build();
    private final RouteResult gemini = RouteResult.builder().providerName("gemini").providerType(ProviderType.GEMINI)
            .targetModel("model").build();

    @Test
    void everyCandidateMustSupportTheOperation() {
        var request = new UnifiedRequest();
        request.setRequestProtocol("openai-embedding");
        when(router.routeAll(request)).thenReturn(List.of(gemini, chat, gemini));
        var context = new RequestStatsContext();
        assertThat(gateway.resolveCandidates(request, context)).containsExactly(chat);
        assertThat(context.getRouteResult()).isEqualTo(chat);
        when(router.routeAll(request)).thenReturn(List.of(gemini));
        assertThatThrownBy(() -> gateway.resolveCandidates(request, context)).isInstanceOf(GatewayException.class);
    }

    @Test
    void failedOutputConversionIsRecordedAsFailure() {
        var request = new UnifiedRequest();
        request.setRequestProtocol("rerank");
        var adapter = mock(ProtocolAdapter.class);
        var context = new RequestStatsContext();
        var response = new UnifiedResponse();
        var client = mock(ProviderClient.class);
        when(router.routeAll(request)).thenReturn(List.of(chat));
        when(adapter.parse("payload")).thenReturn(request);
        when(factory.getClient(ProviderType.OPENAI)).thenReturn(client);
        when(client.rerank(request)).thenReturn(Mono.just(response));
        var error = new IllegalArgumentException("invalid result");
        when(adapter.encodeResponse(response)).thenThrow(error);
        StepVerifier.create(gateway.executeNonStreaming("payload", adapter, context, ProviderClient::rerank))
                .expectErrorMatches(ex -> ex == error).verify();
        verify(stats).collectError(context, error);
        verify(stats, never()).collectSuccess(any(), any());
    }
}
