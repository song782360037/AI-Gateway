package com.code.aigateway.core.service;

import com.code.aigateway.provider.ProviderType;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.MediaType;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;

class ToolArgumentBoundaryHttpTest {
    private final ProtocolRouteMatrixTest fixture = new ProtocolRouteMatrixTest();

    @ParameterizedTest
    @EnumSource(ProviderType.class)
    void rejectsDamagedHistoryAtItsFieldBeforeRouting(ProviderType clientType) throws Exception {
        String path = switch (clientType) {
            case OPENAI -> "/v1/chat/completions";
            case OPENAI_RESPONSES -> "/v1/responses";
            case ANTHROPIC -> "/v1/messages";
            case GEMINI -> "/v1beta/models/alias:generateContent";
        };
        String body = switch (clientType) {
            case OPENAI -> """
                    {"model":"alias","messages":[{"role":"assistant","tool_calls":[{"id":"a","type":"function","function":{"name":"f","arguments":"{} secret"}}]}]}
                    """;
            case OPENAI_RESPONSES -> """
                    {"model":"alias","input":[{"type":"function_call","name":"f","call_id":"a","arguments":"[]"}]}
                    """;
            case ANTHROPIC -> """
                    {"model":"alias","max_tokens":8,"messages":[{"role":"assistant","content":[{"type":"tool_use","id":"a","name":"f"}]}]}
                    """;
            case GEMINI -> """
                    {"contents":[{"role":"model","parts":[{"functionCall":{"name":"f","id":"a","args":[]}}]}]}
                    """;
        };
        String field = switch (clientType) {
            case OPENAI -> "messages[0].tool_calls[0].function.arguments";
            case OPENAI_RESPONSES -> "input[0].arguments";
            case ANTHROPIC -> "messages[0].content[0].input";
            case GEMINI -> "contents[0].parts[0].functionCall.args";
        };
        var hits = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            try (exchange) { exchange.sendResponseHeaders(500, -1); }
        });
        server.start();
        try {
            fixture.gateway(clientType, server).post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                    .exchange().expectStatus().isBadRequest().expectBody()
                    .jsonPath("$.error.message").value(containsString(field));
            assertThat(hits).hasValue(0);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @EnumSource(ProviderType.class)
    void malformedCompletedUpstreamCallIsReportedAsBadGateway(ProviderType provider) throws Exception {
        String body = switch (provider) {
            case OPENAI -> """
                    {"id":"r","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","tool_calls":[{"id":"a","function":{"name":"f","arguments":"{} private-data"}}]}}]}
                    """;
            case OPENAI_RESPONSES -> """
                    {"id":"r","status":"completed","output":[{"type":"function_call","call_id":"a","name":"f","arguments":"null"}]}
                    """;
            case ANTHROPIC -> """
                    {"id":"r","stop_reason":"tool_use","content":[{"type":"tool_use","id":"a","name":"f","input":[]}]}
                    """;
            case GEMINI -> """
                    {"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[{"functionCall":{"name":"f","args":null}}]}}]}
                    """;
        };
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            fixture.gateway(provider, server).post().uri("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("""
                            {"model":"alias","messages":[{"role":"user","content":"lookup"}]}
                            """).exchange().expectStatus().isEqualTo(502).expectBody()
                    .jsonPath("$.error.code").isEqualTo("PROVIDER_ERROR")
                    .jsonPath("$.error.message").value(text -> assertThat((String) text)
                            .contains("complete JSON object").doesNotContain("private-data"));
        } finally {
            server.stop(0);
        }
    }
}
