package com.code.aigateway.provider.openai;

import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.sdk.model.UnifiedGenerationConfig;
import com.code.aigateway.sdk.model.UnifiedMessage;
import com.code.aigateway.sdk.model.UnifiedPart;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedResponse;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.code.aigateway.sdk.model.UnifiedToolCall;
import com.code.aigateway.core.capability.ReasoningSemanticMapper;

import com.code.aigateway.provider.util.ProviderTestUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenAiProviderClientTest {

    @Test
    void resolvesIdOnlyDeltaAndRejectsConflictWithAnotherIndex() {
        startServer(exchange -> writeResponse(exchange, 200, MediaType.TEXT_EVENT_STREAM_VALUE, """
                data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"first"}},{"index":1,"id":"b","function":{"name":"second"}}]}}]}

                data: {"choices":[{"index":0,"delta":{"tool_calls":[{"id":"b","function":{"arguments":"{}"}}]}}]}

                data: {"choices":[{"index":0,"delta":{"tool_calls":[{"id":"b","index":0,"function":{"arguments":"{}"}}]}}]}

                """));
        providerClient = newProviderClient(5);
        StepVerifier.create(providerClient.streamChat(buildRequest(true)))
                .expectNextCount(2)
                .assertNext(event -> assertEquals(1, event.getOutputIndex()))
                .expectErrorMatches(error -> error.getMessage().contains("conflicting tool call identity"))
                .verify();
    }

    @Test
    void stream_emptyContentDeltasDuringReasoningAreIgnored() {
        // DeepSeek 经中转：思考阶段每个 chunk 同时携带 reasoning_content 与 content:""
        startServer(exchange -> writeResponse(exchange, 200, MediaType.TEXT_EVENT_STREAM_VALUE, """
                data: {"choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"","content":""}}]}

                data: {"choices":[{"index":0,"delta":{"reasoning_content":"我们需要回答。","content":""}}]}

                data: {"choices":[{"index":0,"delta":{"content":"你好"}}]}

                data: {"choices":[{"index":0,"delta":{"content":"！"},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":5,"total_tokens":8}}

                data: [DONE]

                """));
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.streamChat(buildRequest(true)))
                .assertNext(event -> {
                    assertEquals("thinking_delta", event.getType());
                    assertEquals("我们需要回答。", event.getThinkingDelta());
                })
                .assertNext(event -> {
                    assertEquals("text_delta", event.getType());
                    assertEquals("你好", event.getTextDelta());
                })
                .assertNext(event -> assertEquals("！", event.getTextDelta()))
                .assertNext(event -> {
                    assertEquals("done", event.getType());
                    assertEquals("stop", event.getFinishReason());
                    assertEquals(5, event.getUsage().getOutputTokens());
                })
                .verifyComplete();
    }

    @Test
    void chat_toolResultImage_isHoistedIntoFollowingUserMessage() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
        });
        providerClient = newProviderClient(5);

        UnifiedRequest request = buildRequest(false);
        UnifiedMessage assistant = new UnifiedMessage();
        assistant.setRole("assistant");
        assistant.setToolCalls(List.of(toolCall("call_shot", "screenshot")));
        UnifiedMessage tool = new UnifiedMessage();
        tool.setRole("tool");
        tool.setToolCallId("call_shot");
        tool.setParts(List.of(textPart("screenshot taken"), imagePart("iVBORw0KGgo=")));
        request.setMessages(List.of(request.getMessages().get(0), assistant, tool));

        StepVerifier.create(providerClient.chat(request)).expectNextCount(1).verifyComplete();

        JsonNode messages = objectMapper.readTree(requestBody.get()).get("messages");
        assertEquals(5, messages.size()); // system, user, assistant(tool_calls), tool, hoisted user
        JsonNode toolMessage = messages.get(3);
        assertEquals("tool", toolMessage.get("role").asText());
        assertEquals("call_shot", toolMessage.get("tool_call_id").asText());
        assertEquals("screenshot taken\n[Image returned by this tool call is attached in the following user message.]",
                toolMessage.get("content").asText());
        JsonNode hoisted = messages.get(4);
        assertEquals("user", hoisted.get("role").asText());
        assertEquals("[Image returned by tool call call_shot]", hoisted.at("/content/0/text").asText());
        assertEquals("image_url", hoisted.at("/content/1/type").asText());
        assertEquals("data:image/png;base64,iVBORw0KGgo=", hoisted.at("/content/1/image_url/url").asText());
    }

    @Test
    void chat_toolResultError_isKeptAsTextNote() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
        });
        providerClient = newProviderClient(5);

        UnifiedRequest request = buildRequest(false);
        UnifiedMessage assistant = new UnifiedMessage();
        assistant.setRole("assistant");
        assistant.setToolCalls(List.of(toolCall("call_fail", "bash")));
        UnifiedMessage tool = new UnifiedMessage();
        tool.setRole("tool");
        tool.setToolCallId("call_fail");
        tool.setToolResultError(true);
        tool.setParts(List.of(textPart("command not found")));
        request.setMessages(List.of(request.getMessages().get(0), assistant, tool));

        StepVerifier.create(providerClient.chat(request)).expectNextCount(1).verifyComplete();

        // OpenAI Chat 的 tool 消息没有 is_error 字段，错误语义以文本说明保留
        JsonNode toolMessage = objectMapper.readTree(requestBody.get()).get("messages").get(3);
        assertEquals("[Tool execution failed]\ncommand not found", toolMessage.get("content").asText());
    }

    @Test
    void chat_parallelToolResultImages_mergeIntoTrailingUserMessageInCallOrder() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
        });
        providerClient = newProviderClient(5);

        UnifiedRequest request = buildRequest(false);
        UnifiedMessage assistant = new UnifiedMessage();
        assistant.setRole("assistant");
        assistant.setToolCalls(List.of(toolCall("call_a", "read_file"), toolCall("call_b", "screenshot")));
        UnifiedMessage toolB = new UnifiedMessage();
        toolB.setRole("tool");
        toolB.setToolCallId("call_b");
        toolB.setParts(List.of(imagePart("AAAA")));
        UnifiedMessage toolA = new UnifiedMessage();
        toolA.setRole("tool");
        toolA.setToolCallId("call_a");
        toolA.setParts(List.of(textPart("file content")));
        request.setMessages(List.of(request.getMessages().get(0), assistant, toolB, toolA, textMessage("继续")));

        StepVerifier.create(providerClient.chat(request)).expectNextCount(1).verifyComplete();

        JsonNode messages = objectMapper.readTree(requestBody.get()).get("messages");
        assertEquals("file content", messages.get(4).get("content").asText());
        JsonNode user = messages.get(5);
        assertEquals("user", user.get("role").asText());
        assertEquals(3, user.get("content").size());
        assertEquals("[Image returned by tool call call_b]", user.at("/content/0/text").asText());
        assertEquals("data:image/png;base64,AAAA", user.at("/content/1/image_url/url").asText());
        assertEquals("继续", user.at("/content/2/text").asText());
    }

    @Test
    void chat_orphanToolResultImage_isDroppedWithTheToolMessage() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
        });
        providerClient = newProviderClient(5);

        UnifiedRequest request = buildRequest(false);
        UnifiedMessage tool = new UnifiedMessage();
        tool.setRole("tool");
        tool.setToolCallId("call_orphan");
        tool.setParts(List.of(imagePart("AAAA")));
        request.setMessages(List.of(request.getMessages().get(0), tool));

        StepVerifier.create(providerClient.chat(request)).expectNextCount(1).verifyComplete();

        JsonNode messages = objectMapper.readTree(requestBody.get()).get("messages");
        assertEquals(2, messages.size()); // system, user；孤儿 tool 消息与其图片一并丢弃
    }

    @Test
    void chat_audioAndFileParts_areRebuiltForOpenAiUpstream() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE,
                    "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
        });
        providerClient = newProviderClient(5);

        UnifiedRequest request = buildRequest(false);
        UnifiedMessage user = new UnifiedMessage();
        user.setRole("user");
        user.setParts(List.of(textPart("这是什么"), audioPart("QUJD", "wav"),
                filePart("a.pdf", "application/pdf", "JVBERi0=")));
        request.setMessages(List.of(user));

        StepVerifier.create(providerClient.chat(request)).expectNextCount(1).verifyComplete();

        JsonNode content = objectMapper.readTree(requestBody.get()).at("/messages/1/content");
        assertEquals("text", content.at("/0/type").asText());
        assertEquals("input_audio", content.at("/1/type").asText());
        assertEquals("QUJD", content.at("/1/input_audio/data").asText());
        assertEquals("wav", content.at("/1/input_audio/format").asText());
        assertEquals("file", content.at("/2/type").asText());
        assertEquals("a.pdf", content.at("/2/file/filename").asText());
        assertEquals("data:application/pdf;base64,JVBERi0=", content.at("/2/file/file_data").asText());
    }

    @Test
    void chat_sameProtocol_repairsNativeToolPairing() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE,
                    "{\"id\":\"r\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
        });
        providerClient = newProviderClient(5);

        UnifiedRequest request = buildRequest(false);
        request.setRequestProtocol("openai-chat");
        request.setNativeHistory(new java.util.LinkedHashMap<>(Map.of("messages", List.of(
                Map.of("role", "user", "content", "hi"),
                Map.of("role", "assistant", "content", "", "tool_calls", List.of(
                        Map.of("id", "call_a", "type", "function",
                                "function", Map.of("name", "f", "arguments", "{}")))),
                Map.of("role", "tool", "tool_call_id", "call_ghost", "content", "孤儿结果"),
                Map.of("role", "user", "content", "继续")))));

        StepVerifier.create(providerClient.chat(request)).expectNextCount(1).verifyComplete();

        JsonNode messages = objectMapper.readTree(requestBody.get()).get("messages");
        assertEquals(4, messages.size()); // 孤儿结果被丢弃，未应答调用补占位结果
        assertEquals("call_a", messages.get(2).get("tool_call_id").asText());
        assertEquals("继续", messages.get(3).get("content").asText());
    }

    private UnifiedPart audioPart(String base64, String format) {
        UnifiedPart part = new UnifiedPart();
        part.setType(UnifiedPart.TYPE_FILE);
        part.setMimeType("audio/" + format);
        part.setFileMimeType("audio/" + format);
        part.setBase64Data(base64);
        return part;
    }

    private UnifiedPart filePart(String fileName, String mimeType, String base64) {
        UnifiedPart part = new UnifiedPart();
        part.setType(UnifiedPart.TYPE_FILE);
        part.setFileName(fileName);
        part.setMimeType(mimeType);
        part.setFileMimeType(mimeType);
        part.setBase64Data(base64);
        return part;
    }

    private UnifiedToolCall toolCall(String id, String name) {
        UnifiedToolCall call = new UnifiedToolCall();
        call.setId(id);
        call.setType("function");
        call.setToolName(name);
        call.setArgumentsJson("{}");
        return call;
    }

    private UnifiedPart imagePart(String base64) {
        UnifiedPart part = new UnifiedPart();
        part.setType("image");
        part.setBase64Data(base64);
        part.setMimeType("image/png");
        return part;
    }

    private UnifiedMessage textMessage(String text) {
        UnifiedMessage message = new UnifiedMessage();
        message.setRole("user");
        message.setParts(List.of(textPart(text)));
        return message;
    }

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpServer httpServer;
    private OpenAiProviderClient providerClient;
    private AtomicReference<String> requestPath;
    private AtomicReference<String> authorizationHeader;
    private AtomicReference<String> requestBody;

    @BeforeEach
    void setUp() {
        requestPath = new AtomicReference<>();
        authorizationHeader = new AtomicReference<>();
        requestBody = new AtomicReference<>();
    }

    @AfterEach
    void tearDown() {
        if (httpServer != null) {
            httpServer.stop(0);
        }
    }

    @Test
    void chat_success_returnsUnifiedResponse() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "id": "chatcmpl-upstream-1",
                      "object": "chat.completion",
                      "created": 1710000000,
                      "model": "gpt-5.4",
                      "choices": [
                        {
                          "index": 0,
                          "message": {
                            "role": "assistant",
                            "content": "来自远端 OpenAI 兼容服务的响应"
                          },
                          "finish_reason": "stop"
                        }
                      ],
                      "usage": {
                        "prompt_tokens": 11,
                        "completion_tokens": 7,
                        "total_tokens": 18
                      }
                    }
                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.chat(buildRequest(false)))
                .assertNext(response -> {
                    assertEquals("chatcmpl-upstream-1", response.getId());
                    assertEquals("gpt-5.4", response.getModel());
                    assertEquals("openai", response.getProvider());
                    assertEquals("stop", response.getFinishReason());
                    assertNotNull(response.getUsage());
                    assertEquals(11, response.getUsage().getInputTokens());
                    assertEquals(7, response.getUsage().getOutputTokens());
                    assertEquals(18, response.getUsage().getTotalTokens());
                    assertEquals("assistant", response.getOutputs().get(0).getRole());
                    assertEquals("来自远端 OpenAI 兼容服务的响应", response.getOutputs().get(0).getParts().get(0).getText());
                })
                .verifyComplete();

        assertEquals("/v1/chat/completions", requestPath.get());
        assertEquals("Bearer test-openai-key", authorizationHeader.get());
        assertTrue(requestBody.get().contains("\"model\":\"gpt-5.4\""));
        assertTrue(requestBody.get().contains("\"stream\":false"));
        assertTrue(requestBody.get().contains("\"messages\""));
    }

    @Test
    void chat_usageWithInputOutputFields_returnsUnifiedResponse() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "id": "chatcmpl-upstream-io-fields",
                      "object": "chat.completion",
                      "created": 1710000000,
                      "model": "gpt-4o-2024-08-06",
                      "choices": [
                        {
                          "index": 0,
                          "message": {
                            "role": "assistant",
                            "content": "兼容 input/output 字段"
                          },
                          "finish_reason": "stop"
                        }
                      ],
                      "usage": {
                        "input_tokens": 13,
                        "output_tokens": 9
                      }
                    }
                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.chat(buildRequest(false)))
                .assertNext(response -> {
                    assertNotNull(response.getUsage());
                    assertEquals(13, response.getUsage().getInputTokens());
                    assertEquals(9, response.getUsage().getOutputTokens());
                    assertEquals(22, response.getUsage().getTotalTokens());
                })
                .verifyComplete();
    }

    @Test
    void chat_requestBody_includesReasoningEffort() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "id": "chatcmpl-reasoning",
                      "object": "chat.completion",
                      "created": 1710000000,
                      "model": "gpt-5.4",
                      "choices": [
                        {
                          "index": 0,
                          "message": {
                            "role": "assistant",
                            "content": "ok"
                          },
                          "finish_reason": "stop"
                        }
                      ],
                      "usage": {
                        "prompt_tokens": 11,
                        "completion_tokens": 7,
                        "total_tokens": 18
                      }
                    }
                    """);
        });
        providerClient = newProviderClient(5);

        UnifiedRequest request = buildRequest(false);
        request.getGenerationConfig().setReasoningEffort("medium");

        StepVerifier.create(providerClient.chat(request))
                .assertNext(response -> assertEquals("stop", response.getFinishReason()))
                .verifyComplete();

        JsonNode body = objectMapper.readTree(requestBody.get());
        assertEquals("medium", body.get("reasoning_effort").asText());
    }

    @Test
    void streamChat_success_returnsOrderedTextDeltaEventsAndDone() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.TEXT_EVENT_STREAM_VALUE, """
                    data: {"id":"chatcmpl-stream-1","object":"chat.completion.chunk","created":1710000000,"model":"gpt-5.4","choices":[{"index":0,"delta":{"content":"你好"},"finish_reason":null}]}

                    data: {"id":"chatcmpl-stream-1","object":"chat.completion.chunk","created":1710000000,"model":"gpt-5.4","choices":[{"index":0,"delta":{"content":"，世界"},"finish_reason":null}]}

                    data: {"id":"chatcmpl-stream-1","object":"chat.completion.chunk","created":1710000000,"model":"gpt-5.4","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                    data: [DONE]

                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.streamChat(buildRequest(true)))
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
                    assertEquals("stop", event.getFinishReason());
                })
                .verifyComplete();

        assertEquals("/v1/chat/completions", requestPath.get());
        assertEquals("Bearer test-openai-key", authorizationHeader.get());
        assertTrue(requestBody.get().contains("\"stream\":true"));
    }

    @Test
    void chat_nonStreamLogprobs_parsedIntoOutputLogprobs() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "id": "chatcmpl-logprobs-1",
                      "object": "chat.completion",
                      "created": 1710000000,
                      "model": "gpt-4o",
                      "choices": [
                        {
                          "index": 0,
                          "message": {"role": "assistant", "content": "hi"},
                          "logprobs": {
                            "content": [{"token": "hi", "logprob": -0.01, "bytes": [104, 105]}],
                            "tokens": ["hi"]
                          },
                          "finish_reason": "stop"
                        }
                      ],
                      "usage": {"prompt_tokens": 5, "completion_tokens": 1, "total_tokens": 6}
                    }
                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.chat(buildRequest(false)))
                .assertNext(response -> {
                    assertNotNull(response.getOutputs());
                    assertEquals(1, response.getOutputs().size());
                    assertNotNull(response.getOutputs().get(0).getLogprobs(),
                            "非流式 logprobs 应被解析到 output.logprobs");
                })
                .verifyComplete();
    }

    @Test
    void streamChat_logprobsInFinishChunk_parsedIntoDoneEvent() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.TEXT_EVENT_STREAM_VALUE, """
                    data: {"id":"chatcmpl-lp-stream","object":"chat.completion.chunk","created":1710000000,"model":"gpt-4o","choices":[{"index":0,"delta":{"content":"hi"},"finish_reason":null}]}

                    data: {"id":"chatcmpl-lp-stream","object":"chat.completion.chunk","created":1710000000,"model":"gpt-4o","choices":[{"index":0,"delta":{},"logprobs":{"content":[{"token":"hi","logprob":-0.02}]},"finish_reason":"stop"}]}

                    data: [DONE]

                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.streamChat(buildRequest(true)))
                .assertNext(event -> assertEquals("text_delta", event.getType()))
                .assertNext(event -> {
                    assertEquals("done", event.getType());
                    assertEquals("stop", event.getFinishReason());
                    assertNotNull(event.getLogprobs(),
                            "流式 logprobs 应被解析到 done 事件的 logprobs 字段");
                })
                .verifyComplete();
    }

    @Test
    void chat_rateLimited_throwsProviderRateLimit() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 429, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "error": {
                        "message": "rate limit exceeded",
                        "type": "rate_limit_error"
                      }
                    }
                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.chat(buildRequest(false)))
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof GatewayException);
                    GatewayException gatewayException = (GatewayException) error;
                    assertEquals(ErrorCode.PROVIDER_RATE_LIMIT, gatewayException.getErrorCode());
                    assertTrue(gatewayException.getMessage().contains("rate limit exceeded"));
                })
                .verify();
    }

    @Test
    void chat_timeout_throwsProviderTimeout() {
        startServer(exchange -> {
            captureRequest(exchange);
            sleep(1500);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                    {
                      "id": "chatcmpl-timeout",
                      "model": "gpt-5.4",
                      "choices": [
                        {
                          "index": 0,
                          "message": {
                            "role": "assistant",
                            "content": "late response"
                          },
                          "finish_reason": "stop"
                        }
                      ]
                    }
                    """);
        });
        providerClient = newProviderClient(1);

        StepVerifier.create(providerClient.chat(buildRequest(false)))
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof GatewayException);
                    GatewayException gatewayException = (GatewayException) error;
                    assertEquals(ErrorCode.PROVIDER_TIMEOUT, gatewayException.getErrorCode());
                })
                .verify(Duration.ofSeconds(3));
    }

    @Test
    void streamChat_invalidChunk_throwsStreamParseError() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.TEXT_EVENT_STREAM_VALUE, """
                    data: {"id":"chatcmpl-stream-1","object":"chat.completion.chunk","created":1710000000,"model":"gpt-5.4","choices":[{"index":0,"delta":{"content":"合法片段"},"finish_reason":null}]}

                    data: {not-json}

                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.streamChat(buildRequest(true)))
                .assertNext(event -> {
                    assertEquals("text_delta", event.getType());
                    assertEquals("合法片段", event.getTextDelta());
                })
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof GatewayException);
                    GatewayException gatewayException = (GatewayException) error;
                    assertEquals(ErrorCode.STREAM_PARSE_ERROR, gatewayException.getErrorCode());
                })
                .verify();
    }

    @Test
    void chat_invalidResponseWithoutChoices_throwsProviderError() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, "{}\n");
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.chat(buildRequest(false)))
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof GatewayException);
                    GatewayException gatewayException = (GatewayException) error;
                    assertEquals(ErrorCode.PROVIDER_ERROR, gatewayException.getErrorCode());
                    assertTrue(gatewayException.getMessage().contains("invalid upstream response"));
                })
                .verify();
    }

    @Test
    void streamChat_errorPayloadInsideSse_throwsProviderError() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.TEXT_EVENT_STREAM_VALUE, """
                    data: {"error":{"message":"upstream denied request"}}

                    """);
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.streamChat(buildRequest(true)))
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof GatewayException);
                    GatewayException gatewayException = (GatewayException) error;
                    assertEquals(ErrorCode.PROVIDER_ERROR, gatewayException.getErrorCode());
                    assertEquals("upstream denied request", gatewayException.getMessage());
                })
                .verify();
    }

    @Test
    void chat_upstream500_masksInternalDetails() {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 500, MediaType.TEXT_HTML_VALUE,
                    "<html><body>connect to http://internal-host:8080 failed</body></html>");
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.chat(buildRequest(false)))
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof GatewayException);
                    GatewayException gatewayException = (GatewayException) error;
                    assertEquals(ErrorCode.PROVIDER_SERVER_ERROR, gatewayException.getErrorCode());
                    assertEquals("provider server error", gatewayException.getMessage());
                })
                .verify();
    }

    @Test
    void chat_5xxRetry_thenSuccess_returnsResponse() {
        // 前 2 次返回 500，第 3 次成功
        AtomicInteger requestCount = new AtomicInteger(0);
        startServer(exchange -> {
            captureRequest(exchange);
            int count = requestCount.incrementAndGet();
            if (count <= 2) {
                writeResponse(exchange, 500, MediaType.APPLICATION_JSON_VALUE,
                        "{\"error\":{\"message\":\"internal server error\"}}");
            } else {
                writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, """
                        {
                          "id": "chatcmpl-retry-ok",
                          "model": "gpt-5.4",
                          "choices": [{"index":0,"message":{"role":"assistant","content":"重试成功"},"finish_reason":"stop"}],
                          "usage": {"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}
                        }
                        """);
            }
        });
        // 配置 3 次重试，短退避间隔加快测试
        providerClient = newProviderClientWithRetry(5, 3, 100, 1000);

        StepVerifier.create(providerClient.chat(buildRequest(false)))
                .assertNext(response -> {
                    assertEquals("chatcmpl-retry-ok", response.getId());
                    assertEquals("重试成功", response.getOutputs().get(0).getParts().get(0).getText());
                })
                .verifyComplete();

        assertEquals(3, requestCount.get());
    }

    @Test
    void chat_5xxRetry_exhausted_throwsServerError() {
        // 所有请求都返回 500
        AtomicInteger requestCount = new AtomicInteger(0);
        startServer(exchange -> {
            requestCount.incrementAndGet();
            writeResponse(exchange, 500, MediaType.APPLICATION_JSON_VALUE,
                    "{\"error\":{\"message\":\"persistent failure\"}}");
        });
        providerClient = newProviderClientWithRetry(5, 2, 100, 1000);

        StepVerifier.create(providerClient.chat(buildRequest(false)))
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof GatewayException);
                    GatewayException ex = (GatewayException) error;
                    assertEquals(ErrorCode.PROVIDER_SERVER_ERROR, ex.getErrorCode());
                })
                .verify(Duration.ofSeconds(10));

        // 首次请求 + 2 次重试 = 3 次
        assertEquals(3, requestCount.get());
    }

    @Test
    void chat_4xx_noRetry_failsImmediately() {
        // 400 错误不应触发重试
        AtomicInteger requestCount = new AtomicInteger(0);
        startServer(exchange -> {
            requestCount.incrementAndGet();
            writeResponse(exchange, 400, MediaType.APPLICATION_JSON_VALUE,
                    "{\"error\":{\"message\":\"bad request\"}}");
        });
        providerClient = newProviderClientWithRetry(5, 3, 100, 1000);

        StepVerifier.create(providerClient.chat(buildRequest(false)))
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof GatewayException);
                    GatewayException ex = (GatewayException) error;
                    assertEquals(ErrorCode.PROVIDER_BAD_REQUEST, ex.getErrorCode());
                })
                .verify(Duration.ofSeconds(5));

        // 4xx 不重试，只发 1 次请求
        assertEquals(1, requestCount.get());
    }

    @Test
    void chat_rateLimit_noRetry_failsImmediately() {
        AtomicInteger requestCount = new AtomicInteger(0);
        startServer(exchange -> {
            requestCount.incrementAndGet();
            writeResponse(exchange, 429, MediaType.APPLICATION_JSON_VALUE,
                    "{\"error\":{\"message\":\"rate limited\"}}");
        });
        providerClient = newProviderClientWithRetry(5, 3, 100, 1000);

        StepVerifier.create(providerClient.chat(buildRequest(false)))
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof GatewayException);
                    GatewayException ex = (GatewayException) error;
                    assertEquals(ErrorCode.PROVIDER_RATE_LIMIT, ex.getErrorCode());
                })
                .verify(Duration.ofSeconds(5));

        assertEquals(1, requestCount.get());
    }

    @Test
    void chat_noRetryConfig_500_failsImmediately() {
        // 未配置 retry 时，500 不重试
        AtomicInteger requestCount = new AtomicInteger(0);
        startServer(exchange -> {
            requestCount.incrementAndGet();
            writeResponse(exchange, 500, MediaType.APPLICATION_JSON_VALUE,
                    "{\"error\":{\"message\":\"server error\"}}");
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.chat(buildRequest(false)))
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof GatewayException);
                    GatewayException ex = (GatewayException) error;
                    assertEquals(ErrorCode.PROVIDER_SERVER_ERROR, ex.getErrorCode());
                })
                .verify(Duration.ofSeconds(5));

        assertEquals(1, requestCount.get());
    }

    // ==================== 流式重试测试 ====================

    @Test
    void streamChat_5xxBeforeFirstToken_retriesAndSucceeds() {
        // 前 2 次返回 500（首 token 前失败），第 3 次成功
        AtomicInteger requestCount = new AtomicInteger(0);
        startServer(exchange -> {
            captureRequest(exchange);
            int count = requestCount.incrementAndGet();
            if (count <= 2) {
                writeResponse(exchange, 500, MediaType.APPLICATION_JSON_VALUE,
                        "{\"error\":{\"message\":\"server error\"}}");
            } else {
                writeResponse(exchange, 200, MediaType.TEXT_EVENT_STREAM_VALUE, """
                        data: {"id":"chatcmpl-retry-stream","object":"chat.completion.chunk","created":1710000000,"model":"gpt-5.4","choices":[{"index":0,"delta":{"content":"流式重试成功"},"finish_reason":null}]}

                        data: {"id":"chatcmpl-retry-stream","object":"chat.completion.chunk","created":1710000000,"model":"gpt-5.4","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                        data: [DONE]

                        """);
            }
        });
        providerClient = newProviderClientWithRetry(5, 3, 100, 1000);

        StepVerifier.create(providerClient.streamChat(buildRequest(true)))
                .assertNext(event -> {
                    assertEquals("text_delta", event.getType());
                    assertEquals("流式重试成功", event.getTextDelta());
                })
                .assertNext(event -> {
                    assertEquals("done", event.getType());
                    assertEquals("stop", event.getFinishReason());
                })
                .verifyComplete();

        assertEquals(3, requestCount.get());
    }

    @Test
    void streamChat_5xxRetryExhausted_throwsServerError() {
        AtomicInteger requestCount = new AtomicInteger(0);
        startServer(exchange -> {
            requestCount.incrementAndGet();
            writeResponse(exchange, 500, MediaType.APPLICATION_JSON_VALUE,
                    "{\"error\":{\"message\":\"persistent failure\"}}");
        });
        providerClient = newProviderClientWithRetry(5, 2, 100, 1000);

        StepVerifier.create(providerClient.streamChat(buildRequest(true)))
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof GatewayException);
                    GatewayException ex = (GatewayException) error;
                    assertEquals(ErrorCode.PROVIDER_SERVER_ERROR, ex.getErrorCode());
                })
                .verify(Duration.ofSeconds(10));

        // 首次 + 2 次重试 = 3 次
        assertEquals(3, requestCount.get());
    }

    @Test
    void streamChat_4xxBeforeFirstToken_noRetry_failsImmediately() {
        // 4xx 不重试，即使首 token 前失败
        AtomicInteger requestCount = new AtomicInteger(0);
        startServer(exchange -> {
            requestCount.incrementAndGet();
            writeResponse(exchange, 400, MediaType.APPLICATION_JSON_VALUE,
                    "{\"error\":{\"message\":\"bad request\"}}");
        });
        providerClient = newProviderClientWithRetry(5, 3, 100, 1000);

        StepVerifier.create(providerClient.streamChat(buildRequest(true)))
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof GatewayException);
                    GatewayException ex = (GatewayException) error;
                    assertEquals(ErrorCode.PROVIDER_BAD_REQUEST, ex.getErrorCode());
                })
                .verify(Duration.ofSeconds(5));

        assertEquals(1, requestCount.get());
    }

    @Test
    void streamChat_errorAfterFirstToken_noRetry_failsWithStreamParseError() {
        // 首个 chunk 正常到达后，第二个 chunk 有错误 → 不重试
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.TEXT_EVENT_STREAM_VALUE, """
                    data: {"id":"chatcmpl-stream","object":"chat.completion.chunk","created":1710000000,"model":"gpt-5.4","choices":[{"index":0,"delta":{"content":"你好"},"finish_reason":null}]}

                    data: {not-json}

                    """);
        });
        providerClient = newProviderClientWithRetry(5, 3, 100, 1000);

        StepVerifier.create(providerClient.streamChat(buildRequest(true)))
                .assertNext(event -> {
                    assertEquals("text_delta", event.getType());
                    assertEquals("你好", event.getTextDelta());
                })
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof GatewayException);
                    GatewayException ex = (GatewayException) error;
                    assertEquals(ErrorCode.STREAM_PARSE_ERROR, ex.getErrorCode());
                })
                .verify();
    }

    @Test
    void streamChat_noRetryConfig_500_failsImmediately() {
        AtomicInteger requestCount = new AtomicInteger(0);
        startServer(exchange -> {
            requestCount.incrementAndGet();
            writeResponse(exchange, 500, MediaType.APPLICATION_JSON_VALUE,
                    "{\"error\":{\"message\":\"server error\"}}");
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.streamChat(buildRequest(true)))
                .expectErrorSatisfies(error -> {
                    assertTrue(error instanceof GatewayException);
                    GatewayException ex = (GatewayException) error;
                    assertEquals(ErrorCode.PROVIDER_SERVER_ERROR, ex.getErrorCode());
                })
                .verify(Duration.ofSeconds(5));

        assertEquals(1, requestCount.get());
    }

    @Test
    void decodesLargeJsonWithinBudgetAndReportsOversizeWithoutRetry() {
        AtomicInteger attempts = new AtomicInteger();
        startServer(exchange -> {
            int length = attempts.incrementAndGet() == 1 ? 300_000 : 4 * 1024 * 1024;
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE,
                    "{\"choices\":[{\"message\":{\"content\":\"" + "a".repeat(length) + "\"},\"finish_reason\":\"stop\"}]}");
        });
        providerClient = newProviderClientWithRetry(5, 1, 10, 10);
        StepVerifier.create(providerClient.chat(buildRequest(false)))
                .assertNext(reply -> assertEquals(300_000, reply.getOutputs().getFirst().getParts().getFirst().getText().length()))
                .verifyComplete();
        StepVerifier.create(providerClient.chat(buildRequest(false)))
                .expectErrorSatisfies(error -> assertEquals(ErrorCode.PROVIDER_RESPONSE_TOO_LARGE,
                        ((GatewayException) error).getErrorCode())).verify();
        assertEquals(2, attempts.get());
    }

    // ==================== max_tokens 参数名 / 工具配对修复 / 同协议透传 ====================

    @Test
    void chat_requestBody_keepsMaxCompletionTokensWhenClientUsedIt() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, "{\"id\":\"r\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
        });
        providerClient = newProviderClient(5);

        UnifiedRequest request = buildRequest(false);
        request.getGenerationConfig().setMetadata(new java.util.LinkedHashMap<>(Map.of(
                UnifiedGenerationConfig.MAX_TOKENS_PARAM_KEY, "max_completion_tokens")));

        StepVerifier.create(providerClient.chat(request))
                .assertNext(response -> assertEquals("stop", response.getFinishReason()))
                .verifyComplete();

        JsonNode body = objectMapper.readTree(requestBody.get());
        assertEquals(256, body.get("max_completion_tokens").intValue());
        assertTrue(!body.has("max_tokens"), "max_tokens 不应与 max_completion_tokens 同时出现");
    }

    @Test
    void chat_requestBody_defaultsToMaxTokensForOtherProtocols() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, "{\"id\":\"r\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
        });
        providerClient = newProviderClient(5);

        StepVerifier.create(providerClient.chat(buildRequest(false)))
                .assertNext(response -> assertEquals("stop", response.getFinishReason()))
                .verifyComplete();

        JsonNode body = objectMapper.readTree(requestBody.get());
        assertEquals(256, body.get("max_tokens").intValue());
        assertTrue(!body.has("max_completion_tokens"));
    }

    @Test
    void chat_requestBody_dropsOrphanToolResultsAndCompletesUnansweredCalls() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, "{\"id\":\"r\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
        });
        providerClient = newProviderClient(5);

        UnifiedMessage user = new UnifiedMessage();
        user.setRole("user");
        user.setParts(List.of(textPart("查一下")));

        com.code.aigateway.sdk.model.UnifiedToolCall call = new com.code.aigateway.sdk.model.UnifiedToolCall();
        call.setId("call_a");
        call.setType("function");
        call.setToolName("lookup");
        call.setArgumentsJson("{}");

        UnifiedMessage assistant = new UnifiedMessage();
        assistant.setRole("assistant");
        assistant.setParts(List.of());
        assistant.setToolCalls(List.of(call));

        UnifiedMessage orphan = new UnifiedMessage();
        orphan.setRole("tool");
        orphan.setToolCallId("call_unknown");
        orphan.setParts(List.of(textPart("stale")));

        UnifiedRequest request = buildRequest(false);
        request.setMessages(List.of(user, assistant, orphan));

        StepVerifier.create(providerClient.chat(request))
                .assertNext(response -> assertEquals("stop", response.getFinishReason()))
                .verifyComplete();

        JsonNode messages = objectMapper.readTree(requestBody.get()).get("messages");
        // system, user, assistant, 为未回传结果的 call_a 补的占位 tool 消息；孤儿结果被丢弃
        assertEquals(4, messages.size());
        assertEquals("tool", messages.get(3).get("role").asText());
        assertEquals("call_a", messages.get(3).get("tool_call_id").asText());
    }

    @Test
    void chat_requestBody_replaysOpenAiOnlyFieldsForSameProtocol() throws Exception {
        startServer(exchange -> {
            captureRequest(exchange);
            writeResponse(exchange, 200, MediaType.APPLICATION_JSON_VALUE, "{\"id\":\"r\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
        });
        providerClient = newProviderClient(5);

        UnifiedRequest request = buildRequest(false);
        request.setRequestProtocol("openai-chat");
        request.setNativeHistory(new java.util.LinkedHashMap<>(Map.of(
                "store", false,
                "prompt_cache_key", "cache-key-1",
                "messages", List.of(Map.of("role", "user", "content", "hi")))));

        StepVerifier.create(providerClient.chat(request))
                .assertNext(response -> assertEquals("stop", response.getFinishReason()))
                .verifyComplete();

        JsonNode body = objectMapper.readTree(requestBody.get());
        assertFalse(body.get("store").asBoolean());
        assertEquals("cache-key-1", body.get("prompt_cache_key").asText());
        assertEquals("hi", body.get("messages").get(0).get("content").asText());
    }

    private static UnifiedPart textPart(String text) {
        UnifiedPart part = new UnifiedPart();
        part.setType("text");
        part.setText(text);
        return part;
    }

    private OpenAiProviderClient newProviderClient(int timeoutSeconds) {
        return newProviderClientWithRetry(timeoutSeconds, 0, 1000, 30000);
    }

    private OpenAiProviderClient newProviderClientWithRetry(
            int timeoutSeconds, int maxRetries, long initialIntervalMs, long maxIntervalMs) {
        GatewayProperties gatewayProperties = new GatewayProperties();
        // 重试配置设在顶层（流式/非流式统一）
        if (maxRetries > 0) {
            GatewayProperties.RetryProperties retryProps = new GatewayProperties.RetryProperties();
            retryProps.setMaxRetries(maxRetries);
            retryProps.setInitialIntervalMs(initialIntervalMs);
            retryProps.setMaxIntervalMs(maxIntervalMs);
            gatewayProperties.setRetry(retryProps);
        }
        // provider 配置仍用于 baseUrl/apiKey/timeout 的 YAML 兜底
        GatewayProperties.ProviderProperties providerProperties = new GatewayProperties.ProviderProperties();
        providerProperties.setEnabled(true);
        providerProperties.setBaseUrl("http://127.0.0.1:" + httpServer.getAddress().getPort());
        providerProperties.setApiKey("test-openai-key");
        providerProperties.setTimeoutSeconds(timeoutSeconds);
        gatewayProperties.setProviders(Map.of("openai", providerProperties));
        return new OpenAiProviderClient(
                new ReactorClientHttpConnector(), objectMapper, gatewayProperties, ProviderTestUtil.noopCircuitBreakerManager(), new ReasoningSemanticMapper());
    }

    private UnifiedRequest buildRequest(boolean stream) {
        UnifiedPart userPart = new UnifiedPart();
        userPart.setType("text");
        userPart.setText("你好，帮我做个摘要");

        UnifiedMessage userMessage = new UnifiedMessage();
        userMessage.setRole("user");
        userMessage.setParts(List.of(userPart));

        UnifiedGenerationConfig generationConfig = new UnifiedGenerationConfig();
        generationConfig.setTemperature(0.2);
        generationConfig.setTopP(0.9);
        generationConfig.setMaxOutputTokens(256);
        generationConfig.setStopSequences(List.of("END"));

        UnifiedRequest request = new UnifiedRequest();
        request.setProvider("openai");
        request.setModel("gpt-5.4");
        request.setSystemPrompt("你是一个严谨的助手");
        request.setMessages(List.of(userMessage));
        request.setGenerationConfig(generationConfig);
        request.setStream(stream);

        UnifiedRequest.ProviderExecutionContext executionContext = new UnifiedRequest.ProviderExecutionContext();
        executionContext.setProviderName("openai");
        executionContext.setProviderBaseUrl("http://127.0.0.1:" + httpServer.getAddress().getPort());
        request.setExecutionContext(executionContext);
        return request;
    }

    private void startServer(ThrowingHandler handler) {
        try {
            httpServer = HttpServer.create(new InetSocketAddress(0), 0);
            httpServer.createContext("/v1/chat/completions", exchange -> {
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
        authorizationHeader.set(exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION));
        requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    private void writeResponse(HttpExchange exchange, int statusCode, String contentType, String body) {
        try {
            byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, contentType);
            exchange.sendResponseHeaders(statusCode, bodyBytes.length);
            try (OutputStream outputStream = exchange.getResponseBody()) {
                outputStream.write(bodyBytes);
                outputStream.flush();
            }
        } catch (IOException e) {
            throw new IllegalStateException("failed to write response", e);
        }
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("sleep interrupted", e);
        }
    }

    @FunctionalInterface
    private interface ThrowingHandler {
        void handle(HttpExchange exchange) throws IOException;
    }
}
