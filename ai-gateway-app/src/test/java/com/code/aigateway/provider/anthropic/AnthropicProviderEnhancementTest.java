package com.code.aigateway.provider.anthropic;

import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.core.capability.ReasoningSemanticMapper;
import com.code.aigateway.core.resilience.CircuitBreakerManager;
import com.code.aigateway.sdk.model.UnifiedGenerationConfig;
import com.code.aigateway.sdk.model.UnifiedMessage;
import com.code.aigateway.sdk.model.UnifiedPart;
import com.code.aigateway.sdk.model.UnifiedReasoningConfig;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.code.aigateway.sdk.model.UnifiedTool;
import com.code.aigateway.sdk.model.UnifiedToolCall;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import reactor.test.StepVerifier;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("AnthropicProviderClient 跨协议稳定性与计费修复测试")
class AnthropicProviderEnhancementTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpServer httpServer;
    private AnthropicProviderClient client;
    private final AtomicReference<String> capturedBody = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        GatewayProperties props = new GatewayProperties();
        CircuitBreakerManager cb = new CircuitBreakerManager(props);
        cb.init();
        client = new AnthropicProviderClient(
                new ReactorClientHttpConnector(),
                objectMapper,
                props,
                cb,
                new ReasoningSemanticMapper()
        );
    }

    @AfterEach
    void tearDown() {
        if (httpServer != null) {
            httpServer.stop(0);
        }
    }

    @Test
    @DisplayName("并行工具部分返回 + 后续 user 文本消息合并时不抛出 UnsupportedOperationException；thinking 自动修正 max_tokens > budget_tokens 并移除冲突采样参数与 illegal summary")
    void partialToolResultMergeAndThinkingSanitization() throws Exception {
        String okBody = """
                {"id":"msg_1","type":"message","role":"assistant","model":"claude-sonnet-4-6",
                 "content":[{"type":"text","text":"ok"}],
                 "stop_reason":"end_turn",
                 "usage":{"input_tokens":10,"output_tokens":5}}
                """;
        startServer(200, MediaType.APPLICATION_JSON_VALUE, okBody);

        UnifiedMessage user1 = new UnifiedMessage();
        user1.setRole("user");
        user1.setParts(List.of(textPart("call two tools")));

        UnifiedMessage assistant = new UnifiedMessage();
        assistant.setRole("assistant");
        UnifiedToolCall tc1 = new UnifiedToolCall();
        tc1.setId("call_1");
        tc1.setToolName("t1");
        tc1.setArgumentsJson("{}");
        UnifiedToolCall tc2 = new UnifiedToolCall();
        tc2.setId("call_2");
        tc2.setToolName("t2");
        tc2.setArgumentsJson("{}");
        assistant.setToolCalls(List.of(tc1, tc2));

        // 仅返回 call_1 的 tool result，紧接着直接来一条 user 文本消息（触发合成缺失 call_2 + 合并相邻 user）
        UnifiedMessage toolResult1 = new UnifiedMessage();
        toolResult1.setRole("tool");
        toolResult1.setToolCallId("call_1");
        toolResult1.setParts(List.of(textPart("r1")));

        UnifiedMessage user2 = new UnifiedMessage();
        user2.setRole("user");
        user2.setParts(List.of(textPart("continue please")));

        UnifiedRequest req = new UnifiedRequest();
        req.setRequestProtocol("openai-chat");
        req.setProvider("anthropic");
        req.setModel("claude-sonnet-4-6");
        req.setMessages(List.of(user1, assistant, toolResult1, user2));
        UnifiedTool tool = new UnifiedTool();
        tool.setName("t1");
        tool.setInputSchema(Map.of("type", "object"));
        req.setTools(List.of(tool));

        UnifiedGenerationConfig gen = new UnifiedGenerationConfig();
        gen.setParallelToolCalls(Boolean.FALSE);
        gen.setMaxOutputTokens(1024); // 小于 budgetTokens，必须自动抬升
        gen.setTemperature(0.7);
        gen.setTopK(40);
        UnifiedReasoningConfig reasoning = new UnifiedReasoningConfig();
        reasoning.setEnabled(true);
        reasoning.setBudgetTokens(4096);
        reasoning.setSummary("auto");
        gen.setReasoning(reasoning);
        req.setGenerationConfig(gen);

        UnifiedRequest.ProviderExecutionContext ctx = new UnifiedRequest.ProviderExecutionContext();
        ctx.setProviderName("anthropic-test");
        ctx.setProviderBaseUrl("http://127.0.0.1:" + httpServer.getAddress().getPort());
        ctx.setProviderApiKey("sk-ant-test");
        req.setExecutionContext(ctx);

        StepVerifier.create(client.chat(req))
                .assertNext(resp -> assertEquals("ok", resp.getOutputs().get(0).getParts().get(0).getText()))
                .verifyComplete();

        JsonNode sent = objectMapper.readTree(capturedBody.get());
        // 1. thinking 不包含非法 summary 字段，max_tokens 自动抬升至 > budget_tokens，且移除冲突的 temperature / top_k
        assertTrue(sent.path("max_tokens").asInt() > 4096);
        assertFalse(sent.has("temperature"));
        assertFalse(sent.has("top_k"));
        assertFalse(sent.path("thinking").has("summary"));
        assertEquals(4096, sent.path("thinking").path("budget_tokens").asInt());

        // 2. parallelToolCalls=false 映射为 tool_choice.disable_parallel_tool_use=true
        assertTrue(sent.path("tool_choice").path("disable_parallel_tool_use").asBoolean());

        // 3. tool_result (call_1 + 补齐的 call_2) 与 user2 合并为同一条 user 消息，且无异常
        JsonNode msgs = sent.path("messages");
        assertEquals(3, msgs.size());
        JsonNode mergedUserContent = msgs.get(2).path("content");
        assertTrue(mergedUserContent.isArray());
        assertEquals(3, mergedUserContent.size());
        assertEquals("tool_result", mergedUserContent.get(0).path("type").asText());
        assertEquals("tool_result", mergedUserContent.get(1).path("type").asText());
        assertEquals("text", mergedUserContent.get(2).path("type").asText());
    }

    @Test
    @DisplayName("流式 mergeAnthropicUsage 不重复累加 cache_read_input_tokens，且正确解析 5m/1h 写缓存明细")
    void streamUsageNoDoubleCountAndCacheTiers() throws Exception {
        String sse = ""
                + "event: message_start\n"
                + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_s1\",\"role\":\"assistant\",\"model\":\"claude-sonnet-4-6\","
                + "\"usage\":{\"input_tokens\":100,\"cache_read_input_tokens\":500,\"cache_creation_input_tokens\":200,"
                + "\"cache_creation\":{\"ephemeral_5m_input_tokens\":120,\"ephemeral_1h_input_tokens\":80},\"output_tokens\":0}}}\n\n"
                + "event: content_block_start\n"
                + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"hello\"}}\n\n"
                + "event: content_block_stop\n"
                + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                + "event: message_delta\n"
                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                + "\"usage\":{\"cache_read_input_tokens\":500,\"output_tokens\":25}}\n\n"
                + "event: message_stop\n"
                + "data: {\"type\":\"message_stop\"}\n\n";
        startServer(200, MediaType.TEXT_EVENT_STREAM_VALUE, sse);

        UnifiedMessage user = new UnifiedMessage();
        user.setRole("user");
        user.setParts(List.of(textPart("hi")));

        UnifiedRequest req = new UnifiedRequest();
        req.setRequestProtocol("anthropic");
        req.setProvider("anthropic");
        req.setModel("claude-sonnet-4-6");
        req.setMessages(List.of(user));
        req.setStream(true);
        UnifiedRequest.ProviderExecutionContext ctx = new UnifiedRequest.ProviderExecutionContext();
        ctx.setProviderName("anthropic-test");
        ctx.setProviderBaseUrl("http://127.0.0.1:" + httpServer.getAddress().getPort());
        ctx.setProviderApiKey("sk-ant-test");
        req.setExecutionContext(ctx);

        List<UnifiedStreamEvent> events = client.streamChat(req).collectList().block();
        assertNotNull(events);
        UnifiedStreamEvent end = events.stream().filter(e -> "done".equals(e.getType())).findFirst().orElseThrow();
        assertNotNull(end.getUsage());
        // 正确输入总量应为 100 + 500 + 200 = 800（不应因 message_delta 重复加一次 500 变成 1300！）
        assertEquals(800, end.getUsage().getInputTokens());
        assertEquals(25, end.getUsage().getOutputTokens());
        assertEquals(825, end.getUsage().getTotalTokens());
        assertEquals(500, end.getUsage().getCachedInputTokens());
        assertEquals(200, end.getUsage().getCacheCreationInputTokens());
        assertEquals(120, end.getUsage().getCacheCreation5mInputTokens());
        assertEquals(80, end.getUsage().getCacheCreation1hInputTokens());
    }

    private UnifiedPart textPart(String text) {
        UnifiedPart part = new UnifiedPart();
        part.setType("text");
        part.setText(text);
        return part;
    }

    private void startServer(int status, String contentType, String body) throws Exception {
        httpServer = HttpServer.create(new InetSocketAddress(0), 0);
        httpServer.createContext("/v1/messages", exchange -> {
            try {
                capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, contentType);
                exchange.sendResponseHeaders(status, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            } finally {
                exchange.close();
            }
        });
        httpServer.setExecutor(Executors.newCachedThreadPool());
        httpServer.start();
    }
}
