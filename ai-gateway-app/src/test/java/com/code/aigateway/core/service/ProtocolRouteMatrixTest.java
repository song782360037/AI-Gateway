package com.code.aigateway.core.service;

import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.core.capability.DefaultCapabilityChecker;
import com.code.aigateway.core.capability.ReasoningSemanticMapper;
import com.code.aigateway.core.controller.*;
import com.code.aigateway.core.error.GlobalExceptionHandler;
import com.code.aigateway.sdk.AiGatewaySdk;
import com.code.aigateway.core.protocol.*;
import com.code.aigateway.core.resilience.FailoverStrategy;
import com.code.aigateway.core.router.ModelRouter;
import com.code.aigateway.core.router.RouteResult;
import com.code.aigateway.core.stats.ActiveRequestTracker;
import com.code.aigateway.core.stats.RequestStatsCollector;
import com.code.aigateway.provider.ProviderClient;
import com.code.aigateway.provider.ProviderClientFactory;
import com.code.aigateway.provider.ProviderType;
import com.code.aigateway.provider.anthropic.AnthropicProviderClient;
import com.code.aigateway.provider.gemini.GeminiProviderClient;
import com.code.aigateway.provider.openai.OpenAiProviderClient;
import com.code.aigateway.provider.openai.OpenAiResponsesProviderClient;
import com.code.aigateway.core.resilience.CircuitBreakerManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Each wire fixture crosses a real WebFlux controller, provider HTTP client and response encoder. */
class ProtocolRouteMatrixTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = ProviderType.class, names = {"OPENAI", "OPENAI_RESPONSES"})
    void embeddedCapacityErrorWithHttp200ReturnsSafeClientError(ProviderType upstream) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                byte[] reply = """
                        {"status":"failed","error":{"code":"context_length_exceeded","message":"private-sentinel"}}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        server.start();
        try {
            gateway(upstream, server).post().uri("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(request(ProviderType.OPENAI, false)).exchange().expectStatus().isBadRequest()
                    .expectBody().jsonPath("$.error.code").isEqualTo("context_length_exceeded")
                    .jsonPath("$.error.message").isEqualTo("The model's context window was exceeded. Shorten the conversation and retry.");
        } finally {
            server.stop(0);
        }
    }

    private static final List<ProviderType> DIALECTS = List.of(ProviderType.OPENAI, ProviderType.OPENAI_RESPONSES,
            ProviderType.ANTHROPIC, ProviderType.GEMINI);
    private final ObjectMapper mapper = new ObjectMapper();

    /** Include each supported ingress/egress pair in both response modes. */
    static Stream<Arguments> routes() {
        return DIALECTS.stream().flatMap(client -> DIALECTS.stream().flatMap(upstream ->
                Stream.of(false, true).map(stream -> Arguments.of(client, upstream, stream))));
    }

    @Test
    void nativeResponsesStreamKeepsCapacityErrorAfterPreviouslyPublishedEvent() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                var bytes = """
                        data: {"type":"response.created","sequence_number":8,"response":{"id":"r","status":"in_progress"}}

                        data: {"type":"response.failed","sequence_number":9,"response":{"error":{"code":"context_length_exceeded","message":"shorten input"}}}

                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var response = gateway(ProviderType.OPENAI_RESPONSES, server).post().uri("/v1/responses")
                    .contentType(MediaType.APPLICATION_JSON).bodyValue(request(ProviderType.OPENAI_RESPONSES, true))
                    .exchange().expectStatus().isOk().expectBody().returnResult().getResponseBody();
            List<String> data = new String(response, StandardCharsets.UTF_8).lines()
                    .filter(line -> line.startsWith("data:")).map(line -> line.substring(5)).toList();
            assertThat(data).hasSize(2);
            JsonNode error = mapper.readTree(data.getLast());
            assertThat(error.path("type").asText()).isEqualTo("error");
            assertThat(error.path("code").asText()).isEqualTo("context_length_exceeded");
            assertThat(error.path("sequence_number").asInt()).isEqualTo(9);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unboundCacheReferenceReturns400BeforeAnyUpstreamAttempt(boolean stream) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                exchange.sendResponseHeaders(429, -1);
            }
        });
        server.start();
        try {
            var request = request(ProviderType.GEMINI, stream).put("cachedContent", "cachedContents/test");
            gateway(ProviderType.GEMINI, server).post().uri(path(ProviderType.GEMINI, stream, "alias"))
                    .contentType(MediaType.APPLICATION_JSON).bodyValue(request).exchange()
                    .expectStatus().isBadRequest().expectBody()
                    .jsonPath("$.error.status").isEqualTo("INVALID_ARGUMENT")
                    .jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("cachedContent"));
            assertThat(calls.get()).isZero();
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest(name = "{0} → {1}, stream={2}")
    @MethodSource("routes")
    void roundTrip(ProviderType client, ProviderType upstream, boolean stream) throws Exception {
        var captured = new AtomicReference<JsonNode>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(path(upstream, stream, "up-model").split("\\?")[0], exchange -> {
            try (exchange) {
                captured.set(mapper.readTree(exchange.getRequestBody()));
                String reply = stream ? streamingReply(upstream) : completedReply(upstream);
                byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var body = request(client, stream);
            if (client == ProviderType.ANTHROPIC) {
                body.putObject("cache_control").put("type", "ephemeral").put("ttl", "5m");
                var tool = body.putArray("tools").addObject().put("name", "cached_lookup");
                tool.putObject("input_schema").put("type", "object");
                tool.putObject("cache_control").put("type", "ephemeral").put("ttl", "1h");
            }
            var wire = gateway(upstream, server).post().uri(path(client, stream, "alias"))
                    .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange()
                    .expectStatus().isOk().expectHeader().contentTypeCompatibleWith(
                            stream ? MediaType.TEXT_EVENT_STREAM : MediaType.APPLICATION_JSON)
                    .expectBody().returnResult().getResponseBody();
            assertThat(captured.get()).isNotNull();
            assertThat(captured.get().toString()).contains("matrix-input");
            if (client == ProviderType.ANTHROPIC) {
                assertThat(captured.get().path("tools").toString()).contains("cached_lookup");
                if (upstream == ProviderType.ANTHROPIC) {
                    assertThat(captured.get().at("/cache_control/ttl").asText()).isEqualTo("5m");
                    assertThat(captured.get().at("/tools/0/cache_control/ttl").asText()).isEqualTo("1h");
                } else {
                    assertThat(captured.get().findValues("cache_control")).isEmpty();
                }
            }
            if (upstream != ProviderType.GEMINI) assertThat(captured.get().path("model").asText()).isEqualTo("up-model");
            if (stream) {
                String sse = new String(wire, StandardCharsets.UTF_8);
                assertThat(sse).contains("data:", "matrix-answer", switch (client) {
                    case OPENAI -> "[DONE]";
                    case OPENAI_RESPONSES -> "response.completed";
                    case ANTHROPIC -> "message_stop";
                    case GEMINI -> "\"finishReason\":\"STOP\"";
                }).doesNotContain("\"error\":");
            } else {
                String pointer = switch (client) {
                    case OPENAI -> "/choices/0/message/content";
                    case OPENAI_RESPONSES -> "/output/0/content/0/text";
                    case ANTHROPIC -> "/content/0/text";
                    case GEMINI -> "/candidates/0/content/parts/0/text";
                };
                assertThat(mapper.readTree(wire).at(pointer).asText()).isEqualTo("matrix-answer");
            }
        } finally {
            server.stop(0);
        }
    }

    /** Send an exhausted Anthropic turn through each downstream HTTP contract. */
    @ParameterizedTest(name = "context limit → {0}, stream={1}")
    @MethodSource("contextLimitClients")
    void anthropicContextWindowLimitSurvivesEveryClient(ProviderType client, boolean stream) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            try (exchange) {
                String upstream = stream ? """
                        data: {"type":"message_start","message":{"id":"r","usage":{"input_tokens":30}}}

                        data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"partial text"}}

                        data: {"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"a","name":"lookup","input":{}}}

                        data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{"}}

                        data: {"type":"content_block_stop","index":1}

                        data: {"type":"message_delta","delta":{"stop_reason":"model_context_window_exceeded"},"usage":{"output_tokens":5}}

                        data: {"type":"message_stop"}

                        """ : """
                        {"type":"message","id":"r","model":"up-model","role":"assistant","stop_reason":"model_context_window_exceeded",
                         "content":[{"type":"text","text":"partial text"},{"type":"tool_use","id":"a","name":"lookup","input":{}}],
                         "usage":{"input_tokens":30,"output_tokens":5}}
                        """;
                byte[] bytes = upstream.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            byte[] body = gateway(ProviderType.ANTHROPIC, server).post().uri(path(client, stream, "alias"))
                    .contentType(MediaType.APPLICATION_JSON).bodyValue(request(client, stream)).exchange()
                    .expectStatus().isOk().expectBody().returnResult().getResponseBody();
            String reply = new String(body, StandardCharsets.UTF_8);
            assertThat(reply).contains("partial text").doesNotContain("stream_error");
            switch (client) {
                case OPENAI -> assertThat(reply).contains("\"finish_reason\":\"length\"").doesNotContain("\"finish_reason\":\"tool_calls\"");
                case OPENAI_RESPONSES -> assertThat(reply).contains("\"status\":\"incomplete\"", "\"reason\":\"max_output_tokens\"")
                        .doesNotContain("response.function_call_arguments.done", "response.completed");
                case ANTHROPIC -> {
                    assertThat(reply).contains("\"stop_reason\":\"model_context_window_exceeded\"");
                    if (stream) assertThat(reply).doesNotContain("\"type\":\"tool_use\"");
                    else assertThat(reply).contains("\"id\":\"r\"");
                }
                case GEMINI -> assertThat(reply).contains("\"finishReason\":\"MAX_TOKENS\"").doesNotContain("\"functionCall\"");
            }
        } finally {
            server.stop(0);
        }
    }

    /** Exercise all downstream wire formats with both a JSON and a truncated stream fixture. */
    static Stream<Arguments> contextLimitClients() {
        return DIALECTS.stream().flatMap(client -> Stream.of(false, true).map(stream -> Arguments.of(client, stream)));
    }

    /** Construct all four controllers with real adapters and a deterministic route. */
    WebTestClient gateway(ProviderType upstream, HttpServer server, ProviderType... earlierCandidates) {
        var http = new ReactorClientHttpConnector();
        var props = new GatewayProperties();
        var breakerConfig = new GatewayProperties.CircuitBreakerProperties();
        breakerConfig.setMinimumNumberOfCalls(1);
        props.setCircuitBreaker(breakerConfig);
        var circuit = new CircuitBreakerManager(props);
        circuit.init();
        var reasoning = new ReasoningSemanticMapper();
        ProviderClient provider = switch (upstream) {
            case OPENAI -> new OpenAiProviderClient(http, mapper, props, circuit, reasoning);
            case OPENAI_RESPONSES -> new OpenAiResponsesProviderClient(http, mapper, props, circuit, reasoning);
            case ANTHROPIC -> new AnthropicProviderClient(http, mapper, props, circuit, reasoning);
            case GEMINI -> new GeminiProviderClient(http, mapper, props, circuit, reasoning);
        };
        var router = mock(ModelRouter.class);
        var candidates = Stream.concat(java.util.Arrays.stream(earlierCandidates), Stream.of(upstream));
        when(router.routeAll(any())).thenReturn(candidates.map(type -> RouteResult.builder().providerType(type)
                .providerName("matrix").targetModel("up-model").providerTimeoutSeconds(5).providerApiKey("test")
                .providerBaseUrl("http://127.0.0.1:" + server.getAddress().getPort()).build()).toList());
        var service = new ChatGatewayService(router, new DefaultCapabilityChecker(), new ProviderClientFactory(List.of(provider)),
                mock(RequestStatsCollector.class), new FailoverStrategy(circuit), mock(ActiveRequestTracker.class), mapper);
        return WebTestClient.bindToController(
                new OpenAiChatController(service, new OpenAiChatProtocolAdapter(mapper, new com.code.aigateway.sdk.protocol.OpenAiChatProtocolAdapter(mapper))),
                new OpenAiResponsesController(service, new OpenAiResponsesProtocolAdapter(mapper, new com.code.aigateway.sdk.protocol.OpenAiResponsesProtocolAdapter(mapper))),
                new AnthropicMessagesController(service, new AnthropicProtocolAdapter(mapper, new com.code.aigateway.sdk.protocol.AnthropicProtocolAdapter(mapper))),
                new GeminiController(service, new GeminiProtocolAdapter(mapper, new com.code.aigateway.sdk.protocol.GeminiProtocolAdapter(mapper))))
                .controllerAdvice(new GlobalExceptionHandler(mock(RequestStatsCollector.class), new AiGatewaySdk(mapper))).build();
    }

    /** Resolve the ingress or simulated upstream endpoint. */
    private String path(ProviderType type, boolean stream, String model) {
        return switch (type) {
            case OPENAI -> "/v1/chat/completions";
            case OPENAI_RESPONSES -> "/v1/responses";
            case ANTHROPIC -> "/v1/messages";
            case GEMINI -> "/v1beta/models/" + model + (stream ? ":streamGenerateContent?alt=sse" : ":generateContent");
        };
    }

    /** Build a canonical request in the client's own dialect. */
    private ObjectNode request(ProviderType type, boolean stream) {
        ObjectNode body = mapper.createObjectNode().put("model", "alias").put("stream", stream);
        switch (type) {
            case OPENAI, ANTHROPIC -> {
                body.putArray("messages").addObject().put("role", "user").put("content", "matrix-input");
                if (type == ProviderType.ANTHROPIC) body.put("max_tokens", 32);
            }
            case OPENAI_RESPONSES -> body.put("input", "matrix-input");
            case GEMINI -> body.putArray("contents").addObject().put("role", "user").putArray("parts")
                    .addObject().put("text", "matrix-input");
        }
        return body;
    }

    /** Provide a minimal complete, native upstream response. */
    private String completedReply(ProviderType type) {
        return switch (type) {
            case OPENAI -> """
                    {"id":"r","model":"up-model","choices":[{"message":{"role":"assistant","content":"matrix-answer"},"finish_reason":"stop"}]}""";
            case OPENAI_RESPONSES -> """
                    {"id":"r","model":"up-model","status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"matrix-answer"}]}]}""";
            case ANTHROPIC -> """
                    {"id":"r","type":"message","model":"up-model","role":"assistant","stop_reason":"end_turn","content":[{"type":"text","text":"matrix-answer"}]}""";
            case GEMINI -> """
                    {"modelVersion":"up-model","candidates":[{"content":{"role":"model","parts":[{"text":"matrix-answer"}]},"finishReason":"STOP"}]}""";
        };
    }

    /** Provide content and terminal wire events in delivery order. */
    private String streamingReply(ProviderType type) {
        return switch (type) {
            case OPENAI -> """
                    data: {"choices":[{"index":0,"delta":{"content":"matrix-answer"},"finish_reason":null}]}

                    data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                    data: [DONE]

                    """;
            case OPENAI_RESPONSES -> """
                    event: response.output_text.delta
                    data: {"type":"response.output_text.delta","output_index":0,"delta":"matrix-answer"}

                    event: response.completed
                    data: {"type":"response.completed","response":{"status":"completed"}}

                    """;
            case ANTHROPIC -> """
                    event: message_start
                    data: {"type":"message_start","message":{"id":"r","model":"up-model","usage":{"input_tokens":1}}}

                    event: content_block_start
                    data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"matrix-answer"}}

                    event: content_block_stop
                    data: {"type":"content_block_stop","index":0}

                    event: message_delta
                    data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}

                    event: message_stop
                    data: {"type":"message_stop"}

                    """;
            case GEMINI -> "data: " + completedReply(type) + "\n\n";
        };
    }
}
