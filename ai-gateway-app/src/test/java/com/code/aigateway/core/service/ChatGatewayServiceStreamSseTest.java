package com.code.aigateway.core.service;

import com.code.aigateway.api.request.OpenAiChatCompletionRequest;
import com.code.aigateway.core.capability.CapabilityChecker;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.code.aigateway.sdk.model.UnifiedUsage;
import com.code.aigateway.core.protocol.OpenAiChatProtocolAdapter;
import com.code.aigateway.core.protocol.OpenAiResponsesProtocolAdapter;
import com.code.aigateway.core.protocol.GeminiProtocolAdapter;
import com.code.aigateway.core.resilience.FailoverStrategy;
import com.code.aigateway.core.router.ModelRouter;
import com.code.aigateway.core.router.RouteResult;
import com.code.aigateway.core.stats.RequestStatsCollector;
import com.code.aigateway.core.stats.RequestStatsContext;
import com.code.aigateway.core.stats.StatsRequestInfo;
import com.code.aigateway.provider.ProviderClient;
import com.code.aigateway.provider.ProviderClientFactory;
import com.code.aigateway.provider.ProviderType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatGatewayServiceStreamSseTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private OpenAiChatProtocolAdapter protocolAdapter;
    private ModelRouter modelRouter;
    private CapabilityChecker capabilityChecker;
    private ProviderClientFactory providerClientFactory;
    private ProviderClient providerClient;
    private RequestStatsCollector requestStatsCollector;
    private ChatGatewayService chatGatewayService;
    private FailoverStrategy failoverStrategy;

    @BeforeEach
    void setUp() {
        // 使用真实的 OpenAiChatProtocolAdapter（委托 SDK 实现，只需 ObjectMapper）
        protocolAdapter = new OpenAiChatProtocolAdapter(objectMapper,
                new com.code.aigateway.sdk.protocol.OpenAiChatProtocolAdapter(objectMapper));
        modelRouter = Mockito.mock(ModelRouter.class);
        capabilityChecker = Mockito.mock(CapabilityChecker.class);
        providerClientFactory = Mockito.mock(ProviderClientFactory.class);
        providerClient = Mockito.mock(ProviderClient.class);
        requestStatsCollector = Mockito.mock(RequestStatsCollector.class);

        // 让 failover 直接执行传入的 function，跳过真实故障转移逻辑
        failoverStrategy = Mockito.mock(FailoverStrategy.class);
        Mockito.when(failoverStrategy.executeStreamWithFailover(
                Mockito.anyList(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    Function<RouteResult, Flux<UnifiedStreamEvent>> fn = invocation.getArgument(1);
                    List<RouteResult> candidates = invocation.getArgument(0);
                    return fn.apply(candidates.get(0));
                });

        chatGatewayService = new ChatGatewayService(
                modelRouter, capabilityChecker, providerClientFactory,
                requestStatsCollector, failoverStrategy, Mockito.mock(com.code.aigateway.core.stats.ActiveRequestTracker.class),
                objectMapper);

        Mockito.when(providerClientFactory.getClient(ProviderType.OPENAI)).thenReturn(providerClient);
    }

    @Test
    void cleanEofAfterPartialContentIsAnError() {
        var request = buildRequest();
        var context = buildStatsContext(request);
        Mockito.when(modelRouter.routeAll(Mockito.any())).thenReturn(List.of(buildRouteResult()));
        Mockito.when(providerClient.streamChat(Mockito.any())).thenReturn(Flux.just(UnifiedStreamEvent.textDelta("partial")));
        StepVerifier.create(streamChat(request, context))
                .assertNext(event -> assertTextChunk(event, "partial", "gpt-5.4"))
                .assertNext(event -> assertTrue(parseJson(event.data()).has("error")))
                .assertNext(event -> assertEquals("[DONE]", event.data()))
                .verifyComplete();
        Mockito.verify(requestStatsCollector).collectError(Mockito.eq(context), Mockito.any());
        Mockito.verify(requestStatsCollector, Mockito.never()).collectStreamSuccess(Mockito.any(), Mockito.any());
    }

    @Test
    void streamChat_textDeltaAndDone_encodeOpenAiChunkContract() {
        OpenAiChatCompletionRequest request = buildRequest();
        RouteResult routeResult = buildRouteResult();

        UnifiedStreamEvent textEvent = new UnifiedStreamEvent();
        textEvent.setType("text_delta");
        textEvent.setTextDelta("你好");

        UnifiedStreamEvent doneEvent = new UnifiedStreamEvent();
        doneEvent.setType("done");
        doneEvent.setFinishReason("stop");

        Mockito.when(modelRouter.routeAll(Mockito.any())).thenReturn(List.of(routeResult));
        Mockito.when(providerClient.streamChat(Mockito.any())).thenReturn(Flux.just(textEvent, doneEvent));

        Flux<ServerSentEvent<String>> flux = streamChat(request, new RequestStatsContext());

        StepVerifier.create(flux)
                .assertNext(first -> assertTextChunk(first, "你好", "gpt-5.4"))
                .assertNext(this::assertDoneChunk)
                .assertNext(last -> assertEquals("[DONE]", last.data()))
                .verifyComplete();
    }

    @Test
    void streamChat_textDelta_recordsFirstTokenLatency() {
        var request = buildRequest();
        var context = buildStatsContext(request);
        Mockito.when(modelRouter.routeAll(Mockito.any())).thenReturn(List.of(buildRouteResult()));

        UnifiedStreamEvent textEvent = new UnifiedStreamEvent();
        textEvent.setType("text_delta");
        textEvent.setTextDelta("你好");
        UnifiedStreamEvent doneEvent = new UnifiedStreamEvent();
        doneEvent.setType("done");

        Mockito.when(providerClient.streamChat(Mockito.any())).thenReturn(Flux.just(textEvent, doneEvent));

        StepVerifier.create(streamChat(request, context)).thenConsumeWhile(e -> true).verifyComplete();

        assertNotNull(context.getFirstTokenLatencyMs());
        assertTrue(context.getFirstTokenLatencyMs() >= 0);
    }

    @Test
    void streamChat_noContentSent_leavesFirstTokenLatencyNull() {
        var request = buildRequest();
        var context = buildStatsContext(request);
        Mockito.when(modelRouter.routeAll(Mockito.any())).thenReturn(List.of(buildRouteResult()));

        UnifiedStreamEvent doneEvent = new UnifiedStreamEvent();
        doneEvent.setType("done");
        Mockito.when(providerClient.streamChat(Mockito.any())).thenReturn(Flux.just(doneEvent));

        StepVerifier.create(streamChat(request, context)).thenConsumeWhile(e -> true).verifyComplete();

        assertEquals(null, context.getFirstTokenLatencyMs());
    }

    @Test
    void streamChat_doneWithoutFinishReason_defaultsToStopAndAppendsDoneMarker() {
        OpenAiChatCompletionRequest request = buildRequest();
        RouteResult routeResult = buildRouteResult();

        UnifiedStreamEvent doneEvent = new UnifiedStreamEvent();
        doneEvent.setType("done");

        Mockito.when(modelRouter.routeAll(Mockito.any())).thenReturn(List.of(routeResult));
        Mockito.when(providerClient.streamChat(Mockito.any())).thenReturn(Flux.just(doneEvent));

        Flux<ServerSentEvent<String>> flux = streamChat(request, new RequestStatsContext());

        StepVerifier.create(flux)
                .assertNext(event -> {
                    JsonNode jsonNode = parseJson(event.data());
                    assertEquals("stop", jsonNode.path("choices").get(0).path("finish_reason").asText());
                })
                .assertNext(last -> assertEquals("[DONE]", last.data()))
                .verifyComplete();
    }

    @Test
    void streamChat_textDeltaWithSpecialCharacters_escapesJsonAndRemainsParsable() {
        OpenAiChatCompletionRequest request = buildRequest();
        RouteResult routeResult = buildRouteResult();

        UnifiedStreamEvent textEvent = new UnifiedStreamEvent();
        textEvent.setType("text_delta");
        textEvent.setTextDelta("包含\"引号\"、反斜杠\\以及\n换行");

        UnifiedStreamEvent doneEvent = new UnifiedStreamEvent();
        doneEvent.setType("done");
        doneEvent.setFinishReason("stop");

        Mockito.when(modelRouter.routeAll(Mockito.any())).thenReturn(List.of(routeResult));
        Mockito.when(providerClient.streamChat(Mockito.any())).thenReturn(Flux.just(textEvent, doneEvent));

        Flux<ServerSentEvent<String>> flux = streamChat(request, new RequestStatsContext());

        StepVerifier.create(flux)
                .assertNext(event -> {
                    JsonNode jsonNode = parseJson(event.data());
                    assertEquals("包含\"引号\"、反斜杠\\以及\n换行", jsonNode.path("choices").get(0).path("delta").path("content").asText());
                })
                .thenConsumeWhile(sse -> true)
                .verifyComplete();
    }

    @Test
    void streamChat_providerFailsBeforeFirstChunk_returnsStructuredErrorAndDoneMarker() {
        OpenAiChatCompletionRequest request = buildRequest();
        RouteResult routeResult = buildRouteResult();

        Mockito.when(modelRouter.routeAll(Mockito.any())).thenReturn(List.of(routeResult));
        Mockito.when(providerClient.streamChat(Mockito.any()))
                .thenReturn(Flux.error(new RuntimeException("upstream exploded")));

        RequestStatsContext context = buildStatsContext(request);
        Flux<ServerSentEvent<String>> flux = streamChat(request, context);

        // SDK 委托模式下，encodeStreamError 通过 SDK 默认实现生成 error SSE chunk
        // onErrorResume 捕获异常后追加 terminalStreamEvents([DONE])
        StepVerifier.create(flux)
                .assertNext(event -> {
                    JsonNode jsonNode = parseJson(event.data());
                    assertEquals("upstream exploded", jsonNode.path("error").path("message").asText());
                    assertEquals("server_error", jsonNode.path("error").path("type").asText());
                })
                .assertNext(last -> assertEquals("[DONE]", last.data()))
                .verifyComplete();

        Mockito.verify(requestStatsCollector).collectError(Mockito.eq(context), Mockito.any(RuntimeException.class));
        Mockito.verify(requestStatsCollector, Mockito.never()).collectStreamSuccess(Mockito.any(), Mockito.any());
        Mockito.verify(requestStatsCollector, Mockito.never()).collectStreamCancelled(Mockito.any(), Mockito.any());
    }

    @Test
    void streamChat_providerFailsAfterTextDelta_returnsStructuredErrorAndDoneMarker() {
        OpenAiChatCompletionRequest request = buildRequest();
        RouteResult routeResult = buildRouteResult();

        UnifiedStreamEvent textEvent = new UnifiedStreamEvent();
        textEvent.setType("text_delta");
        textEvent.setTextDelta("你好");

        Mockito.when(modelRouter.routeAll(Mockito.any())).thenReturn(List.of(routeResult));
        Mockito.when(providerClient.streamChat(Mockito.any()))
                .thenReturn(Flux.just(textEvent).concatWith(Flux.error(new RuntimeException("stream interrupted"))));

        RequestStatsContext context = buildStatsContext(request);
        Flux<ServerSentEvent<String>> flux = streamChat(request, context);

        StepVerifier.create(flux)
                .assertNext(first -> assertTextChunk(first, "你好", "gpt-5.4"))
                .assertNext(event -> {
                    JsonNode jsonNode = parseJson(event.data());
                    assertEquals("stream interrupted", jsonNode.path("error").path("message").asText());
                    assertEquals("server_error", jsonNode.path("error").path("type").asText());
                })
                .assertNext(last -> assertEquals("[DONE]", last.data()))
                .verifyComplete();

        Mockito.verify(requestStatsCollector).collectError(Mockito.eq(context), Mockito.any(RuntimeException.class));
        Mockito.verify(requestStatsCollector, Mockito.never()).collectStreamSuccess(Mockito.any(), Mockito.any());
        Mockito.verify(requestStatsCollector, Mockito.never()).collectStreamCancelled(Mockito.any(), Mockito.any());
    }

    @Test
    void streamChat_doneThenCancel_doesNotRecordCancelled() {
        OpenAiChatCompletionRequest request = buildRequest();
        RouteResult routeResult = buildRouteResult();

        UnifiedStreamEvent doneEvent = new UnifiedStreamEvent();
        doneEvent.setType("done");
        doneEvent.setFinishReason("stop");

        Sinks.Many<UnifiedStreamEvent> sink = Sinks.many().multicast().onBackpressureBuffer();
        sink.tryEmitNext(doneEvent);

        Mockito.when(modelRouter.routeAll(Mockito.any())).thenReturn(List.of(routeResult));
        Mockito.when(providerClient.streamChat(Mockito.any())).thenReturn(sink.asFlux());

        RequestStatsContext context = buildStatsContext(request);
        Flux<ServerSentEvent<String>> flux = streamChat(request, context);

        StepVerifier.create(flux)
                .assertNext(this::assertDoneChunk)
                .thenCancel()
                .verify();

        Mockito.verify(requestStatsCollector).collectStreamSuccess(Mockito.eq(context), Mockito.isNull());
        Mockito.verify(requestStatsCollector, Mockito.never()).collectStreamCancelled(Mockito.any(), Mockito.any());
    }

    @Test
    void retentionFailureCancelsUpstreamAndRecordsOneError() {
        var context = buildStatsContext(buildRequest());
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        var part = UnifiedStreamEvent.toolCallDelta(0, "x".repeat(64 * 1024));
        var upstream = Flux.concat(Flux.just(UnifiedStreamEvent.toolCall("a", "lookup", 0)),
                Flux.just(part).repeat(64), Flux.<UnifiedStreamEvent>never());
        Mockito.when(modelRouter.routeAll(Mockito.any())).thenReturn(List.of(buildRouteResult()));
        Mockito.when(providerClient.streamChat(Mockito.any())).thenReturn(upstream.doOnCancel(() -> cancelled.set(true)));
        var adapter = new GeminiProtocolAdapter(objectMapper, new com.code.aigateway.sdk.protocol.GeminiProtocolAdapter(objectMapper));
        var request = Map.of("model", "gpt-5", "contents", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", "hi")))));
        var stream = chatGatewayService.streamChat(request, adapter, context).cast(ServerSentEvent.class);
        StepVerifier.create(stream)
                .assertNext(frame -> assertTrue(((String) frame.data()).contains("retention limit")))
                .verifyComplete();
        assertTrue(cancelled.get());
        Mockito.verify(requestStatsCollector).collectError(Mockito.eq(context), Mockito.any());
        Mockito.verify(requestStatsCollector, Mockito.never()).collectStreamSuccess(Mockito.any(), Mockito.any());
    }

    @Test
    void responsesCancelWhileWaitingForTrailingUsageRecordsCancelled() {
        Sinks.Many<UnifiedStreamEvent> sink = Sinks.many().unicast().onBackpressureBuffer();
        UnifiedUsage usage = new UnifiedUsage();
        RequestStatsContext context = buildStatsContext(buildRequest());
        Mockito.when(modelRouter.routeAll(Mockito.any())).thenReturn(List.of(buildRouteResult()));
        Mockito.when(providerClient.streamChat(Mockito.any())).thenReturn(sink.asFlux());
        var adapter = new OpenAiResponsesProtocolAdapter(objectMapper,
                new com.code.aigateway.sdk.protocol.OpenAiResponsesProtocolAdapter(objectMapper));
        var flux = chatGatewayService.streamChat(Map.of("model", "gpt-5", "input", "hi", "stream", true), adapter, context);

        StepVerifier.create(flux)
                .then(() -> sink.emitNext(UnifiedStreamEvent.done("stop", usage), Sinks.EmitFailureHandler.FAIL_FAST))
                .thenCancel()
                .verify();

        Mockito.verify(requestStatsCollector).collectStreamCancelled(context, usage);
        Mockito.verify(requestStatsCollector, Mockito.never()).collectStreamSuccess(Mockito.any(), Mockito.any());
    }

    @Test
    void responsesCancelOnCompletedFrameRecordsSuccess() {
        UnifiedUsage usage = new UnifiedUsage();
        RequestStatsContext context = buildStatsContext(buildRequest());
        Mockito.when(modelRouter.routeAll(Mockito.any())).thenReturn(List.of(buildRouteResult()));
        Mockito.when(providerClient.streamChat(Mockito.any())).thenReturn(Flux.just(UnifiedStreamEvent.done("stop", usage)));
        var adapter = new OpenAiResponsesProtocolAdapter(objectMapper,
                new com.code.aigateway.sdk.protocol.OpenAiResponsesProtocolAdapter(objectMapper));
        var flux = chatGatewayService.streamChat(Map.of("model", "gpt-5", "input", "hi", "stream", true), adapter, context)
                .cast(ServerSentEvent.class)
                .takeUntil(frame -> "response.completed".equals(frame.event()));

        StepVerifier.create(flux)
                .assertNext(frame -> assertEquals("response.created", frame.event()))
                .assertNext(frame -> assertEquals("response.in_progress", frame.event()))
                .assertNext(frame -> assertEquals("response.completed", frame.event()))
                .verifyComplete();

        Mockito.verify(requestStatsCollector).collectStreamSuccess(context, usage);
        Mockito.verify(requestStatsCollector, Mockito.never()).collectStreamCancelled(Mockito.any(), Mockito.any());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(booleans = {false, true})
    void chatEmitsOneOptionalUsageChunkBeforeDone(Boolean includeUsage) {
        var request = buildRequest();
        if (includeUsage != null) request.setStreamOptions(Map.of("include_usage", includeUsage));
        var context = buildStatsContext(request);
        UnifiedUsage usage = new UnifiedUsage();
        usage.setTotalTokens(37);
        Mockito.when(modelRouter.routeAll(Mockito.any())).thenReturn(List.of(buildRouteResult()));
        Mockito.when(providerClient.streamChat(Mockito.any())).thenReturn(streamWithTrailingUsage(usage));

        var steps = StepVerifier.create(streamChat(request, context))
                .assertNext(frame -> {
                    assertDoneChunk(frame);
                    JsonNode chunk = parseJson(frame.data());
                    if (Boolean.TRUE.equals(includeUsage)) assertTrue(chunk.path("usage").isNull());
                    else assertFalse(chunk.has("usage"));
                });
        if (Boolean.TRUE.equals(includeUsage)) {
            steps.assertNext(frame -> {
                JsonNode chunk = parseJson(frame.data());
                assertTrue(chunk.path("choices").isArray() && chunk.path("choices").isEmpty());
                assertEquals(37, chunk.at("/usage/total_tokens").asInt());
            });
        }
        steps.assertNext(frame -> assertEquals("[DONE]", frame.data())).verifyComplete();
        Mockito.verify(requestStatsCollector).collectStreamSuccess(context, usage);
    }

    @Test
    void geminiReportsTrailingUsageInFinishChunk() {
        UnifiedUsage usage = new UnifiedUsage();
        usage.setTotalTokens(37);
        Mockito.when(modelRouter.routeAll(Mockito.any())).thenReturn(List.of(buildRouteResult()));
        Mockito.when(providerClient.streamChat(Mockito.any())).thenReturn(streamWithTrailingUsage(usage));
        var adapter = new GeminiProtocolAdapter(objectMapper, new com.code.aigateway.sdk.protocol.GeminiProtocolAdapter(objectMapper));
        var request = Map.of("model", "gpt-5", "contents", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", "hi")))));
        var flux = chatGatewayService.streamChat(request, adapter, buildStatsContext(buildRequest())).cast(ServerSentEvent.class);

        StepVerifier.create(flux)
                .assertNext(frame -> {
                    JsonNode chunk = parseJson((String) frame.data());
                    assertEquals("STOP", chunk.at("/candidates/0/finishReason").asText());
                    assertEquals(37, chunk.at("/usageMetadata/totalTokenCount").asInt());
                }).verifyComplete();
    }

    /** Supplies provisional usage on finish, then the upstream's final accounting. */
    private Flux<UnifiedStreamEvent> streamWithTrailingUsage(UnifiedUsage finalUsage) {
        var trailer = new UnifiedStreamEvent();
        trailer.setType(UnifiedStreamEvent.TYPE_USAGE_ONLY);
        trailer.setUsage(finalUsage);
        return Flux.just(UnifiedStreamEvent.done("stop", new UnifiedUsage()), trailer);
    }

    @Test
    void streamChat_cancelBeforeTerminalEvent_recordsCancelled() {
        OpenAiChatCompletionRequest request = buildRequest();
        RouteResult routeResult = buildRouteResult();

        UnifiedStreamEvent textEvent = new UnifiedStreamEvent();
        textEvent.setType("text_delta");
        textEvent.setTextDelta("你好");

        Sinks.Many<UnifiedStreamEvent> sink = Sinks.many().multicast().onBackpressureBuffer();
        sink.tryEmitNext(textEvent);

        Mockito.when(modelRouter.routeAll(Mockito.any())).thenReturn(List.of(routeResult));
        Mockito.when(providerClient.streamChat(Mockito.any())).thenReturn(sink.asFlux());

        RequestStatsContext context = buildStatsContext(request);
        Flux<ServerSentEvent<String>> flux = streamChat(request, context);

        StepVerifier.create(flux)
                .assertNext(first -> assertTextChunk(first, "你好", "gpt-5.4"))
                .thenCancel()
                .verify();

        Mockito.verify(requestStatsCollector).collectStreamCancelled(Mockito.eq(context), Mockito.isNull());
        Mockito.verify(requestStatsCollector, Mockito.never()).collectStreamSuccess(Mockito.any(), Mockito.any());
    }

    private Flux<ServerSentEvent<String>> streamChat(OpenAiChatCompletionRequest request, RequestStatsContext context) {
        return chatGatewayService.streamChat(request, protocolAdapter, context)
                .map(e -> (ServerSentEvent<String>) e);
    }

    private RouteResult buildRouteResult() {
        return RouteResult.builder()
                .providerType(ProviderType.OPENAI)
                .targetModel("gpt-5.4")
                .providerName("openai")
                .providerBaseUrl("http://provider.test")
                .providerTimeoutSeconds(30)
                .build();
    }

    private RequestStatsContext buildStatsContext(OpenAiChatCompletionRequest request) {
        RequestStatsContext context = new RequestStatsContext();
        context.setRequestInfo(new OpenAiStatsRequestInfo(request));
        return context;
    }

    private void assertTextChunk(ServerSentEvent<String> event, String expectedContent, String expectedModel) {
        JsonNode jsonNode = parseJson(event.data());
        assertEquals("chat.completion.chunk", jsonNode.path("object").asText());
        assertEquals(expectedModel, jsonNode.path("model").asText());
        assertNotNull(jsonNode.path("id").asText());
        assertTrue(jsonNode.path("created").asLong() > 0);
        assertEquals(0, jsonNode.path("choices").get(0).path("index").asInt());
        assertEquals("assistant", jsonNode.path("choices").get(0).path("delta").path("role").asText());
        assertEquals(expectedContent, jsonNode.path("choices").get(0).path("delta").path("content").asText());
        JsonNode finishReasonNode = jsonNode.path("choices").get(0).path("finish_reason");
        assertTrue(finishReasonNode.isNull() || finishReasonNode.isMissingNode());
    }

    private void assertDoneChunk(ServerSentEvent<String> event) {
        JsonNode jsonNode = parseJson(event.data());
        assertEquals("chat.completion.chunk", jsonNode.path("object").asText());
        assertEquals(0, jsonNode.path("choices").get(0).path("index").asInt());
        assertTrue(jsonNode.path("choices").get(0).path("delta").isObject());
        assertTrue(jsonNode.path("choices").get(0).path("delta").path("role").isMissingNode());
        assertTrue(jsonNode.path("choices").get(0).path("delta").path("content").isMissingNode());
        assertEquals("stop", jsonNode.path("choices").get(0).path("finish_reason").asText());
    }

    private JsonNode parseJson(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            throw new AssertionError("failed to parse sse json: " + json, e);
        }
    }

    private OpenAiChatCompletionRequest buildRequest() {
        OpenAiChatCompletionRequest request = new OpenAiChatCompletionRequest();
        request.setModel("gpt-5");
        request.setStream(true);

        OpenAiChatCompletionRequest.OpenAiMessage message = new OpenAiChatCompletionRequest.OpenAiMessage();
        message.setRole("user");
        message.setContent("你好");
        request.setMessages(List.of(message));
        return request;
    }

    private record OpenAiStatsRequestInfo(OpenAiChatCompletionRequest request) implements StatsRequestInfo {
        @Override
        public String getModel() {
            return request.getModel();
        }

        @Override
        public Boolean isStream() {
            return request.getStream();
        }
    }
}
