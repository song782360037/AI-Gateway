package com.code.aigateway.provider.anthropic;

import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.api.request.AnthropicMessagesRequest;
import com.code.aigateway.core.protocol.AnthropicProtocolAdapter;
import com.code.aigateway.core.router.ModelRouter;
import com.code.aigateway.core.router.RouteResult;
import com.code.aigateway.core.service.CountTokensService;
import com.code.aigateway.core.token.TokenEstimator;
import com.code.aigateway.provider.ProviderClientFactory;
import com.code.aigateway.core.capability.ReasoningSemanticMapper;
import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.sdk.model.UnifiedGenerationConfig;
import com.code.aigateway.sdk.model.UnifiedMessage;
import com.code.aigateway.sdk.model.UnifiedPart;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedResponse;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.code.aigateway.sdk.model.UnifiedTool;
import com.code.aigateway.sdk.model.UnifiedToolCall;
import com.code.aigateway.sdk.model.UnifiedToolChoice;

import com.code.aigateway.provider.ProviderType;
import com.code.aigateway.provider.util.ProviderTestUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

/**
 * Anthropic 提供商客户端单元测试
 * <p>
 * 使用 JDK HttpServer 模拟上游 Anthropic Messages API。
 * </p>
 */
class AnthropicProviderClientTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpServer httpServer;
    private AnthropicProviderClient providerClient;
    private AtomicReference<String> requestPath;
    private AtomicReference<String> apiKeyHeader;
    private AtomicReference<String> anthropicVersionHeader;
    private AtomicReference<String> requestBody;

    @BeforeEach
    void setUp() {
        requestPath = new AtomicReference<>();
        apiKeyHeader = new AtomicReference<>();
        anthropicVersionHeader = new AtomicReference<>();
        requestBody = new AtomicReference<>();
    }

    @AfterEach
    void tearDown() {
        if (httpServer != null) {
            httpServer.stop(0);
        }
    }

    @Test
    void countTokensAndChatSendSameHistoryAndFallbackUsesIt() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        startServer(exchange -> {
            captureRequest(exchange);
            if (calls.incrementAndGet() == 1) {
                writeResponse(exchange, 200, "application/json", """
                        {"id":"m","model":"claude","content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn"}
                        """);
            } else if (calls.get() == 2) {
                writeResponse(exchange, 200, "application/json", "{\"input_tokens\":27}");
            } else {
                writeResponse(exchange, 503, "application/json", "{\"error\":{\"message\":\"unavailable\"}}");
            }
        });
        providerClient = newProviderClient(5);
        var dto = objectMapper.readValue("""
                {"model":"claude","cache_control":{"type":"ephemeral","ttl":"5m"},
                 "tools":[{"name":"find","input_schema":{"type":"object"},"cache_control":{"type":"ephemeral","ttl":"1h"}}],
                 "system":[{"type":"text","text":"policy"}],"messages":[
                 {"role":"user","content":"lookup"},
                 {"role":"assistant","content":[{"type":"tool_use","id":"a","name":"find","input":{"q":1}}]},
                 {"role":"user","content":[{"type":"tool_result","tool_use_id":"a","content":"ok"},{"type":"text","text":"continue"}]}]}
                """, AnthropicMessagesRequest.class);
        var adapter = new AnthropicProtocolAdapter(objectMapper, new com.code.aigateway.sdk.protocol.AnthropicProtocolAdapter(objectMapper));
        var unified = adapter.parse(dto);
        unified.setExecutionContext(buildBasicRequest(false).getExecutionContext());
        providerClient.chat(unified).block(Duration.ofSeconds(5));
        var chat = objectMapper.readTree(requestBody.get());
        assertEquals("5m", chat.at("/cache_control/ttl").asText());
        assertEquals("1h", chat.at("/tools/0/cache_control/ttl").asText());

        var router = mock(ModelRouter.class);
        var factory = mock(ProviderClientFactory.class);
        var estimator = mock(TokenEstimator.class);
        when(router.route(any())).thenReturn(RouteResult.builder().providerType(ProviderType.ANTHROPIC)
                .providerName("anthropic").targetModel("claude").providerBaseUrl(unified.getExecutionContext().getProviderBaseUrl()).build());
        when(factory.getClient(ProviderType.ANTHROPIC)).thenReturn(providerClient);
        when(estimator.estimate(any(), eq("claude"))).thenReturn(23);
        var counter = new CountTokensService(router, factory, estimator);
        assertEquals(Map.of("input_tokens", 27), counter.countTokens(dto, adapter).block(Duration.ofSeconds(5)));
        var count = objectMapper.readTree(requestBody.get());
        assertEquals(chat.get("cache_control"), count.get("cache_control"));
        assertEquals(chat.get("tools"), count.get("tools"));
        assertEquals(chat.get("system"), count.get("system"));
        assertEquals(chat.get("messages"), count.get("messages"));
        assertEquals(Map.of("input_tokens", 23), counter.countTokens(dto, adapter).block(Duration.ofSeconds(5)));
        var captured = ArgumentCaptor.forClass(UnifiedRequest.class);
        verify(estimator).estimate(captured.capture(), eq("claude"));
        assertEquals(unified.getSystemPrompt(), captured.getValue().getSystemPrompt());
        assertEquals(unified.getMessages(), captured.getValue().getMessages());
    }

    // ==================== 1. 非流式文本响应解析 ====================

    @Test
    void chat_textResponse_returnsUnifiedResponse() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "id": "msg_123",
                      "type": "message",
                      "role": "assistant",
                      "model": "claude-3-5-sonnet-20241022",
                      "content": [
                        {"type": "text", "text": "你好，这是 Anthropic 的文本响应"}
                      ],
                      "stop_reason": "end_turn",
                      "usage": {"input_tokens": 12, "output_tokens": 8}
                    }
                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.chat(buildBasicRequest(false)))
                .assertNext(response -> {
                    assertEquals("msg_123", response.getId());
                    assertEquals("claude-3-5-sonnet-20241022", response.getModel());
                    assertEquals("anthropic", response.getProvider());
                    assertEquals("stop", response.getFinishReason());
                    assertNotNull(response.getUsage());
                    assertEquals(12, response.getUsage().getInputTokens());
                    assertEquals(8, response.getUsage().getOutputTokens());
                    assertEquals(20, response.getUsage().getTotalTokens());
                    assertEquals("assistant", response.getOutputs().getFirst().getRole());
                    assertEquals("你好，这是 Anthropic 的文本响应",
                            response.getOutputs().getFirst().getParts().getFirst().getText());
                    assertNull(response.getOutputs().getFirst().getToolCalls());
                })
                .verifyComplete();

        // 验证请求头
        assertEquals("/v1/messages", requestPath.get());
        assertEquals("test-anthropic-key", apiKeyHeader.get());
        assertEquals("2023-06-01", anthropicVersionHeader.get());
    }

    // ==================== 2. 非流式工具调用解析 ====================

    @Test
    void chat_toolUseResponse_parsesToolCalls() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "id": "msg_tool_1",
                      "type": "message",
                      "role": "assistant",
                      "model": "claude-3-5-sonnet-20241022",
                      "content": [
                        {
                          "type": "tool_use",
                          "id": "toolu_123",
                          "name": "get_weather",
                          "input": {"city": "Shanghai", "unit": "celsius"}
                        }
                      ],
                      "stop_reason": "tool_use",
                      "usage": {"input_tokens": 21, "output_tokens": 13}
                    }
                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.chat(buildBasicRequest(false)))
                .assertNext(response -> {
                    assertEquals("tool_calls", response.getFinishReason());
                    assertNotNull(response.getOutputs().getFirst().getToolCalls());
                    assertEquals(1, response.getOutputs().getFirst().getToolCalls().size());

                    UnifiedToolCall tc = response.getOutputs().getFirst().getToolCalls().getFirst();
                    assertEquals("toolu_123", tc.getId());
                    assertEquals("function", tc.getType());
                    assertEquals("get_weather", tc.getToolName());
                    assertTrue(tc.getArgumentsJson().contains("Shanghai"));
                    assertEquals(34, response.getUsage().getTotalTokens());
                })
                .verifyComplete();
    }

    // ==================== 2b. 非流式 stop_sequence 透传 ====================

    @Test
    void chat_stopSequenceResponse_setsStopSequenceField() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "id": "msg_ss",
                      "type": "message",
                      "role": "assistant",
                      "model": "claude-3-5-sonnet-20241022",
                      "content": [{"type": "text", "text": "被停止序列截断"}],
                      "stop_reason": "stop_sequence",
                      "stop_sequence": "END",
                      "usage": {"input_tokens": 10, "output_tokens": 5}
                    }
                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.chat(buildBasicRequest(false)))
                .assertNext(response -> {
                    assertEquals("stop_sequence", response.getFinishReason(),
                            "stop_sequence 应保持原样透传到 Unified finishReason");
                    assertEquals("END", response.getStopSequence(),
                            "stop_sequence 值应被解析到 UnifiedResponse.stopSequence");
                })
                .verifyComplete();
    }

    // ==================== 2c. 非流式 server_tool_use 解析 ====================

    @Test
    void chat_serverToolUseContentBlock_parsedIntoUnifiedPart() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "id": "msg_stu",
                      "type": "message",
                      "role": "assistant",
                      "model": "claude-3-5-sonnet-20241022",
                      "content": [
                        {"type": "text", "text": "正在为您搜索"},
                        {"type": "server_tool_use", "tool_type": "web_search", "tool_use_id": "srvu_001"},
                        {"type": "web_search_tool_result", "tool_use_id": "srvu_001", "content": [{"type": "text", "text": "搜索结果"}]}
                      ],
                      "stop_reason": "end_turn",
                      "usage": {"input_tokens": 15, "output_tokens": 8}
                    }
                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.chat(buildBasicRequest(false)))
                .assertNext(response -> {
                    List<UnifiedPart> parts = response.getOutputs().getFirst().getParts();
                    assertNotNull(parts);
                    assertTrue(parts.size() >= 2, "应包含文本 part + 服务器端工具 part");
                    // 第一个 part 是文本
                    assertEquals("text", parts.get(0).getType());
                    // 后续应包含 server_tool_use / web_search_tool_result 类型 part
                    boolean hasServerToolPart = parts.stream()
                            .anyMatch(p -> UnifiedPart.TYPE_SERVER_TOOL_USE.equals(p.getType())
                                    || UnifiedPart.TYPE_WEB_SEARCH_TOOL_RESULT.equals(p.getType()));
                    assertTrue(hasServerToolPart, "服务器端工具 content block 应被解析为 UnifiedPart");
                })
                .verifyComplete();
    }

    // ==================== 3. 流式文本响应解析 ====================

    @Test
    void streamChat_textResponse_parsesDeltaAndDone() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.TEXT_EVENT_STREAM_VALUE, """
                    data: {"type":"message_start","message":{"id":"msg_s1","type":"message","role":"assistant","model":"claude-3-5-sonnet-20241022","usage":{"input_tokens":17}}}

                    data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"你好"}}

                    data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"，世界"}}

                    data: {"type":"message_delta","delta":{"stop_reason":"max_tokens"},"usage":{"output_tokens":9}}

                    data: {"type":"message_stop"}

                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.streamChat(buildBasicRequest(true)))
                .assertNext(event -> {
                    // message_start 事件产生 usage_only 事件，携带初始 input_tokens
                    assertEquals(UnifiedStreamEvent.TYPE_USAGE_ONLY, event.getType());
                    assertEquals(17, event.getUsage().getInputTokens());
                    // 无缓存时 rawInputTokens 等于 inputTokens
                    assertEquals(17, event.getUsage().getRawInputTokens());
                })
                .assertNext(event -> {
                    assertEquals("text_delta", event.getType());
                    assertEquals("你好", event.getTextDelta());
                })
                .assertNext(event -> {
                    assertEquals("text_delta", event.getType());
                    assertEquals("，世界", event.getTextDelta());
                })
                .assertNext(event -> {
                    assertEquals("done", event.getType());
                    assertEquals("length", event.getFinishReason());
                    assertEquals(17, event.getUsage().getInputTokens());
                    assertEquals(17, event.getUsage().getRawInputTokens());
                    assertEquals(9, event.getUsage().getOutputTokens());
                })
                .verifyComplete();
    }

    @Test
    void streamChat_inputTokensAppearInMessageDelta_keepsUsageComplete() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.TEXT_EVENT_STREAM_VALUE, """
                    data: {"type":"message_start","message":{"id":"msg_s2","type":"message","role":"assistant","model":"claude-sonnet-4-20250514","usage":{}}}

                    data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hello"}}

                    data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"input_tokens":23,"output_tokens":7}}

                    data: {"type":"message_stop"}

                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.streamChat(buildBasicRequest(true)))
                .assertNext(event -> {
                    // message_start 事件产生 usage_only 事件（此时 usage 为空，input_tokens 在 message_delta 中延迟出现）
                    assertEquals(UnifiedStreamEvent.TYPE_USAGE_ONLY, event.getType());
                })
                .assertNext(event -> {
                    assertEquals("text_delta", event.getType());
                    assertEquals("hello", event.getTextDelta());
                })
                .assertNext(event -> {
                    assertEquals("done", event.getType());
                    assertNotNull(event.getUsage());
                    assertEquals(23, event.getUsage().getInputTokens());
                    assertEquals(7, event.getUsage().getOutputTokens());
                    assertEquals(30, event.getUsage().getTotalTokens());
                })
                .verifyComplete();
    }

    @Test
    void streamChat_withCachedInputTokens_parsesCacheReadInputTokens() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.TEXT_EVENT_STREAM_VALUE, """
                    data: {"type":"message_start","message":{"id":"msg_cache","type":"message","role":"assistant","model":"claude-3-5-sonnet-20241022","usage":{"input_tokens":100,"cache_read_input_tokens":50}}}

                    data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"cached"}}

                    data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":10}}

                    data: {"type":"message_stop"}

                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.streamChat(buildBasicRequest(true)))
                .assertNext(event -> {
                    // message_start 携带 input_tokens 和 cache_read_input_tokens
                    assertEquals(UnifiedStreamEvent.TYPE_USAGE_ONLY, event.getType());
                    assertNotNull(event.getUsage());
                    // 归一化后 inputTokens 包含缓存部分（100 + 50）
                    assertEquals(150, event.getUsage().getInputTokens());
                    assertEquals(100, event.getUsage().getRawInputTokens());
                    assertEquals(50, event.getUsage().getCachedInputTokens());
                })
                .assertNext(event -> {
                    assertEquals("text_delta", event.getType());
                    assertEquals("cached", event.getTextDelta());
                })
                .assertNext(event -> {
                    assertEquals("done", event.getType());
                    assertNotNull(event.getUsage());
                    assertEquals(150, event.getUsage().getInputTokens());
                    assertEquals(100, event.getUsage().getRawInputTokens());
                    assertEquals(10, event.getUsage().getOutputTokens());
                    assertEquals(50, event.getUsage().getCachedInputTokens());
                })
                .verifyComplete();
    }

    @Test
    void streamChat_withCacheCreationInputTokens_parsesBothCacheFields() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.TEXT_EVENT_STREAM_VALUE, """
                    data: {"type":"message_start","message":{"id":"msg_cc","type":"message","role":"assistant","model":"claude-3-5-sonnet-20241022","usage":{"input_tokens":100,"cache_read_input_tokens":50,"cache_creation_input_tokens":30}}}

                    data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hi"}}

                    data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}

                    data: {"type":"message_stop"}

                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.streamChat(buildBasicRequest(true)))
                .assertNext(event -> {
                    // message_start 携带 input_tokens、cache_read_input_tokens 和 cache_creation_input_tokens
                    assertEquals(UnifiedStreamEvent.TYPE_USAGE_ONLY, event.getType());
                    assertNotNull(event.getUsage());
                    // 归一化后 inputTokens 包含缓存部分（100 + 50 + 30）
                    assertEquals(180, event.getUsage().getInputTokens());
                    assertEquals(100, event.getUsage().getRawInputTokens());
                    assertEquals(50, event.getUsage().getCachedInputTokens());
                    assertEquals(30, event.getUsage().getCacheCreationInputTokens());
                })
                .assertNext(event -> {
                    assertEquals("text_delta", event.getType());
                    assertEquals("hi", event.getTextDelta());
                })
                .assertNext(event -> {
                    assertEquals("done", event.getType());
                    assertNotNull(event.getUsage());
                    assertEquals(180, event.getUsage().getInputTokens());
                    assertEquals(100, event.getUsage().getRawInputTokens());
                    assertEquals(5, event.getUsage().getOutputTokens());
                    assertEquals(50, event.getUsage().getCachedInputTokens());
                    assertEquals(30, event.getUsage().getCacheCreationInputTokens());
                })
                .verifyComplete();
    }


    @Test
    void streamChat_toolUse_parsesToolCallLifecycle() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.TEXT_EVENT_STREAM_VALUE, """
                    data: {"type":"message_start","message":{"id":"msg_st","type":"message","role":"assistant","model":"claude-3-5-sonnet-20241022","usage":{"input_tokens":19}}}

                    data: {"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_s1","name":"get_weather","input":{}}}

                    data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\\"city\\":\\"Shang"}}

                    data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"hai\\"}"}}

                    data: {"type":"content_block_stop","index":1}

                    data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":11}}

                    data: {"type":"message_stop"}

                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.streamChat(buildBasicRequest(true)))
                .assertNext(event -> {
                    // message_start 事件产生 usage_only 事件，携带初始 input_tokens
                    assertEquals(UnifiedStreamEvent.TYPE_USAGE_ONLY, event.getType());
                    assertEquals(19, event.getUsage().getInputTokens());
                })
                .assertNext(event -> {
                    assertEquals("tool_call", event.getType());
                    assertEquals("toolu_s1", event.getToolCallId());
                    assertEquals("get_weather", event.getToolName());
                })
                .assertNext(event -> {
                    assertEquals("tool_call_delta", event.getType());
                    assertEquals("toolu_s1", event.getToolCallId());
                    assertTrue(event.getArgumentsDelta().contains("Shang"));
                })
                .assertNext(event -> {
                    assertEquals("tool_call_delta", event.getType());
                    assertEquals("toolu_s1", event.getToolCallId());
                    assertTrue(event.getArgumentsDelta().contains("hai"));
                })
                .assertNext(event -> {
                    assertEquals("done", event.getType());
                    assertEquals("tool_calls", event.getFinishReason());
                })
                .verifyComplete();
    }

    // ==================== 4b. 流式 server_tool_use 透传 ====================

    @Test
    void streamChat_serverToolUse_emitsContentBlockEvent() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.TEXT_EVENT_STREAM_VALUE, """
                    data: {"type":"message_start","message":{"id":"msg_stu_s","type":"message","role":"assistant","model":"claude-3-5-sonnet-20241022","usage":{"input_tokens":15}}}

                    data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                    data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"正在搜索"}}

                    data: {"type":"content_block_stop","index":0}

                    data: {"type":"content_block_start","index":1,"content_block":{"type":"server_tool_use","tool_type":"web_search","tool_use_id":"srvu_001"}}

                    data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\\"query\\":\\"test\\"}"}}

                    data: {"type":"content_block_stop","index":1}

                    data: {"type":"content_block_start","index":2,"content_block":{"type":"web_search_tool_result","tool_use_id":"srvu_001","content":[{"type":"text","text":""}]}}

                    data: {"type":"content_block_delta","index":2,"delta":{"type":"text_delta","text":"搜索结果"}}

                    data: {"type":"content_block_stop","index":2}

                    data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":20}}

                    data: {"type":"message_stop"}

                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.streamChat(buildBasicRequest(true)))
                .assertNext(event -> assertEquals(UnifiedStreamEvent.TYPE_USAGE_ONLY, event.getType()))
                .assertNext(event -> assertEquals("text_delta", event.getType()))
                // server_tool_use content_block_stop 触发 content_block 事件
                .assertNext(event -> {
                    assertEquals(UnifiedStreamEvent.TYPE_CONTENT_BLOCK, event.getType());
                    assertNotNull(event.getContentBlock());
                    assertEquals("server_tool_use", event.getContentBlock().get("type"));
                    assertEquals("web_search", event.getContentBlock().get("tool_type"));
                    // 累积的 input_json_delta 应被合并
                    assertEquals("{\"query\":\"test\"}", event.getContentBlock().get("input"));
                })
                // web_search_tool_result content_block_stop 触发 content_block 事件
                .assertNext(event -> {
                    assertEquals(UnifiedStreamEvent.TYPE_CONTENT_BLOCK, event.getType());
                    assertNotNull(event.getContentBlock());
                    assertEquals("web_search_tool_result", event.getContentBlock().get("type"));
                })
                .assertNext(event -> assertEquals("done", event.getType()))
                .verifyComplete();
    }

    // ==================== 5. 错误响应处理 ====================

    @Test
    void chat_rateLimited_throwsProviderRateLimit() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 429, MediaType.APPLICATION_JSON_VALUE, """
                    {"type":"error","error":{"type":"rate_limit_error","message":"too many requests"}}
                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.chat(buildBasicRequest(false)))
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof GatewayException);
                    GatewayException ex = (GatewayException) error;
                    assertEquals(ErrorCode.PROVIDER_RATE_LIMIT, ex.getErrorCode());
                    assertTrue(ex.getMessage().contains("too many requests"));
                })
                .verify();
    }

    @Test
    void streamChat_errorEvent_throwsProviderError() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.TEXT_EVENT_STREAM_VALUE, """
                    data: {"type":"error","error":{"type":"invalid_request_error","message":"stream denied"}}

                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.streamChat(buildBasicRequest(true)))
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof GatewayException);
                    GatewayException ex = (GatewayException) error;
                    assertEquals(ErrorCode.PROVIDER_ERROR, ex.getErrorCode());
                })
                .verify();
    }

    // ==================== 6. stop_reason 映射 ====================

    @Test
    void chat_stopReasonMappings_mapsCorrectly() {
        verifyStopReason("end_turn", "stop");
        // 需要重启 server，重新创建
    }

    @Test
    void chat_stopReasonMaxTokens_mapsToLength() {
        verifyStopReason("max_tokens", "length");
    }

    @Test
    void chat_stopReasonToolUse_mapsToToolCalls() {
        verifyStopReason("tool_use", "tool_calls");
    }

    private void verifyStopReason(String anthropicReason, String expected) {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "id": "msg_stop",
                      "type": "message",
                      "role": "assistant",
                      "model": "claude-3-5-sonnet-20241022",
                      "content": [{"type":"text","text":"ok"}],
                      "stop_reason": "%s",
                      "usage": {"input_tokens": 5, "output_tokens": 2}
                    }
                    """.formatted(anthropicReason));
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.chat(buildBasicRequest(false)))
                .assertNext(response -> assertEquals(expected, response.getFinishReason()))
                .verifyComplete();
    }

    // ==================== 7. 消息构建 ====================

    @Test
    void chat_requestBody_includesThinkingConfig() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "id": "msg_thinking",
                      "type": "message",
                      "role": "assistant",
                      "model": "claude-3-5-sonnet-20241022",
                      "content": [{"type":"text","text":"ok"}],
                      "stop_reason": "end_turn",
                      "usage": {"input_tokens": 9, "output_tokens": 1}
                    }
                    """);
        });
        providerClient = newProviderClient(5);

        UnifiedRequest request = buildBasicRequest(false);
        request.getGenerationConfig().setThinkingEnabled(true);
        request.getGenerationConfig().setThinkingBudgetTokens(4096);

        StepVerifier.create(providerClient.chat(request))
                .assertNext(response -> assertEquals("stop", response.getFinishReason()))
                .verifyComplete();

        JsonNode body = objectMapper.readTree(requestBody.get());
        assertEquals("enabled", body.get("thinking").get("type").asText());
        assertEquals(4096, body.get("thinking").get("budget_tokens").asInt());
    }

    @Test
    void chat_requestBody_mapsRolesAndMergesConsecutiveToolResults() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "id": "msg_merged",
                      "type": "message",
                      "role": "assistant",
                      "model": "claude-3-5-sonnet-20241022",
                      "content": [{"type":"text","text":"ok"}],
                      "stop_reason": "end_turn",
                      "usage": {"input_tokens": 10, "output_tokens": 2}
                    }
                    """);
        });
        providerClient = newProviderClient(5);

        UnifiedRequest request = buildRequestWithToolHistory(false);

        StepVerifier.create(providerClient.chat(request))
                .assertNext(response -> assertEquals("stop", response.getFinishReason()))
                .verifyComplete();

        JsonNode body = objectMapper.readTree(requestBody.get());
        assertEquals("你是一个助手", body.get("system").asText());

        JsonNode messages = body.get("messages");
        assertEquals(3, messages.size());
        assertEquals("user", messages.get(0).get("role").asText());
        assertEquals("请帮我查询天气", messages.get(0).get("content").asText());
        assertEquals("assistant", messages.get(1).get("role").asText());
        assertTrue(messages.get(1).get("content").isArray());
        // content[0]=text, content[1..2]=tool_use：非简化兼容模式不再注入无签名的 thinking 占位块
        assertEquals(3, messages.get(1).get("content").size());
        assertEquals("text", messages.get(1).get("content").get(0).get("type").asText());
        assertEquals("tool_use", messages.get(1).get("content").get(1).get("type").asText());
        assertEquals("tool_use", messages.get(1).get("content").get(2).get("type").asText());
        assertEquals("user", messages.get(2).get("role").asText());
        assertEquals(3, messages.get(2).get("content").size());
        assertEquals("tool_result", messages.get(2).get("content").get(0).get("type").asText());
        assertEquals("tool_result", messages.get(2).get("content").get(1).get("type").asText());
        assertEquals("call_2", messages.at("/2/content/1/tool_use_id").asText());
        assertTrue(messages.at("/2/content/1/is_error").asBoolean());
        assertEquals("YQ==", messages.at("/2/content/1/content/1/source/data").asText());
        assertEquals("continue", messages.at("/2/content/2/text").asText());
    }

    // ==================== 8. 跨协议兼容：thinking 块注入 ====================

    @Test
    void chat_requestBody_openAiFormatWithoutThinking_doesNotInjectUnsignedThinkingAndCompletesPairing() throws Exception {
        // 模拟 OpenAI 格式请求：assistant 消息只有 text + tool_calls，无 thinking 块。
        // 官方 Anthropic 会拒绝无签名的 thinking 块，因此不再注入占位块；
        // 未回传结果的 tool_use 由配对修复补一条 is_error 的占位 tool_result
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "id": "msg_compat",
                      "type": "message",
                      "role": "assistant",
                      "model": "deepseek-chat",
                      "content": [{"type":"text","text":"ok"}],
                      "stop_reason": "end_turn",
                      "usage": {"input_tokens": 10, "output_tokens": 2}
                    }
                    """);
        });
        providerClient = newProviderClient(5);

        // 构造 OpenAI 格式的 assistant 消息（无 thinking 部分）
        UnifiedPart textPart = new UnifiedPart();
        textPart.setType("text");
        textPart.setText("帮你查询");

        UnifiedToolCall toolCall = new UnifiedToolCall();
        toolCall.setId("call_openai_1");
        toolCall.setType("function");
        toolCall.setToolName("search");
        toolCall.setArgumentsJson("{\"query\":\"weather\"}");

        UnifiedMessage assistantMsg = new UnifiedMessage();
        assistantMsg.setRole("assistant");
        assistantMsg.setParts(List.of(textPart));
        assistantMsg.setToolCalls(List.of(toolCall));

        UnifiedRequest request = buildCompatTestRequest("deepseek-chat", assistantMsg, "查询天气");

        StepVerifier.create(providerClient.chat(request))
                .assertNext(response -> assertEquals("stop", response.getFinishReason()))
                .verifyComplete();

        JsonNode body = objectMapper.readTree(requestBody.get());
        JsonNode messages = body.get("messages");
        // messages[0]=user, messages[1]=assistant, messages[2]=user（补占位 tool_result）
        assertEquals(3, messages.size());
        JsonNode assistantContent = messages.get(1).get("content");
        assertTrue(assistantContent.isArray());
        // content[0]=text, content[1]=tool_use — 无 thinking 占位块
        assertEquals(2, assistantContent.size());
        assertEquals("text", assistantContent.get(0).get("type").asText());
        assertEquals("tool_use", assistantContent.get(1).get("type").asText());
        assertEquals("call_openai_1", assistantContent.get(1).get("id").asText());
        JsonNode completed = messages.get(2).get("content");
        assertEquals("tool_result", completed.get(0).get("type").asText());
        assertEquals("call_openai_1", completed.get(0).get("tool_use_id").asText());
        assertTrue(completed.get(0).get("is_error").asBoolean());
    }

    @Test
    void chat_requestBody_simplifiedCompatMode_injectsThinkingBeforeToolUse() throws Exception {
        // 简化兼容模式（第三方 Anthropic 兼容 API，如 DeepSeek/MiMo）要求 tool_use 所在消息包含 thinking 块，
        // 仅在该模式下注入占位块
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "id": "msg_compat_simplified",
                      "type": "message",
                      "role": "assistant",
                      "model": "deepseek-chat",
                      "content": [{"type":"text","text":"ok"}],
                      "stop_reason": "end_turn",
                      "usage": {"input_tokens": 10, "output_tokens": 2}
                    }
                    """);
        });
        providerClient = newProviderClient(5);

        UnifiedToolCall toolCall = new UnifiedToolCall();
        toolCall.setId("call_simplified");
        toolCall.setType("function");
        toolCall.setToolName("search");
        toolCall.setArgumentsJson("{}");

        UnifiedMessage assistantMsg = new UnifiedMessage();
        assistantMsg.setRole("assistant");
        assistantMsg.setParts(null);
        assistantMsg.setToolCalls(List.of(toolCall));

        UnifiedRequest request = buildCompatTestRequest("deepseek-chat", assistantMsg, "查一下");
        request.setInternalContext(new java.util.HashMap<>(Map.of(
                com.code.aigateway.provider.AbstractProviderClient.META_THINKING_COMPAT_MODE, "simplified")));

        StepVerifier.create(providerClient.chat(request))
                .assertNext(response -> assertEquals("stop", response.getFinishReason()))
                .verifyComplete();

        JsonNode messages = objectMapper.readTree(requestBody.get()).get("messages");
        JsonNode assistantContent = messages.get(1).get("content");
        // content[0]=thinking(兼容注入), content[1]=tool_use
        assertEquals(2, assistantContent.size());
        assertEquals("thinking", assistantContent.get(0).get("type").asText());
        assertEquals("tool_use", assistantContent.get(1).get("type").asText());
    }

    @Test
    void chat_requestBody_withExistingThinking_doesNotInjectDuplicate() throws Exception {
        // Anthropic 格式请求已包含 thinking 块时，不应重复注入
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "id": "msg_no_dup",
                      "type": "message",
                      "role": "assistant",
                      "model": "claude-3-5-sonnet-20241022",
                      "content": [{"type":"text","text":"ok"}],
                      "stop_reason": "end_turn",
                      "usage": {"input_tokens": 10, "output_tokens": 2}
                    }
                    """);
        });
        providerClient = newProviderClient(5);

        UnifiedPart textPart = new UnifiedPart();
        textPart.setType("text");
        textPart.setText("思考中");

        UnifiedPart thinkingPart = new UnifiedPart();
        thinkingPart.setType("thinking");
        thinkingPart.setText("用户需要天气信息");

        UnifiedToolCall toolCall = new UnifiedToolCall();
        toolCall.setId("call_1");
        toolCall.setType("function");
        toolCall.setToolName("get_weather");
        toolCall.setArgumentsJson("{\"city\":\"Beijing\"}");

        UnifiedMessage assistantMsg = new UnifiedMessage();
        assistantMsg.setRole("assistant");
        assistantMsg.setParts(List.of(thinkingPart, textPart));
        assistantMsg.setToolCalls(List.of(toolCall));

        UnifiedRequest request = buildCompatTestRequest("claude-3-5-sonnet-20241022", assistantMsg, "查天气");

        StepVerifier.create(providerClient.chat(request))
                .assertNext(response -> assertEquals("stop", response.getFinishReason()))
                .verifyComplete();

        JsonNode body = objectMapper.readTree(requestBody.get());
        JsonNode messages = body.get("messages");
        // messages[0]=user, messages[1]=assistant, messages[2]=user（补占位 tool_result）
        assertEquals(3, messages.size());
        JsonNode assistantContent = messages.get(1).get("content");
        // content[0]=thinking(原始), content[1]=text, content[2]=tool_use — 无重复注入
        assertEquals(3, assistantContent.size());
        assertEquals("thinking", assistantContent.get(0).get("type").asText());
        assertEquals("用户需要天气信息", assistantContent.get(0).get("thinking").asText());
        assertEquals("text", assistantContent.get(1).get("type").asText());
        assertEquals("tool_use", assistantContent.get(2).get("type").asText());
    }

    @Test
    void chat_requestBody_noPartsWithToolCalls_keepsToolUseWithoutInjection() throws Exception {
        // OpenAI 格式：assistant 消息只有 tool_calls 无 parts
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "id": "msg_no_parts",
                      "type": "message",
                      "role": "assistant",
                      "model": "deepseek-chat",
                      "content": [{"type":"text","text":"ok"}],
                      "stop_reason": "end_turn",
                      "usage": {"input_tokens": 5, "output_tokens": 1}
                    }
                    """);
        });
        providerClient = newProviderClient(5);

        UnifiedToolCall toolCall = new UnifiedToolCall();
        toolCall.setId("call_no_parts");
        toolCall.setType("function");
        toolCall.setToolName("search");
        toolCall.setArgumentsJson("{\"q\":\"test\"}");

        UnifiedMessage assistantMsg = new UnifiedMessage();
        assistantMsg.setRole("assistant");
        assistantMsg.setParts(null);
        assistantMsg.setToolCalls(List.of(toolCall));

        UnifiedRequest request = buildCompatTestRequest("deepseek-chat", assistantMsg, "查一下");

        StepVerifier.create(providerClient.chat(request))
                .assertNext(response -> assertEquals("stop", response.getFinishReason()))
                .verifyComplete();

        JsonNode body = objectMapper.readTree(requestBody.get());
        JsonNode assistantContent = body.get("messages").get(1).get("content");
        // content[0]=tool_use — 无 text 块，也不注入无签名的 thinking 占位块
        assertEquals(1, assistantContent.size());
        assertEquals("tool_use", assistantContent.get(0).get("type").asText());
        assertEquals("call_no_parts", assistantContent.get(0).get("id").asText());
    }

    // ==================== 8b. effort 位置 / tool_choice=none / 孤儿 tool_result ====================

    @Test
    void chat_requestBody_effortGoesToTopLevelOutputConfig() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {"id":"msg_effort","type":"message","role":"assistant","model":"claude-sonnet-4-6",
                     "content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn",
                     "usage":{"input_tokens":1,"output_tokens":1}}
                    """);
        });
        providerClient = newProviderClient(5);

        UnifiedRequest request = buildBasicRequest(false);
        request.getGenerationConfig().setReasoningEffort("high");

        StepVerifier.create(providerClient.chat(request))
                .assertNext(response -> assertEquals("stop", response.getFinishReason()))
                .verifyComplete();

        JsonNode body = objectMapper.readTree(requestBody.get());
        // effort 是请求顶层 output_config 的字段，不属于 thinking 对象
        assertEquals("high", body.at("/output_config/effort").asText());
        assertEquals("adaptive", body.at("/thinking/type").asText());
        assertTrue(!body.get("thinking").has("output_config"));
    }

    @Test
    void chat_requestBody_toolChoiceNoneOmitsTools() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {"id":"msg_none","type":"message","role":"assistant","model":"claude-sonnet-4-6",
                     "content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn",
                     "usage":{"input_tokens":1,"output_tokens":1}}
                    """);
        });
        providerClient = newProviderClient(5);

        UnifiedRequest request = buildRequestWithTools(false);
        request.getToolChoice().setType("none");
        request.getToolChoice().setToolName(null);

        StepVerifier.create(providerClient.chat(request))
                .assertNext(response -> assertEquals("stop", response.getFinishReason()))
                .verifyComplete();

        JsonNode body = objectMapper.readTree(requestBody.get());
        assertTrue(!body.has("tools"), "tool_choice=none 时不应声明工具");
        assertTrue(!body.has("tool_choice"));
    }

    @Test
    void chat_requestBody_dropsOrphanToolResult() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {"id":"msg_orphan","type":"message","role":"assistant","model":"claude-sonnet-4-6",
                     "content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn",
                     "usage":{"input_tokens":1,"output_tokens":1}}
                    """);
        });
        providerClient = newProviderClient(5);

        UnifiedToolCall call = new UnifiedToolCall();
        call.setId("call_a");
        call.setType("function");
        call.setToolName("lookup");
        call.setArgumentsJson("{}");

        UnifiedMessage assistantMsg = new UnifiedMessage();
        assistantMsg.setRole("assistant");
        assistantMsg.setParts(List.of());
        assistantMsg.setToolCalls(List.of(call));

        UnifiedMessage orphan = new UnifiedMessage();
        orphan.setRole("tool");
        orphan.setToolCallId("call_unknown");
        orphan.setParts(List.of(textPart("stale")));

        UnifiedRequest request = buildCompatTestRequest("claude-sonnet-4-6", assistantMsg, "查一下");
        request.setMessages(List.of(request.getMessages().getFirst(), assistantMsg, orphan));

        StepVerifier.create(providerClient.chat(request))
                .assertNext(response -> assertEquals("stop", response.getFinishReason()))
                .verifyComplete();

        JsonNode messages = objectMapper.readTree(requestBody.get()).get("messages");
        // user, assistant, 为 call_a 补的占位 tool_result；孤儿结果被丢弃
        assertEquals(3, messages.size());
        JsonNode results = messages.get(2).get("content");
        assertEquals(1, results.size());
        assertEquals("call_a", results.get(0).get("tool_use_id").asText());
        assertTrue(results.get(0).get("is_error").asBoolean());
    }

    // ==================== 9. 工具定义构建 ====================

    @Test
    void chat_requestBody_usesInputSchema() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "id": "msg_tools",
                      "type": "message",
                      "role": "assistant",
                      "model": "claude-3-5-sonnet-20241022",
                      "content": [{"type":"text","text":"ok"}],
                      "stop_reason": "end_turn",
                      "usage": {"input_tokens": 9, "output_tokens": 1}
                    }
                    """);
        });
        providerClient = newProviderClient(5);

        UnifiedRequest request = buildRequestWithTools(false);

        StepVerifier.create(providerClient.chat(request))
                .assertNext(response -> assertEquals("stop", response.getFinishReason()))
                .verifyComplete();

        JsonNode body = objectMapper.readTree(requestBody.get());

        // 工具定义使用 input_schema 而非 parameters
        JsonNode tools = body.get("tools");
        assertNotNull(tools);
        assertEquals(1, tools.size());
        assertTrue(tools.get(0).has("input_schema"));
        assertFalse(tools.get(0).has("parameters"));

        // tool_choice 映射为 {"type":"tool","name":"get_weather"}
        JsonNode toolChoice = body.get("tool_choice");
        assertNotNull(toolChoice);
        assertEquals("tool", toolChoice.get("type").asText());
        assertEquals("get_weather", toolChoice.get("name").asText());
    }

    // ==================== 10. providerType ====================

    @Test
    void getProviderType_returnsAnthropic() {
        // 不需要启动 server，直接构造 client
        GatewayProperties props = new GatewayProperties();
        AnthropicProviderClient client = new AnthropicProviderClient(
                new ReactorClientHttpConnector(), objectMapper, props, ProviderTestUtil.noopCircuitBreakerManager(), new ReasoningSemanticMapper());
        assertEquals(ProviderType.ANTHROPIC, client.getProviderType());
    }

    // ==================== 辅助方法 ====================

    @Test
    void replaysServerToolBlocksAndEmitsWebSearchToolForResponsesHistory() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, "application/json", """
                    {"id":"m","model":"claude","content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn"}
                    """);
        });
        providerClient = newProviderClient(5);

        UnifiedRequest request = buildBasicRequest(false);
        UnifiedTool webSearch = new UnifiedTool();
        webSearch.setType("web_search");
        webSearch.setToolCategory("server_web_search");
        request.setTools(new java.util.ArrayList<>(List.of(webSearch)));

        UnifiedPart serverToolUse = new UnifiedPart();
        serverToolUse.setType(UnifiedPart.TYPE_SERVER_TOOL_USE);
        Map<String, Object> useBlock = new java.util.LinkedHashMap<>();
        useBlock.put("type", "server_tool_use");
        useBlock.put("id", "srvtoolu_1");
        useBlock.put("name", "web_search");
        useBlock.put("input", Map.of("query", "weather"));
        serverToolUse.setAttributes(useBlock);
        UnifiedPart searchResult = new UnifiedPart();
        searchResult.setType(UnifiedPart.TYPE_WEB_SEARCH_TOOL_RESULT);
        Map<String, Object> resultBlock = new java.util.LinkedHashMap<>();
        resultBlock.put("type", "web_search_tool_result");
        resultBlock.put("tool_use_id", "srvtoolu_1");
        resultBlock.put("content", List.of());
        searchResult.setAttributes(resultBlock);
        UnifiedPart text = new UnifiedPart();
        text.setType("text");
        text.setText("It is sunny");

        UnifiedMessage assistant = new UnifiedMessage();
        assistant.setRole("assistant");
        assistant.setParts(List.of(text, serverToolUse, searchResult));
        UnifiedMessage user = new UnifiedMessage();
        user.setRole("user");
        UnifiedPart hi = new UnifiedPart();
        hi.setType("text");
        hi.setText("hi");
        user.setParts(List.of(hi));
        request.setMessages(List.of(user, assistant, user));

        providerClient.chat(request).block(Duration.ofSeconds(5));

        var body = objectMapper.readTree(requestBody.get());
        assertEquals("web_search_20250305", body.path("tools").get(0).path("type").asText());
        var content = body.path("messages").get(1).path("content");
        // 顺序：server_tool_use → web_search_tool_result 紧邻，然后才是文本
        assertEquals("server_tool_use", content.get(0).path("type").asText());
        assertEquals("weather", content.get(0).path("input").path("query").asText());
        assertEquals("web_search_tool_result", content.get(1).path("type").asText());
        assertEquals("srvtoolu_1", content.get(1).path("tool_use_id").asText());
        assertEquals("It is sunny", content.get(2).path("text").asText());
    }

    private AnthropicProviderClient newProviderClient(int timeoutSeconds) {
        GatewayProperties props = new GatewayProperties();
        GatewayProperties.ProviderProperties providerProps = new GatewayProperties.ProviderProperties();
        providerProps.setEnabled(true);
        providerProps.setBaseUrl("http://127.0.0.1:" + httpServer.getAddress().getPort());
        providerProps.setApiKey("test-anthropic-key");
        providerProps.setTimeoutSeconds(timeoutSeconds);
        props.setProviders(Map.of("anthropic", providerProps));
        return new AnthropicProviderClient(
                new ReactorClientHttpConnector(), objectMapper, props, ProviderTestUtil.noopCircuitBreakerManager(), new ReasoningSemanticMapper());
    }

    private UnifiedRequest buildBasicRequest(boolean stream) {
        UnifiedPart userPart = new UnifiedPart();
        userPart.setType("text");
        userPart.setText("你好，帮我总结一下");

        UnifiedMessage userMessage = new UnifiedMessage();
        userMessage.setRole("user");
        userMessage.setParts(List.of(userPart));

        UnifiedGenerationConfig genConfig = new UnifiedGenerationConfig();
        genConfig.setTemperature(0.3);
        genConfig.setTopP(0.8);
        genConfig.setMaxOutputTokens(256);

        UnifiedRequest request = new UnifiedRequest();
        request.setProvider("anthropic");
        request.setModel("claude-3-5-sonnet-20241022");
        request.setSystemPrompt("你是一个严谨的助手");
        request.setMessages(List.of(userMessage));
        request.setGenerationConfig(genConfig);
        request.setStream(stream);

        UnifiedRequest.ProviderExecutionContext ctx = new UnifiedRequest.ProviderExecutionContext();
        ctx.setProviderName("anthropic");
        ctx.setProviderBaseUrl("http://127.0.0.1:" + httpServer.getAddress().getPort());
        request.setExecutionContext(ctx);
        return request;
    }

    private UnifiedRequest buildRequestWithToolHistory(boolean stream) {
        UnifiedPart userPart = new UnifiedPart();
        userPart.setType("text");
        userPart.setText("请帮我查询天气");

        UnifiedMessage userMsg = new UnifiedMessage();
        userMsg.setRole("user");
        userMsg.setParts(List.of(userPart));

        UnifiedPart assistantPart = new UnifiedPart();
        assistantPart.setType("text");
        assistantPart.setText("先帮你查询");

        UnifiedToolCall toolCall = new UnifiedToolCall();
        toolCall.setId("call_1");
        toolCall.setType("function");
        toolCall.setToolName("get_weather");
        toolCall.setArgumentsJson("{\"city\":\"Shanghai\"}");

        UnifiedToolCall secondCall = new UnifiedToolCall();
        secondCall.setId("call_2");
        secondCall.setType("function");
        secondCall.setToolName("get_weather");
        secondCall.setArgumentsJson("{\"city\":\"Beijing\"}");

        UnifiedMessage assistantMsg = new UnifiedMessage();
        assistantMsg.setRole("assistant");
        assistantMsg.setParts(List.of(assistantPart));
        assistantMsg.setToolCalls(List.of(toolCall, secondCall));

        UnifiedMessage toolResult1 = new UnifiedMessage();
        toolResult1.setRole("tool");
        toolResult1.setToolCallId("call_1");
        toolResult1.setParts(List.of(textPart("晴天")));

        UnifiedMessage toolResult2 = new UnifiedMessage();
        toolResult2.setRole("tool");
        toolResult2.setToolCallId("call_2");
        toolResult2.setToolResultError(true);
        UnifiedPart image = new UnifiedPart();
        image.setType("image");
        image.setMimeType("image/png");
        image.setBase64Data("YQ==");
        toolResult2.setParts(List.of(textPart("partial"), image));

        UnifiedMessage followUp = new UnifiedMessage();
        followUp.setRole("user");
        followUp.setParts(List.of(textPart("continue")));

        UnifiedRequest request = new UnifiedRequest();
        request.setProvider("anthropic");
        request.setModel("claude-3-5-sonnet-20241022");
        request.setSystemPrompt("你是一个助手");
        request.setMessages(List.of(userMsg, assistantMsg, toolResult1, toolResult2, followUp));
        request.setStream(stream);

        UnifiedRequest.ProviderExecutionContext ctx = new UnifiedRequest.ProviderExecutionContext();
        ctx.setProviderName("anthropic");
        ctx.setProviderBaseUrl("http://127.0.0.1:" + httpServer.getAddress().getPort());
        request.setExecutionContext(ctx);
        return request;
    }

    private UnifiedRequest buildRequestWithTools(boolean stream) {
        UnifiedTool tool = new UnifiedTool();
        tool.setName("get_weather");
        tool.setDescription("获取天气");
        tool.setInputSchema(Map.of(
                "type", "object",
                "properties", Map.of("city", Map.of("type", "string")),
                "required", List.of("city")
        ));

        UnifiedToolChoice choice = new UnifiedToolChoice();
        choice.setType("specific");
        choice.setToolName("get_weather");

        UnifiedRequest request = buildBasicRequest(stream);
        request.setTools(List.of(tool));
        request.setToolChoice(choice);
        return request;
    }

    /**
     * 构建跨协议兼容测试请求（公共辅助方法，消除重复代码）
     *
     * @param model        模型名称
     * @param assistantMsg assistant 消息（含/不含 thinking 块）
     * @param userText     user 消息文本
     */
    private UnifiedRequest buildCompatTestRequest(String model, UnifiedMessage assistantMsg, String userText) {
        UnifiedMessage userMsg = new UnifiedMessage();
        userMsg.setRole("user");
        userMsg.setParts(List.of(textPart(userText)));

        UnifiedRequest request = new UnifiedRequest();
        request.setProvider("anthropic");
        request.setModel(model);
        request.setMessages(List.of(userMsg, assistantMsg));
        request.setStream(false);

        UnifiedGenerationConfig genConfig = new UnifiedGenerationConfig();
        request.setGenerationConfig(genConfig);

        UnifiedRequest.ProviderExecutionContext ctx = new UnifiedRequest.ProviderExecutionContext();
        ctx.setProviderName("anthropic");
        ctx.setProviderBaseUrl("http://127.0.0.1:" + httpServer.getAddress().getPort());
        request.setExecutionContext(ctx);
        return request;
    }

    private UnifiedPart textPart(String text) {
        UnifiedPart part = new UnifiedPart();
        part.setType("text");
        part.setText(text);
        return part;
    }

    private void startServer(ThrowingHandler handler) {
        try {
            httpServer = HttpServer.create(new InetSocketAddress(0), 0);
            httpServer.createContext("/v1/messages", exchange -> {
                try {
                    handler.handle(exchange);
                } finally {
                    exchange.close();
                }
            });
            httpServer.setExecutor(Executors.newCachedThreadPool());
            httpServer.start();
        } catch (IOException e) {
            throw new IllegalStateException("failed to start test server", e);
        }
    }

    private void captureRequest(HttpExchange exchange) throws IOException {
        requestPath.set(exchange.getRequestURI().getPath());
        apiKeyHeader.set(exchange.getRequestHeaders().getFirst("x-api-key"));
        anthropicVersionHeader.set(exchange.getRequestHeaders().getFirst("anthropic-version"));
        requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    private void writeResponse(HttpExchange exchange, int statusCode, String contentType, String body) {
        try {
            byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, contentType);
            exchange.sendResponseHeaders(statusCode, bodyBytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bodyBytes);
                os.flush();
            }
        } catch (IOException e) {
            throw new IllegalStateException("failed to write response", e);
        }
    }

    @FunctionalInterface
    private interface ThrowingHandler {
        void handle(HttpExchange exchange) throws IOException;
    }
}
