package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.error.ProtocolException;
import com.code.aigateway.sdk.model.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

/**
 * Anthropic Messages API 协议适配器测试
 */
class AnthropicProtocolAdapterTest {

    private AnthropicProtocolAdapter adapter;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        adapter = new AnthropicProtocolAdapter(objectMapper);
    }

    @Test
    void parallelToolArgumentDeltasRemainInTheirOwnSequentialBlocks() throws Exception {
        var ctx = new StreamEncodeContext("msg_1", 0, "test");
        var upstream = List.of(UnifiedStreamEvent.toolCall("a", "lookup", 0),
                UnifiedStreamEvent.toolCall("b", "lookup", 1),
                UnifiedStreamEvent.toolCallDelta(1, "{\"b\":"),
                UnifiedStreamEvent.toolCallDelta(0, "{\"a\":1}"),
                UnifiedStreamEvent.toolCallDelta(1, "2}"),
                UnifiedStreamEvent.done("tool_calls"));
        var frames = upstream.stream().flatMap(event -> adapter.encodeStreamEvent(event, ctx).stream()).toList();
        var actual = new java.util.ArrayList<String>();
        for (var frame : frames) {
            var json = objectMapper.readTree(frame.data());
            if ("content_block_start".equals(frame.eventName())) actual.add(json.at("/content_block/id").asText());
            if ("content_block_delta".equals(frame.eventName())) actual.add(json.get("index") + ":" + json.at("/delta/partial_json").asText());
            if ("content_block_stop".equals(frame.eventName())) actual.add("stop:" + json.get("index"));
        }
        assertThat(actual).containsExactly("a", "0:{\"a\":1}", "stop:0", "b", "1:{\"b\":2}", "stop:1");
    }

    @Test
    void emptyTextDeltaBetweenThinkingDeltasDoesNotReopenBlocks() throws Exception {
        var ctx = new StreamEncodeContext("msg_1", 0, "test");
        // 模拟 DeepSeek 经 OpenAI 协议回放：思考阶段每个 chunk 同时带 content:""
        var upstream = List.of(UnifiedStreamEvent.thinkingDelta(""), UnifiedStreamEvent.textDelta(""),
                UnifiedStreamEvent.thinkingDelta("我们需要"), UnifiedStreamEvent.textDelta(""),
                UnifiedStreamEvent.thinkingDelta("回答。"), UnifiedStreamEvent.textDelta(""),
                UnifiedStreamEvent.textDelta("你好"), UnifiedStreamEvent.textDelta("！"),
                UnifiedStreamEvent.done("stop"));
        var frames = upstream.stream().flatMap(event -> adapter.encodeStreamEvent(event, ctx).stream()).toList();
        var actual = new java.util.ArrayList<String>();
        for (var frame : frames) {
            var json = objectMapper.readTree(frame.data());
            if ("content_block_start".equals(frame.eventName())) actual.add("start:" + json.at("/content_block/type").asText());
            if ("content_block_delta".equals(frame.eventName())) {
                actual.add(json.get("index") + ":" + json.at("/delta/type").asText() + ":"
                        + (json.at("/delta/text").isMissingNode() ? json.at("/delta/thinking").asText() : json.at("/delta/text").asText()));
            }
        }
        assertThat(actual).containsExactly("start:thinking", "0:thinking_delta:", "0:thinking_delta:我们需要",
                "0:thinking_delta:回答。", "start:text", "1:text_delta:你好", "1:text_delta:！");
    }

    @Test
    void malformedArgumentsCannotFinishACompleteToolCall() {
        // 空白参数属于合法的零参数工具调用，不在拒绝之列（见 ToolArgumentStreamTest）
        for (String args : List.of("{\"x\":", "[]", "{} true")) {
            var ctx = new StreamEncodeContext("msg_1", 0, "test");
            adapter.encodeStreamEvent(UnifiedStreamEvent.toolCall("a", "lookup", 0), ctx);
            adapter.encodeStreamEvent(UnifiedStreamEvent.toolCallDelta(0, args), ctx);
            assertThatThrownBy(() -> adapter.encodeStreamEvent(UnifiedStreamEvent.done("tool_calls"), ctx))
                    .isInstanceOf(ProtocolException.class);
        }
    }

    // ===================== 基本属性 =====================

    @Test
    @DisplayName("getProtocolType 返回 ANTHROPIC")
    void getProtocolType_shouldReturnAnthropic() {
        assertThat(adapter.getProtocolType()).isEqualTo(ProtocolType.ANTHROPIC);
    }

    @Test
    @DisplayName("isSse 返回 true")
    void isSse_shouldReturnTrue() {
        assertThat(adapter.isSse()).isTrue();
    }

    // ===================== 请求解析 =====================

    @Nested
    @DisplayName("parse 请求解析")
    class ParseTests {

        @Test
        @DisplayName("基本请求解析")
        void parse_basicRequest() {
            Map<String, Object> request = Map.of(
                    "model", "claude-3-5-sonnet-20241022",
                    "messages", List.of(
                            Map.of("role", "user", "content", "Hello")
                    ),
                    "max_tokens", 1024
            );

            UnifiedRequest result = adapter.parse(request);

            assertThat(result.getModel()).isEqualTo("claude-3-5-sonnet-20241022");
            assertThat(result.getRequestProtocol()).isEqualTo("anthropic");
            assertThat(result.getResponseProtocol()).isEqualTo("anthropic");
            assertThat(result.getGenerationConfig().getMaxOutputTokens()).isEqualTo(1024);
            assertThat(result.getMessages()).hasSize(1);
        }

        @Test
        @DisplayName("system 字符串格式提取")
        void parse_systemString() {
            Map<String, Object> request = Map.of(
                    "model", "claude-3-5-sonnet-20241022",
                    "system", "You are a helpful assistant.",
                    "messages", List.of(
                            Map.of("role", "user", "content", "Hi")
                    ),
                    "max_tokens", 1024
            );

            UnifiedRequest result = adapter.parse(request);

            assertThat(result.getSystemPrompt()).isEqualTo("You are a helpful assistant.");
        }

        @Test
        @DisplayName("system 数组格式提取")
        void parse_systemArray() {
            Map<String, Object> request = Map.of(
                    "model", "claude-3-5-sonnet-20241022",
                    "system", List.of(
                            Map.of("type", "text", "text", "Rule 1."),
                            Map.of("type", "text", "text", "Rule 2.")
                    ),
                    "messages", List.of(
                            Map.of("role", "user", "content", "Hi")
                    ),
                    "max_tokens", 1024
            );

            UnifiedRequest result = adapter.parse(request);

            assertThat(result.getSystemPrompt()).isEqualTo("Rule 1.\nRule 2.");
        }

        @Test
        @DisplayName("工具定义解析（使用 input_schema）")
        void parse_toolsWithInputSchema() {
            Map<String, Object> request = Map.of(
                    "model", "claude-3-5-sonnet-20241022",
                    "messages", List.of(
                            Map.of("role", "user", "content", "Search")
                    ),
                    "max_tokens", 1024,
                    "tools", List.of(
                            Map.of(
                                    "name", "web_search",
                                    "description", "Search the web",
                                    "input_schema", Map.of("type", "object")
                            )
                    )
            );

            UnifiedRequest result = adapter.parse(request);

            assertThat(result.getTools()).hasSize(1);
            assertThat(result.getTools().get(0).getName()).isEqualTo("web_search");
            assertThat(result.getTools().get(0).getInputSchema()).containsEntry("type", "object");
        }

        @Test
        @DisplayName("tool_choice auto 解析")
        void parse_toolChoiceAuto() {
            Map<String, Object> request = Map.of(
                    "model", "claude-3-5-sonnet-20241022",
                    "messages", List.of(Map.of("role", "user", "content", "Hi")),
                    "max_tokens", 1024,
                    "tool_choice", "auto"
            );

            UnifiedRequest result = adapter.parse(request);

            assertThat(result.getToolChoice()).isNotNull();
            assertThat(result.getToolChoice().getType()).isEqualTo("auto");
        }

        @Test
        @DisplayName("tool_choice 对象格式解析（指定工具名）")
        void parse_toolChoiceObject() {
            Map<String, Object> request = Map.of(
                    "model", "claude-3-5-sonnet-20241022",
                    "messages", List.of(Map.of("role", "user", "content", "Hi")),
                    "max_tokens", 1024,
                    "tool_choice", Map.of("type", "tool", "name", "my_func")
            );

            UnifiedRequest result = adapter.parse(request);

            assertThat(result.getToolChoice()).isNotNull();
            assertThat(result.getToolChoice().getType()).isEqualTo("specific");
            assertThat(result.getToolChoice().getToolName()).isEqualTo("my_func");
        }

        @Test
        @DisplayName("thinking 配置解析")
        void parse_thinkingConfig() {
            Map<String, Object> request = Map.of(
                    "model", "claude-3-5-sonnet-20241022",
                    "messages", List.of(Map.of("role", "user", "content", "Hi")),
                    "max_tokens", 1024,
                    "thinking", Map.of("type", "enabled", "budget_tokens", 5000)
            );

            UnifiedRequest result = adapter.parse(request);

            assertThat(result.getGenerationConfig().getReasoning()).isNotNull();
            assertThat(result.getGenerationConfig().getReasoning().getEnabled()).isTrue();
            assertThat(result.getGenerationConfig().getReasoning().getBudgetTokens()).isEqualTo(5000);
        }

        @Test
        @DisplayName("assistant 消息中 tool_use 块解析")
        void parse_assistantToolUse() {
            Map<String, Object> request = Map.of(
                    "model", "claude-3-5-sonnet-20241022",
                    "messages", List.of(
                            Map.of(
                                    "role", "assistant",
                                    "content", List.of(
                                            Map.of("type", "text", "text", "Let me search"),
                                            Map.of("type", "tool_use", "id", "tu_1", "name", "search",
                                                    "input", Map.of("q", "test"))
                                    )
                            )
                    ),
                    "max_tokens", 1024
            );

            UnifiedRequest result = adapter.parse(request);

            // assistant 消息合并为一条，同时包含 text parts 和 toolCalls
            assertThat(result.getMessages()).hasSize(1);
            UnifiedMessage assistantMsg = result.getMessages().get(0);
            assertThat(assistantMsg.getRole()).isEqualTo("assistant");
            assertThat(assistantMsg.getParts()).isNotEmpty();
            assertThat(assistantMsg.getToolCalls()).isNotEmpty();
        }

        @Test
        @DisplayName("assistant 消息中仅有 tool_use（无 text/thinking）时保持单条消息")
        void parse_assistantToolUseOnly_noText() {
            Map<String, Object> request = Map.of(
                    "model", "claude-3-5-sonnet-20241022",
                    "messages", List.of(
                            Map.of(
                                    "role", "assistant",
                                    "content", List.of(
                                            Map.of("type", "tool_use", "id", "tu_1", "name", "search",
                                                    "input", Map.of("q", "test")),
                                            Map.of("type", "tool_use", "id", "tu_2", "name", "read",
                                                    "input", Map.of("path", "/tmp"))
                                    )
                            )
                    ),
                    "max_tokens", 1024
            );

            UnifiedRequest result = adapter.parse(request);

            // 回归测试：tool_use-only 消息必须保持在单条 assistant 消息中，
            // 不能拆分成独立消息（否则 DeepSeek 等 Provider 会因缺少 thinking 块返回 400）
            assertThat(result.getMessages()).hasSize(1);
            UnifiedMessage assistantMsg = result.getMessages().get(0);
            assertThat(assistantMsg.getRole()).isEqualTo("assistant");
            assertThat(assistantMsg.getToolCalls()).hasSize(2);
        }

        @Test
        @DisplayName("tool_choice 无效字符串抛出异常")
        void parse_invalidToolChoice_throwsException() {
            Map<String, Object> request = Map.of(
                    "model", "claude-3-5-sonnet-20241022",
                    "messages", List.of(Map.of("role", "user", "content", "Hi")),
                    "max_tokens", 1024,
                    "tool_choice", "invalid"
            );

            assertThatThrownBy(() -> adapter.parse(request))
                    .isInstanceOf(ProtocolException.class)
                    .satisfies(ex -> {
                        ProtocolException pe = (ProtocolException) ex;
                        assertThat(pe.getErrorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
                        assertThat(pe.getParam()).isEqualTo("tool_choice");
                    });
        }
    }

    // ===================== 响应编码 =====================

    @Nested
    @DisplayName("encodeResponse 响应编码")
    class EncodeResponseTests {

        @Test
        @DisplayName("文本响应编码")
        @SuppressWarnings("unchecked")
        void encodeResponse_textResponse() {
            UnifiedResponse response = buildTextResponse("Bonjour!", "msg-123", "claude-3-5-sonnet-20241022");

            Object result = adapter.encodeResponse(response);

            Map<String, Object> map = (Map<String, Object>) result;
            assertThat(map.get("id")).isEqualTo("msg-123");
            assertThat(map.get("type")).isEqualTo("message");
            assertThat(map.get("role")).isEqualTo("assistant");
            assertThat(map.get("model")).isEqualTo("claude-3-5-sonnet-20241022");
            assertThat(map.get("stop_reason")).isEqualTo("end_turn");

            List<Map<String, Object>> content = (List<Map<String, Object>>) map.get("content");
            assertThat(content).hasSize(1);
            assertThat(content.get(0).get("type")).isEqualTo("text");
            assertThat(content.get(0).get("text")).isEqualTo("Bonjour!");
        }

        @Test
        @DisplayName("工具调用响应编码")
        @SuppressWarnings("unchecked")
        void encodeResponse_toolCallResponse() {
            UnifiedResponse response = new UnifiedResponse();
            response.setId("msg-456");
            response.setModel("claude-3-5-sonnet-20241022");
            response.setFinishReason("tool_calls");

            UnifiedToolCall toolCall = new UnifiedToolCall();
            toolCall.setId("tu_001");
            toolCall.setType("function");
            toolCall.setToolName("search");
            toolCall.setArgumentsJson("{\"q\":\"test\"}");

            UnifiedOutput output = new UnifiedOutput();
            output.setToolCalls(List.of(toolCall));
            response.setOutputs(List.of(output));

            Object result = adapter.encodeResponse(response);
            Map<String, Object> map = (Map<String, Object>) result;

            List<Map<String, Object>> content = (List<Map<String, Object>>) map.get("content");
            assertThat(content).hasSize(1);
            assertThat(content.get(0).get("type")).isEqualTo("tool_use");
            assertThat(content.get(0).get("id")).isEqualTo("tu_001");
            assertThat(content.get(0).get("name")).isEqualTo("search");
            assertThat(content.get(0).get("input")).isInstanceOf(Map.class);
        }

        @Test
        @DisplayName("stop_reason 映射正确")
        @SuppressWarnings("unchecked")
        void encodeResponse_stopReasonMapping() {
            UnifiedResponse response = buildTextResponse("Hi", "msg-789", "claude-3");
            response.setFinishReason("length");

            Object result = adapter.encodeResponse(response);
            Map<String, Object> map = (Map<String, Object>) result;

            assertThat(map.get("stop_reason")).isEqualTo("max_tokens");
        }

        @ParameterizedTest(name = "[{index}] finishReason={0} → stop_reason={1}")
        @DisplayName("finishReason → stop_reason 完整映射表")
        @CsvSource({
                // 基础映射
                "stop, end_turn",
                "length, max_tokens",
                "tool_calls, tool_use",
                // content_filter → refusal（Anthropic 官方规范 stop_reason）
                "content_filter, refusal",
                // error → end_turn（服务端错误不应通过 stop_reason 编码，避免误导客户端为内容审核拒绝；
                // 异常应通过 buildError 路径处理，此处仅防御性兜底）
                "error, end_turn",
                // Gemini/OpenAI 原生 finishReason 归一
                "STOP, end_turn",
                "MAX_TOKENS, max_tokens",
                "FUNCTION_CALL, tool_use",
                "SAFETY, refusal",
                "RECITATION, refusal",
                // Anthropic 原生 stop_reason 原样透传（兼容历史 refusal_stop 归一为 refusal）
                "end_turn, end_turn",
                "max_tokens, max_tokens",
                "stop_sequence, stop_sequence",
                "tool_use, tool_use",
                "pause_turn, pause_turn",
                "refusal, refusal",
                "refusal_stop, refusal",
                "website_tool_use, website_tool_use",
                // 未知值兜底
                "unknown_value, end_turn"
        })
        @SuppressWarnings("unchecked")
        void encodeResponse_finishReasonMappingTable(String finishReason, String expectedStopReason) {
            UnifiedResponse response = buildTextResponse("Hi", "msg-tbl", "claude-3");
            response.setFinishReason(finishReason);

            Object result = adapter.encodeResponse(response);
            Map<String, Object> map = (Map<String, Object>) result;

            assertThat(map.get("stop_reason")).isEqualTo(expectedStopReason);
        }

        @Test
        @DisplayName("stop_sequence 透传到响应")
        @SuppressWarnings("unchecked")
        void encodeResponse_stopSequencePassthrough() {
            UnifiedResponse response = buildTextResponse("Hi", "msg-seq", "claude-3");
            response.setFinishReason("stop");
            response.setStopSequence("\\n\\nHuman:");

            Object result = adapter.encodeResponse(response);
            Map<String, Object> map = (Map<String, Object>) result;

            assertThat(map.get("stop_sequence")).isEqualTo("\\n\\nHuman:");
        }
    }

    // ===================== 流式编码 =====================

    @Nested
    @DisplayName("encodeStreamEvent 流式编码")
    class EncodeStreamEventTests {

        private StreamEncodeContext ctx;

        @BeforeEach
        void initContext() {
            ctx = new StreamEncodeContext("msg-001", 1700000000L, "claude-3-5-sonnet-20241022");
        }

        @Test
        @DisplayName("initialStreamEvents 延迟生成 message_start，返回空列表")
        void initialStreamEvents_deferred() {
            List<EncodedEvent> events = adapter.initialStreamEvents(ctx);

            // message_start 延迟到首个事件到达时生成，以便包含真实的 input_tokens 和 cache_read_input_tokens
            assertThat(events).isEmpty();
        }

        @Test
        @DisplayName("首个事件到达时自动生成 message_start")
        void encodeStreamEvent_firstEvent_generatesMessageStart() {
            UnifiedStreamEvent event = UnifiedStreamEvent.textDelta("Hello");

            List<EncodedEvent> events = adapter.encodeStreamEvent(event, ctx);

            // 首个事件应先发送 message_start，再发送内容事件
            assertThat(events).hasSizeGreaterThanOrEqualTo(3);
            assertThat(events.get(0).eventName()).isEqualTo("message_start");
            assertThat(events.get(0).data()).contains("msg-001");
        }

        @Test
        @DisplayName("usage_only 事件仅触发 message_start，不产生额外 SSE 事件")
        void encodeStreamEvent_usageOnly_generatesMessageStart() {
            UnifiedStreamEvent usageEvent = new UnifiedStreamEvent();
            usageEvent.setType(UnifiedStreamEvent.TYPE_USAGE_ONLY);
            UnifiedUsage usage = new UnifiedUsage();
            usage.setInputTokens(100);
            usage.setCachedInputTokens(50);
            usageEvent.setUsage(usage);

            List<EncodedEvent> events = adapter.encodeStreamEvent(usageEvent, ctx);

            // usage_only 事件仅触发 message_start
            assertThat(events).hasSize(1);
            assertThat(events.get(0).eventName()).isEqualTo("message_start");
            // input_tokens = inputTokens - cachedInputTokens = 100 - 50 = 50（非 Anthropic 上游，rawInputTokens 未设置）
            assertThat(events.get(0).data()).contains("\"input_tokens\":50");
            assertThat(events.get(0).data()).contains("\"cache_read_input_tokens\":50");
        }

        @Test
        @DisplayName("usage_only 事件携带 cache_creation_input_tokens 时正确编码到 message_start")
        void encodeStreamEvent_usageOnly_withCacheCreationInputTokens() {
            UnifiedStreamEvent usageEvent = new UnifiedStreamEvent();
            usageEvent.setType(UnifiedStreamEvent.TYPE_USAGE_ONLY);
            UnifiedUsage usage = new UnifiedUsage();
            usage.setInputTokens(100);
            usage.setCachedInputTokens(50);
            usage.setCacheCreationInputTokens(30);
            usageEvent.setUsage(usage);

            List<EncodedEvent> events = adapter.encodeStreamEvent(usageEvent, ctx);

            // usage_only 事件仅触发 message_start
            assertThat(events).hasSize(1);
            assertThat(events.get(0).eventName()).isEqualTo("message_start");
            // input_tokens = 100 - 50 - 30 = 20（总量减去缓存部分）
            assertThat(events.get(0).data()).contains("\"input_tokens\":20");
            assertThat(events.get(0).data()).contains("\"cache_read_input_tokens\":50");
            assertThat(events.get(0).data()).contains("\"cache_creation_input_tokens\":30");
        }

        @Test
        @DisplayName("done 之后 usage_only 到达，补发 message_delta 携带完整 usage 和 stop_reason")
        void encodeStreamEvent_usageOnly_afterDone_sendsMessageDelta() {
            // 先发一个 text_delta 以生成 message_start 并打开 content block
            adapter.encodeStreamEvent(UnifiedStreamEvent.textDelta("Hello"), ctx);
            // done 不携带 usage（模拟 OpenAI Chat Completions usage 延迟到达）
            adapter.encodeStreamEvent(UnifiedStreamEvent.done("stop"), ctx);

            // usage_only 事件延迟到达
            UnifiedStreamEvent usageEvent = new UnifiedStreamEvent();
            usageEvent.setType(UnifiedStreamEvent.TYPE_USAGE_ONLY);
            UnifiedUsage lateUsage = new UnifiedUsage();
            lateUsage.setOutputTokens(10);
            lateUsage.setCachedInputTokens(50);
            lateUsage.setInputTokens(100);
            usageEvent.setUsage(lateUsage);

            List<EncodedEvent> events = adapter.encodeStreamEvent(usageEvent, ctx);

            // 应补发一个 message_delta 携带完整 usage 和 stop_reason
            assertThat(events).hasSize(1);
            assertThat(events.get(0).eventName()).isEqualTo("message_delta");
            assertThat(events.get(0).data()).contains("message_delta");
            assertThat(events.get(0).data()).contains("\"output_tokens\":10");
            assertThat(events.get(0).data()).contains("\"cache_read_input_tokens\":50");
            assertThat(events.get(0).data()).contains("\"stop_reason\":\"end_turn\"");
        }

        @Test
        @DisplayName("done(finishReason=length) 之后 usage_only 到达，补发 message_delta 携带 max_tokens")
        void encodeStreamEvent_usageOnly_afterDone_length_sendsMaxTokens() {
            adapter.encodeStreamEvent(UnifiedStreamEvent.textDelta("Hello"), ctx);
            // done 携带 finishReason=length（映射为 max_tokens）
            adapter.encodeStreamEvent(UnifiedStreamEvent.done("length"), ctx);

            UnifiedStreamEvent usageEvent = new UnifiedStreamEvent();
            usageEvent.setType(UnifiedStreamEvent.TYPE_USAGE_ONLY);
            UnifiedUsage lateUsage = new UnifiedUsage();
            lateUsage.setOutputTokens(5);
            lateUsage.setInputTokens(60);
            usageEvent.setUsage(lateUsage);

            List<EncodedEvent> events = adapter.encodeStreamEvent(usageEvent, ctx);

            assertThat(events).hasSize(1);
            assertThat(events.get(0).eventName()).isEqualTo("message_delta");
            assertThat(events.get(0).data()).contains("\"stop_reason\":\"max_tokens\"");
        }

        @Test
        @DisplayName("done 之后 usage_only 到达，若 outputTokens 已发送则不补发")
        void encodeStreamEvent_usageOnly_afterDone_withOutputTokensSent_noop() {
            // 先发一个 text_delta 以生成 message_start
            adapter.encodeStreamEvent(UnifiedStreamEvent.textDelta("Hello"), ctx);
            // 发送 done 事件（携带 usage，outputTokensSent 会被标记为 true）
            UnifiedUsage doneUsage = new UnifiedUsage();
            doneUsage.setOutputTokens(10);
            adapter.encodeStreamEvent(UnifiedStreamEvent.done("stop", doneUsage), ctx);

            // 再次收到 usage_only
            UnifiedStreamEvent usageEvent = new UnifiedStreamEvent();
            usageEvent.setType(UnifiedStreamEvent.TYPE_USAGE_ONLY);
            UnifiedUsage usage = new UnifiedUsage();
            usage.setOutputTokens(10);
            usageEvent.setUsage(usage);

            List<EncodedEvent> events = adapter.encodeStreamEvent(usageEvent, ctx);

            // 已发送过 outputTokens，不补发
            assertThat(events).isEmpty();
        }

        @Test
        @DisplayName("done 未处理时 usage_only 仅触发 message_start，不补发 message_delta")
        void encodeStreamEvent_usageOnly_beforeDone_noMessageDelta() {
            UnifiedStreamEvent usageEvent = new UnifiedStreamEvent();
            usageEvent.setType(UnifiedStreamEvent.TYPE_USAGE_ONLY);
            UnifiedUsage usage = new UnifiedUsage();
            usage.setInputTokens(100);
            usage.setCachedInputTokens(50);
            usageEvent.setUsage(usage);

            List<EncodedEvent> events = adapter.encodeStreamEvent(usageEvent, ctx);

            // done 未处理，仅触发 message_start，不补发 message_delta
            assertThat(events).hasSize(1);
            assertThat(events.get(0).eventName()).isEqualTo("message_start");
        }

        @Test
        @DisplayName("text_delta 编码生成 message_start + content_block_start + content_block_delta")
        void encodeStreamEvent_textDelta() {
            UnifiedStreamEvent event = UnifiedStreamEvent.textDelta("Hello");

            List<EncodedEvent> events = adapter.encodeStreamEvent(event, ctx);

            // 首次 text_delta：message_start + content_block_start + content_block_delta
            assertThat(events).hasSize(3);
            assertThat(events.get(0).eventName()).isEqualTo("message_start");
            assertThat(events.get(1).eventName()).isEqualTo("content_block_start");
            assertThat(events.get(2).eventName()).isEqualTo("content_block_delta");
            assertThat(events.get(2).data()).contains("text_delta");
            assertThat(events.get(2).data()).contains("Hello");
        }

        @Test
        @DisplayName("连续 text_delta 不重复创建 message_start 和 content_block_start")
        void encodeStreamEvent_consecutiveTextDelta() {
            // 第一次 text_delta（包含 message_start）
            adapter.encodeStreamEvent(UnifiedStreamEvent.textDelta("Hello"), ctx);
            // 第二次 text_delta
            List<EncodedEvent> events = adapter.encodeStreamEvent(UnifiedStreamEvent.textDelta(" World"), ctx);

            // 已经有 text 块打开，只需发送 delta
            assertThat(events).hasSize(1);
            assertThat(events.get(0).eventName()).isEqualTo("content_block_delta");
        }

        @Test
        @DisplayName("thinking_delta 编码生成 message_start + content_block_start(thinking) + delta")
        void encodeStreamEvent_thinkingDelta() {
            UnifiedStreamEvent event = UnifiedStreamEvent.thinkingDelta("thinking...");

            List<EncodedEvent> events = adapter.encodeStreamEvent(event, ctx);

            assertThat(events).hasSize(3);
            assertThat(events.get(0).eventName()).isEqualTo("message_start");
            assertThat(events.get(1).eventName()).isEqualTo("content_block_start");
            assertThat(events.get(2).eventName()).isEqualTo("content_block_delta");
            assertThat(events.get(2).data()).contains("thinking_delta");
        }

        @Test
        @DisplayName("tool_call 在终态确认后输出完整的 tool_use")
        void encodeStreamEvent_toolCall() {
            UnifiedStreamEvent event = UnifiedStreamEvent.toolCall("tu_001", "search", null);

            List<EncodedEvent> events = adapter.encodeStreamEvent(event, ctx);

            assertThat(events).hasSize(1);
            assertThat(events.get(0).eventName()).isEqualTo("message_start");
            adapter.encodeStreamEvent(UnifiedStreamEvent.toolCallDelta(0, "{}"), ctx);
            List<EncodedEvent> end = adapter.encodeStreamEvent(UnifiedStreamEvent.done("tool_calls"), ctx);
            assertThat(end.getFirst().eventName()).isEqualTo("content_block_start");
            assertThat(end.getFirst().data()).contains("tool_use", "search");
        }

        @Test
        @DisplayName("tool_call_delta 编码生成 input_json_delta")
        void encodeStreamEvent_toolCallDelta() {
            // 先打开一个 tool_use 块（同时触发 message_start）
            adapter.encodeStreamEvent(UnifiedStreamEvent.toolCall("tu_001", "search", null), ctx);

            UnifiedStreamEvent delta = UnifiedStreamEvent.toolCallDelta(0, "{\"q\":");
            List<EncodedEvent> events = adapter.encodeStreamEvent(delta, ctx);

            assertThat(events).isEmpty();
            adapter.encodeStreamEvent(UnifiedStreamEvent.toolCallDelta(0, "1}"), ctx);
            List<EncodedEvent> end = adapter.encodeStreamEvent(UnifiedStreamEvent.done("tool_calls"), ctx);
            assertThat(end.get(1).eventName()).isEqualTo("content_block_delta");
            assertThat(end.get(1).data()).contains("input_json_delta");
        }

        @Test
        @DisplayName("done 事件（无 usage）仅关闭打开的块，message_delta 延迟发送")
        void encodeStreamEvent_done() {
            // 先打开一个 text 块（同时触发 message_start）
            adapter.encodeStreamEvent(UnifiedStreamEvent.textDelta("Hi"), ctx);

            UnifiedStreamEvent done = UnifiedStreamEvent.done("stop");
            List<EncodedEvent> events = adapter.encodeStreamEvent(done, ctx);

            // 无 usage 时仅发送 content_block_stop，message_delta 延迟到 usage_only 或 terminal 时发送
            assertThat(events).hasSize(1);
            assertThat(events.get(0).eventName()).isEqualTo("content_block_stop");
        }

        @Test
        @DisplayName("done 事件（有 usage）发送 content_block_stop + message_delta")
        void encodeStreamEvent_done_withUsage() {
            adapter.encodeStreamEvent(UnifiedStreamEvent.textDelta("Hi"), ctx);

            UnifiedUsage doneUsage = new UnifiedUsage();
            doneUsage.setOutputTokens(10);
            doneUsage.setInputTokens(50);
            UnifiedStreamEvent done = UnifiedStreamEvent.done("stop", doneUsage);
            List<EncodedEvent> events = adapter.encodeStreamEvent(done, ctx);

            assertThat(events).hasSize(2);
            assertThat(events.get(0).eventName()).isEqualTo("content_block_stop");
            assertThat(events.get(1).eventName()).isEqualTo("message_delta");
            assertThat(events.get(1).data()).contains("\"output_tokens\":10");
        }

        @Test
        @DisplayName("done 事件携带 stop_sequence 时透传到 message_delta")
        void encodeStreamEvent_done_withStopSequence_passthrough() {
            adapter.encodeStreamEvent(UnifiedStreamEvent.textDelta("Hi"), ctx);

            UnifiedUsage doneUsage = new UnifiedUsage();
            doneUsage.setOutputTokens(10);
            doneUsage.setInputTokens(50);
            // done 事件携带 stop_sequence（模拟 Anthropic 上游 stop_sequence 场景）
            UnifiedStreamEvent done = UnifiedStreamEvent.done("stop_sequence", "\\n\\nHuman:", doneUsage);
            List<EncodedEvent> events = adapter.encodeStreamEvent(done, ctx);

            assertThat(events).hasSize(2);
            assertThat(events.get(1).eventName()).isEqualTo("message_delta");
            // 验证 stop_sequence 被透传（不再是硬编码 null）
            // JSON 中 \\n 表示字面反斜杠+n（非换行），断言需匹配实际 JSON 转义
            assertThat(events.get(1).data()).contains("\"stop_sequence\":\"\\\\n\\\\nHuman:\"");
            assertThat(events.get(1).data()).contains("\"stop_reason\":\"stop_sequence\"");
        }

        @Test
        @DisplayName("content_block 事件编码为 content_block_start + content_block_stop 对")
        void encodeStreamEvent_contentBlock_emitsStartAndStopPair() {
            // 先发射一个 text_delta 让 adapter 打开 text 块
            adapter.encodeStreamEvent(UnifiedStreamEvent.textDelta("prefix"), ctx);

            // 发射 content_block 事件（server_tool_use）
            UnifiedStreamEvent contentBlockEvent = new UnifiedStreamEvent();
            contentBlockEvent.setType(UnifiedStreamEvent.TYPE_CONTENT_BLOCK);
            contentBlockEvent.setOutputIndex(1);
            Map<String, Object> block = new java.util.LinkedHashMap<>();
            block.put("type", "server_tool_use");
            block.put("tool_type", "web_search");
            block.put("tool_use_id", "srvu_001");
            block.put("input", "{\"query\":\"test\"}");
            contentBlockEvent.setContentBlock(block);

            List<EncodedEvent> events = adapter.encodeStreamEvent(contentBlockEvent, ctx);

            // 期望：1) 关闭旧 text 块的 content_block_stop
            //       2) 新 server_tool_use 的 content_block_start（携带完整 block 数据）
            //       3) 新块的 content_block_stop（聚合数据，无中间 delta）
            assertThat(events).hasSize(3);
            assertThat(events.get(0).eventName()).isEqualTo("content_block_stop");
            assertThat(events.get(1).eventName()).isEqualTo("content_block_start");
            assertThat(events.get(1).data()).contains("\"type\":\"server_tool_use\"");
            assertThat(events.get(1).data()).contains("\"tool_type\":\"web_search\"");
            assertThat(events.get(1).data()).contains("\"tool_use_id\":\"srvu_001\"");
            assertThat(events.get(1).data()).contains("\"input\":\"{\\\"query\\\":\\\"test\\\"}\"");
            assertThat(events.get(2).eventName()).isEqualTo("content_block_stop");
        }

        @Test
        @DisplayName("terminalStreamEvents 生成 message_stop")
        void terminalStreamEvents_generatesMessageStop() {
            List<EncodedEvent> events = adapter.terminalStreamEvents(ctx);

            assertThat(events).hasSize(1);
            assertThat(events.get(0).eventName()).isEqualTo("message_stop");
        }

        @Test
        @DisplayName("terminalStreamEvents 兜底：done 已处理但 message_delta 未发送时补发")
        void terminalStreamEvents_fallbackMessageDelta() {
            // 模拟：done 已处理但 usage 从未到达（message_delta 被延迟）
            ctx.setDoneProcessed(true);
            ctx.setDeferredStopReason("end_turn");

            List<EncodedEvent> events = adapter.terminalStreamEvents(ctx);

            // 应包含 message_delta（兜底）+ message_stop
            assertThat(events).hasSize(2);
            assertThat(events.get(0).eventName()).isEqualTo("message_delta");
            assertThat(events.get(0).data()).contains("\"stop_reason\":\"end_turn\"");
            assertThat(events.get(1).eventName()).isEqualTo("message_stop");
        }

        @Test
        @DisplayName("terminalStreamEvents 兜底：延迟 stop_reason 为 max_tokens 时正确编码")
        void terminalStreamEvents_fallbackMessageDelta_maxTokens() {
            ctx.setDoneProcessed(true);
            ctx.setDeferredStopReason("max_tokens");

            List<EncodedEvent> events = adapter.terminalStreamEvents(ctx);

            assertThat(events).hasSize(2);
            assertThat(events.get(0).eventName()).isEqualTo("message_delta");
            assertThat(events.get(0).data()).contains("\"stop_reason\":\"max_tokens\"");
            assertThat(events.get(1).eventName()).isEqualTo("message_stop");
        }
    }

    // ===================== 错误编码 =====================

    @Nested
    @DisplayName("buildError 错误编码")
    class BuildErrorTests {

        @Test
        @DisplayName("Anthropic 错误格式")
        @SuppressWarnings("unchecked")
        void buildError_anthropicFormat() {
            Object result = adapter.buildError("invalid request", "invalid_request_error", "INVALID_REQUEST", null);

            Map<String, Object> map = (Map<String, Object>) result;
            assertThat(map.get("type")).isEqualTo("error");
            Map<String, Object> error = (Map<String, Object>) map.get("error");
            assertThat(error.get("type")).isEqualTo("invalid_request_error");
            assertThat(error.get("message")).isEqualTo("invalid request");
        }

        @Test
        @DisplayName("mapErrorType 各错误码映射")
        void mapErrorType_variousCodes() {
            assertThat(adapter.mapErrorType(ErrorCode.INVALID_REQUEST)).isEqualTo("invalid_request_error");
            assertThat(adapter.mapErrorType(ErrorCode.AUTH_FAILED)).isEqualTo("authentication_error");
            assertThat(adapter.mapErrorType(ErrorCode.RATE_LIMITED)).isEqualTo("rate_limit_error");
            assertThat(adapter.mapErrorType(ErrorCode.INTERNAL_ERROR)).isEqualTo("api_error");
        }
    }

    // ===================== 辅助方法 =====================

    /** 构建文本响应 */
    private UnifiedResponse buildTextResponse(String text, String id, String model) {
        UnifiedResponse response = new UnifiedResponse();
        response.setId(id);
        response.setModel(model);
        response.setFinishReason("stop");

        UnifiedPart part = new UnifiedPart();
        part.setType("text");
        part.setText(text);

        UnifiedOutput output = new UnifiedOutput();
        output.setParts(List.of(part));
        response.setOutputs(List.of(output));
        return response;
    }
}
