package com.code.aigateway.core.service;

import com.code.aigateway.provider.ProviderType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** Verify which side executes hosted tools, including replay with no tools declared on the next turn. */
class AnthropicServerToolWireTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ProtocolRouteMatrixTest fixture = new ProtocolRouteMatrixTest();

    private static final String REQUEST = """
            {"model":"alias","max_tokens":32,"messages":[{"role":"user","content":"find and analyze"}],"tools":[
              {"type":"web_search_20250305","name":"web_search","max_uses":2,"allowed_domains":["example.org"],
               "user_location":{"type":"approximate","city":"Oslo"}},
              {"type":"code_execution_20250825","name":"code_execution"},
              {"type":"web_fetch_20250910","name":"web_fetch","max_uses":2}]}
            """;
    private static final String BLOCKS = """
            [{"type":"server_tool_use","id":"srv-search","name":"web_search","input":{"query":"sun"}},
             {"type":"web_search_tool_result","tool_use_id":"srv-search","content":[{"type":"web_search_result","encrypted_content":"seal"}]},
             {"type":"text","text":"found","citations":[{"type":"web_search_result_location","encrypted_index":"ref"}]},
             {"type":"server_tool_use","id":"srv-exec","name":"bash_code_execution","input":{"command":"pwd"}},
             {"type":"bash_code_execution_tool_result","tool_use_id":"srv-exec","content":{"type":"bash_code_execution_result","stdout":"output"}}]
            """;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nativeHostedCallsAndResultsSurviveResponseAndReplay(boolean stream) throws Exception {
        var recorded = new CopyOnWriteArrayList<JsonNode>();
        var response = mapper.createObjectNode().put("id", "m").put("type", "message").put("role", "assistant")
                .put("model", "up-model").put("stop_reason", "pause_turn").set("content", mapper.readTree(BLOCKS));
        var frames = streamFrames(response.get("content"));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            try (exchange) {
                var body = mapper.readTree(exchange.getRequestBody());
                recorded.add(body);
                boolean sse = body.path("stream").asBoolean();
                String wire = sse ? java.util.stream.StreamSupport.stream(frames.spliterator(), false)
                        .map(frame -> "event: " + frame.path("type").asText()
                        + "\ndata: " + frame + "\n\n").collect(java.util.stream.Collectors.joining()) : response.toString();
                byte[] bytes = wire.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", sse ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var client = fixture.gateway(ProviderType.ANTHROPIC, server, ProviderType.OPENAI_RESPONSES);
            var body = (ObjectNode) mapper.readTree(REQUEST);
            body.put("stream", stream);
            var result = client.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                    .exchange().expectStatus().isOk().expectBody().returnResult().getResponseBody();
            assertThat(recorded.getFirst().get("tools")).isEqualTo(body.get("tools"));
            JsonNode replay;
            if (stream) {
                var received = mapper.createArrayNode();
                for (String line : new String(result, StandardCharsets.UTF_8).lines().toList()) {
                    if (line.startsWith("data:")) received.add(mapper.readTree(line.substring(5)));
                }
                assertThat(received).isEqualTo(frames);
                var blocks = mapper.createArrayNode();
                for (var frame : received) {
                    if ("content_block_start".equals(frame.path("type").asText())) blocks.add(frame.get("content_block"));
                    if ("input_json_delta".equals(frame.at("/delta/type").asText())) {
                        ((ObjectNode) blocks.get(frame.get("index").asInt()))
                                .set("input", mapper.readTree(frame.at("/delta/partial_json").asText()));
                    }
                }
                replay = blocks;
            } else {
                var message = mapper.readTree(result);
                assertThat(message.get("stop_reason").asText()).isEqualTo("pause_turn");
                replay = message.get("content");
            }
            assertThat(replay).isEqualTo(mapper.readTree(BLOCKS));
            body.remove("tools");
            body.put("stream", false);
            ((ArrayNode) body.get("messages")).addObject().put("role", "assistant").set("content", replay);
            client.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                    .exchange().expectStatus().isOk();
            assertThat(recorded).hasSize(2);
            assertThat(recorded.getLast().at("/messages/1/content")).isEqualTo(replay);
        } finally {
            server.stop(0);
        }
    }

    /** Include native argument deltas and distinct versioned result blocks. */
    private ArrayNode streamFrames(JsonNode blocks) {
        var frames = mapper.createArrayNode();
        frames.addObject().put("type", "message_start").putObject("message").put("id", "m");
        for (int i = 0; i < blocks.size(); i++) {
            ObjectNode block = blocks.get(i).deepCopy();
            JsonNode input = block.get("input");
            if (input != null) block.putObject("input");
            frames.addObject().put("type", "content_block_start").put("index", i).set("content_block", block);
            if (input != null) frames.addObject().put("type", "content_block_delta").put("index", i)
                    .putObject("delta").put("type", "input_json_delta").put("partial_json", input.toString());
            frames.addObject().put("type", "content_block_stop").put("index", i);
        }
        frames.addObject().put("type", "message_delta").putObject("delta").put("stop_reason", "pause_turn");
        frames.addObject().put("type", "message_stop");
        return frames;
    }

    @ParameterizedTest
    @EnumSource(value = ProviderType.class, names = {"OPENAI", "OPENAI_RESPONSES", "GEMINI"})
    void incompatibleCandidatesRejectDeclarationsAndResultOnlyHistory(ProviderType upstream) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/", exchange -> {
            try (exchange) {
                attempts.incrementAndGet();
                exchange.sendResponseHeaders(500, -1);
            }
        });
        server.start();
        try {
            var client = fixture.gateway(upstream, server);
            var body = (ObjectNode) mapper.readTree(REQUEST);
            for (String scenario : List.of("tools", "web_fetch", "messages", "container")) {
                if ("web_fetch".equals(scenario)) {
                    var fetch = body.path("tools").get(2);
                    body.putArray("tools").add(fetch);
                }
                if ("messages".equals(scenario)) {
                    body.remove("tools");
                    ((ArrayNode) body.get("messages")).addObject().put("role", "assistant").set("content", mapper.readTree(BLOCKS));
                }
                if ("container".equals(scenario)) body.put("container", "account-bound-id");
                var detail = client.post().uri("/v1/messages").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                        .exchange().expectStatus().isBadRequest().expectBody().returnResult().getResponseBody();
                assertThat(mapper.readTree(detail).at("/error/message").asText())
                        .contains("container".equals(scenario) ? "container" : "Anthropic server tool");
            }
            assertThat(attempts).hasValue(0);
        } finally {
            server.stop(0);
        }
    }
}
