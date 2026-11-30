package com.code.aigateway.core.service;

import com.code.aigateway.provider.ProviderType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.MediaType;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** Verify history semantics at the HTTP boundary after routing and provider encoding. */
class InstructionAndReplayWireTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ProtocolRouteMatrixTest fixture = new ProtocolRouteMatrixTest();
    private final List<JsonNode> captured = new CopyOnWriteArrayList<>();
    private HttpServer server;

    @BeforeEach
    void startRecordingUpstream() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                captured.add(mapper.readTree(exchange.getRequestBody()));
                String reply = exchange.getRequestURI().getPath().endsWith("/responses")
                        ? "{\"id\":\"r\",\"status\":\"completed\",\"output\":[]}"
                        : "{\"id\":\"r\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}";
                boolean atLimit = captured.getLast().path("messages").size() == 400;
                byte[] bytes = (atLimit ? """
                        {"error":{"type":"invalid_request_error","code":"context_length_exceeded","message":"private-upstream-sentinel"}}
                        """ : reply).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(atLimit ? 400 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stopRecordingUpstream() {
        server.stop(0);
    }

    @ParameterizedTest
    @EnumSource(value = ProviderType.class, names = {"OPENAI", "OPENAI_RESPONSES"})
    void bothOpenAiDirectionsKeepInstructionRolesAndPositions(ProviderType upstream) {
        boolean chatInput = upstream == ProviderType.OPENAI_RESPONSES;
        ObjectNode body = mapper.createObjectNode().put("model", "alias");
        ArrayNode turns = body.putArray(chatInput ? "messages" : "input");
        for (String role : List.of("system", "developer", "user", "system", "assistant", "developer", "user")) {
            turns.addObject().put("role", role).put("content", role + turns.size());
        }
        fixture.gateway(upstream, server).post().uri(chatInput ? "/v1/chat/completions" : "/v1/responses")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectStatus().isOk();
        JsonNode outbound = captured.getFirst().path(chatInput ? "input" : "messages");
        assertThat(outbound).hasSize(turns.size());
        for (int i = 0; i < turns.size(); i++) {
            assertThat(outbound.get(i).path("role")).isEqualTo(turns.get(i).path("role"));
            JsonNode content = outbound.get(i).path("content");
            assertThat(content.isTextual() ? content.asText() : content.at("/0/text").asText())
                    .isEqualTo(turns.get(i).path("content").asText());
        }
    }

    @ParameterizedTest
    @EnumSource(value = ProviderType.class, names = {"ANTHROPIC", "GEMINI"})
    void midConversationInstructionRejectsIncompatibleRouteBeforeHttp(ProviderType upstream) {
        var request = mapper.createObjectNode().put("model", "alias");
        var input = request.putArray("input");
        input.addObject().put("role", "user").put("content", "first");
        input.addObject().put("role", "system").put("content", "late");
        fixture.gateway(upstream, server).post().uri("/v1/responses").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request).exchange().expectStatus().isBadRequest();
        assertThat(captured).isEmpty();
    }

    @Test
    void hundredRoundsKeepSameNameCallPairsAndClientCanResumeWithShorterHistory() {
        var client = fixture.gateway(ProviderType.OPENAI, server);
        for (int firstRound : List.of(0, 99)) {
            var request = mapper.createObjectNode().put("model", "alias");
            ArrayNode input = request.putArray("input");
            for (int round = firstRound; round < 100; round++) {
                input.addObject().put("role", "user").put("content", "turn-" + round);
                for (String suffix : List.of("a", "b")) {
                    String id = "call_" + round + suffix;
                    input.addObject().put("type", "function_call").put("name", "lookup")
                            .put("call_id", id).put("arguments", "{\"key\":\"" + id + "\"}");
                }
                for (String suffix : List.of("b", "a")) {
                    String id = "call_" + round + suffix;
                    input.addObject().put("type", "function_call_output").put("call_id", id).put("output", "result-" + id);
                }
            }
            var exchange = client.post().uri("/v1/responses").contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(request).exchange();
            if (firstRound == 0) {
                exchange.expectStatus().isBadRequest().expectBody()
                        .jsonPath("$.error.code").isEqualTo("context_length_exceeded")
                        .jsonPath("$.error.message").isEqualTo(
                                "The model's context window was exceeded. Shorten the conversation and retry.");
            } else {
                exchange.expectStatus().isOk().expectBody().jsonPath("$.status").isEqualTo("completed");
            }
            JsonNode messages = captured.getLast().path("messages");
            assertThat(messages).hasSize((100 - firstRound) * 4);
            for (int round = firstRound; round < 100; round++) {
                int offset = (round - firstRound) * 4;
                assertThat(messages.get(offset).path("content").asText()).isEqualTo("turn-" + round);
                for (int i = 0; i < 2; i++) {
                    String id = "call_" + round + (i == 0 ? "a" : "b");
                    JsonNode call = messages.get(offset + 1).path("tool_calls").get(i);
                    assertThat(call.path("id").asText()).isEqualTo(id);
                    assertThat(call.at("/function/arguments").asText()).isEqualTo("{\"key\":\"" + id + "\"}");
                    assertThat(messages.get(offset + 3 - i).path("tool_call_id").asText()).isEqualTo(id);
                    assertThat(messages.get(offset + 3 - i).path("content").asText()).isEqualTo("result-" + id);
                }
            }
        }
    }
}
