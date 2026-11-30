package com.code.aigateway.core.service;

import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.core.capability.DefaultCapabilityChecker;
import com.code.aigateway.core.capability.ReasoningSemanticMapper;
import com.code.aigateway.core.controller.AnthropicMessagesController;
import com.code.aigateway.core.protocol.AnthropicProtocolAdapter;
import com.code.aigateway.core.resilience.FailoverStrategy;
import com.code.aigateway.core.router.ModelRouter;
import com.code.aigateway.core.router.RouteResult;
import com.code.aigateway.core.stats.ActiveRequestTracker;
import com.code.aigateway.core.stats.RequestStatsCollector;
import com.code.aigateway.provider.ProviderClientFactory;
import com.code.aigateway.provider.ProviderType;
import com.code.aigateway.provider.openai.OpenAiProviderClient;
import com.code.aigateway.provider.util.ProviderTestUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Replay the actual downstream response through the HTTP DTO on every turn. */
class ToolConversationHttpTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void replaysOneHundredConsecutiveToolRoundsAndRecoversAfterContextLimit() throws Exception {
        int rounds = 100;
        AtomicInteger attempts = new AtomicInteger();
        AtomicReference<JsonNode> lastMessages = new AtomicReference<>();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                attempts.incrementAndGet();
                JsonNode messages = mapper.readTree(exchange.getRequestBody()).path("messages");
                lastMessages.set(messages);
                // Each completed round has one assistant message and two individually encoded results.
                int completed = (messages.size() - 1) / 3;
                int status = 200;
                ObjectNode response = mapper.createObjectNode().put("id", "reply").put("model", "up-model");
                if (completed >= rounds) {
                    status = 400;
                    response.putObject("error").put("code", "context_length_exceeded").put("message", "upstream limit");
                } else {
                    ObjectNode choice = response.putArray("choices").addObject();
                    ObjectNode message = choice.putObject("message").put("role", "assistant");
                    if ("summary of 99 completed rounds".equals(messages.get(0).path("content").asText())) {
                        choice.put("finish_reason", "stop");
                        message.put("content", "finished");
                    } else {
                        choice.put("finish_reason", "tool_calls");
                        ArrayNode calls = message.putArray("tool_calls");
                        for (String suffix : List.of("A", "B")) {
                            String id = "call_" + completed + suffix;
                            calls.addObject().put("id", id).put("type", "function")
                                    .putObject("function").put("name", "lookup")
                                    .put("arguments", mapper.writeValueAsString(Map.of("key", id)));
                        }
                    }
                }
                byte[] bytes = mapper.writeValueAsBytes(response);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        upstream.start();
        try {
            WebTestClient client = new ProtocolRouteMatrixTest().gateway(ProviderType.OPENAI, upstream);
            ObjectNode request = mapper.createObjectNode().put("model", "alias").put("max_tokens", 256);
            request.putArray("tools").addObject().put("name", "lookup").putObject("input_schema").put("type", "object");
            ArrayNode history = request.putArray("messages");
            history.addObject().put("role", "user").put("content", "look up the keys");
            for (int round = 0; round < rounds; round++) {
                JsonNode reply = mapper.readTree(client.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(request).exchange().expectStatus().isOk().expectBody().returnResult().getResponseBody());
                assertThat(reply.path("stop_reason").asText()).isEqualTo("tool_use");
                JsonNode calls = reply.path("content");
                assertThat(calls).hasSize(2);
                history.addObject().put("role", "assistant").set("content", calls);
                ArrayNode results = history.addObject().put("role", "user").putArray("content");
                for (int i = 1; i >= 0; i--) {
                    JsonNode call = calls.get(i);
                    String id = call.path("id").asText();
                    assertThat(id).isEqualTo("call_" + round + (i == 0 ? "A" : "B"));
                    assertThat(call.path("name").asText()).isEqualTo("lookup");
                    assertThat(call.at("/input/key").asText()).isEqualTo(id);
                    results.addObject().put("type", "tool_result").put("tool_use_id", id).put("content", "result-" + id);
                }
            }
            client.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON).bodyValue(request)
                    .exchange().expectStatus().isBadRequest().expectBody()
                    .jsonPath("$.error.type").isEqualTo("invalid_request_error")
                    .jsonPath("$.error.message").isEqualTo("The model's context window was exceeded. Shorten the conversation and retry.");
            JsonNode full = lastMessages.get();
            assertThat(full).hasSize(1 + 3 * rounds);
            for (int round = 0; round < rounds; round++) {
                for (int i = 0; i < 2; i++) {
                    String id = "call_" + round + (i == 0 ? "A" : "B");
                    JsonNode call = full.get(1 + 3 * round).path("tool_calls").get(i);
                    assertThat(call.path("id").asText()).isEqualTo(id);
                    assertThat(mapper.readTree(call.at("/function/arguments").asText()).path("key").asText()).isEqualTo(id);
                    JsonNode result = full.get(3 + 3 * round - i);
                    assertThat(result.path("tool_call_id").asText()).isEqualTo(id);
                    assertThat(result.path("content").asText()).isEqualTo("result-" + id);
                }
            }
            ArrayNode compact = request.putArray("messages");
            compact.addObject().put("role", "user").put("content", "summary of 99 completed rounds");
            compact.add(history.get(history.size() - 2)).add(history.get(history.size() - 1));
            client.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON).bodyValue(request)
                    .exchange().expectStatus().isOk().expectBody().jsonPath("$.content[0].text").isEqualTo("finished")
                    .jsonPath("$.stop_reason").isEqualTo("end_turn");
            assertThat(lastMessages.get()).hasSize(4);
            for (int i = 1; i <= 3; i++) {
                assertThat(lastMessages.get().get(i)).isEqualTo(full.get(full.size() - 4 + i));
            }
            assertThat(attempts.get()).isEqualTo(rounds + 2);
        } finally {
            upstream.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anthropicClientUsesSameNameToolsTwiceAgainstChatUpstream(boolean stream) throws Exception {
        List<JsonNode> captured = new CopyOnWriteArrayList<>();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            captured.add(mapper.readTree(exchange.getRequestBody()));
            List<String> ids = switch (captured.size()) {
                case 1 -> List.of("A", "B");
                case 2 -> List.of("C");
                default -> List.of();
            };
            List<Object> calls = new ArrayList<>();
            for (String id : ids) {
                calls.add(Map.of("id", id, "type", "function", "function", Map.of(
                        "name", "lookup", "arguments", mapper.writeValueAsString(Map.of("key", id)))));
            }
            Object message = calls.isEmpty() ? Map.of("role", "assistant", "content", "finished")
                    : Map.of("role", "assistant", "tool_calls", calls);
            byte[] bytes = mapper.writeValueAsBytes(Map.of("id", "reply", "model", "up-model",
                    "choices", List.of(Map.of("message", message, "finish_reason", calls.isEmpty() ? "stop" : "tool_calls")),
                    "usage", Map.of("prompt_tokens", 5, "completion_tokens", 2)));
            if (stream) {
                bytes = chatStream(ids).getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", stream ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (exchange) {
                exchange.getResponseBody().write(bytes);
            }
        });
        upstream.start();
        try {
            WebTestClient client = clientFor(upstream);
            ObjectNode request = mapper.createObjectNode().put("model", "alias").put("max_tokens", 256).put("stream", stream);
            request.set("tools", mapper.valueToTree(List.of(Map.of("name", "lookup",
                    "input_schema", Map.of("type", "object", "properties", Map.of("key", Map.of("type", "string")))))));
            ArrayNode history = request.putArray("messages");
            history.addObject().put("role", "user").put("content", "look up A and B");
            for (int round = 0; round < 3; round++) {
                byte[] response = client.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(request).exchange().expectStatus().isOk().expectBody().returnResult().getResponseBody();
                JsonNode reply = stream ? readAnthropicStream(response) : mapper.readTree(response);
                if (round == 2) {
                    assertThat(reply.at("/content/0/text").asText()).isEqualTo("finished");
                    assertThat(reply.path("stop_reason").asText()).isEqualTo("end_turn");
                    break;
                }
                assertThat(reply.path("stop_reason").asText()).isEqualTo("tool_use");
                ArrayNode blocks = (ArrayNode) reply.path("content");
                assertThat(blocks.size()).isEqualTo(round == 0 ? 2 : 1);
                history.addObject().put("role", "assistant").set("content", blocks);
                ArrayNode results = history.addObject().put("role", "user").putArray("content");
                for (int i = blocks.size() - 1; i >= 0; i--) {
                    JsonNode call = blocks.get(i);
                    String id = call.path("id").asText();
                    assertThat(call.at("/input/key").asText()).isEqualTo(id);
                    results.addObject().put("type", "tool_result").put("tool_use_id", id)
                            .put("content", "result-" + id);
                }
                results.addObject().put("type", "text").put("text", "continue");
            }
            JsonNode messages = captured.get(2).path("messages");
            assertThat(messages.findValuesAsText("tool_call_id")).containsExactly("B", "A", "C");
            assertThat(messages.get(2).path("content").asText()).isEqualTo("result-B");
            assertThat(messages.get(3).path("content").asText()).isEqualTo("result-A");
            assertThat(messages.get(4).path("content").asText()).isEqualTo("continue");
            assertThat(captured.get(2).path("model").asText()).isEqualTo("up-model");
        } finally {
            upstream.stop(0);
        }
    }

    /** Send both same-name tool starts before writing their argument deltas in reverse order. */
    private String chatStream(List<String> ids) throws java.io.IOException {
        List<Map<String, Object>> deltas = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            deltas.add(Map.of("tool_calls", List.of(Map.of("index", i, "id", ids.get(i),
                    "type", "function", "function", Map.of("name", "lookup", "arguments", "")))));
        }
        for (int i = ids.size() - 1; i >= 0; i--) {
            deltas.add(Map.of("tool_calls", List.of(Map.of("index", i, "function",
                    Map.of("arguments", mapper.writeValueAsString(Map.of("key", ids.get(i))))))));
        }
        if (ids.isEmpty()) {
            deltas.add(Map.of("content", "finished"));
        }
        StringBuilder wire = new StringBuilder();
        for (Map<String, Object> delta : deltas) {
            wire.append("data: ").append(mapper.writeValueAsString(Map.of("choices", List.of(Map.of(
                    "index", 0, "delta", delta))))).append("\n\n");
        }
        wire.append("data: ").append(mapper.writeValueAsString(Map.of("choices", List.of(Map.of("index", 0,
                "delta", Map.of(), "finish_reason", ids.isEmpty() ? "stop" : "tool_calls"))))).append("\n\n");
        return wire + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2}}\n\ndata: [DONE]\n\n";
    }

    /** Consume the public Messages SSE contract just as a client preparing a follow-up would. */
    private JsonNode readAnthropicStream(byte[] response) throws Exception {
        ObjectNode reply = mapper.createObjectNode();
        ArrayNode content = reply.putArray("content");
        Map<Integer, StringBuilder> arguments = new java.util.HashMap<>();
        boolean stopped = false;
        for (String line : new String(response, StandardCharsets.UTF_8).lines().toList()) {
            if (!line.startsWith("data:")) {
                continue;
            }
            JsonNode event = mapper.readTree(line.substring(5));
            int index = event.path("index").asInt();
            switch (event.path("type").asText()) {
                case "content_block_start" -> {
                    assertThat(index).isEqualTo(content.size());
                    content.add(event.get("content_block"));
                }
                case "content_block_delta" -> {
                    JsonNode delta = event.get("delta");
                    if (delta.has("partial_json")) {
                        arguments.computeIfAbsent(index, ignored -> new StringBuilder()).append(delta.get("partial_json").asText());
                    } else if (delta.has("text")) {
                        ObjectNode block = (ObjectNode) content.get(index);
                        block.put("text", block.path("text").asText() + delta.get("text").asText());
                    }
                }
                case "content_block_stop" -> {
                    if (arguments.containsKey(index)) {
                        ((ObjectNode) content.get(index)).set("input", mapper.readTree(arguments.remove(index).toString()));
                    }
                }
                case "message_delta" -> {
                    reply.set("stop_reason", event.at("/delta/stop_reason"));
                    assertThat(event.at("/usage/output_tokens").asInt()).isEqualTo(2);
                }
                case "message_stop" -> stopped = true;
                case "error" -> throw new AssertionError(event);
                default -> { }
            }
        }
        assertThat(stopped).isTrue();
        return reply;
    }

    /** Wire real HTTP codecs, router orchestration and provider; replace external storage. */
    private WebTestClient clientFor(HttpServer server) {
        var circuit = ProviderTestUtil.noopCircuitBreakerManager();
        var provider = new OpenAiProviderClient(new ReactorClientHttpConnector(), mapper, new GatewayProperties(),
                circuit, new ReasoningSemanticMapper());
        var router = mock(ModelRouter.class);
        var route = RouteResult.builder().providerName("test").providerType(ProviderType.OPENAI)
                .providerBaseUrl("http://127.0.0.1:" + server.getAddress().getPort()).providerApiKey("test")
                .providerTimeoutSeconds(5).targetModel("up-model").build();
        when(router.routeAll(any())).thenReturn(List.of(route));
        var service = new ChatGatewayService(router, new DefaultCapabilityChecker(),
                new ProviderClientFactory(List.of(provider)), mock(RequestStatsCollector.class),
                new FailoverStrategy(circuit), mock(ActiveRequestTracker.class), mapper);
        var adapter = new AnthropicProtocolAdapter(mapper,
                new com.code.aigateway.sdk.protocol.AnthropicProtocolAdapter(mapper));
        return WebTestClient.bindToController(new AnthropicMessagesController(service, adapter)).build();
    }
}
