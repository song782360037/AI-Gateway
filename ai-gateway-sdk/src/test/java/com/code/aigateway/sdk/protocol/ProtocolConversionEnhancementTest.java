package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.error.ProtocolException;
import com.code.aigateway.sdk.model.ProtocolType;
import com.code.aigateway.sdk.model.UnifiedOutput;
import com.code.aigateway.sdk.model.UnifiedPart;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedResponse;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.code.aigateway.sdk.model.UnifiedToolCall;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("SDK 协议转换与流式状态机增强测试")
class ProtocolConversionEnhancementTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final AnthropicProtocolAdapter anthropicAdapter = new AnthropicProtocolAdapter(mapper);
    private final OpenAiResponsesProtocolAdapter responsesAdapter = new OpenAiResponsesProtocolAdapter(mapper);
    private final GeminiProtocolAdapter geminiAdapter = new GeminiProtocolAdapter(mapper);

    @Test
    @DisplayName("AnthropicRequestParser: tool_choice any 归一化为 required，支持平铺 output_config.format、document 与 metadata 深拷贝")
    void anthropicParser_enhancements() {
        Map<String, Object> rawMetadata = new HashMap<>();
        rawMetadata.put("user_id", "u-1");

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("model", "claude-sonnet-4-6");
        req.put("max_tokens", 1024);
        req.put("metadata", rawMetadata);
        req.put("tool_choice", Map.of("type", "any"));
        req.put("output_config", Map.of(
                "format", Map.of(
                        "type", "json_schema",
                        "name", "answer_schema",
                        "description", "structured output",
                        "schema", Map.of("type", "object", "properties", Map.of("ok", Map.of("type", "boolean")))
                )
        ));
        req.put("messages", List.of(Map.of(
                "role", "user",
                "content", List.of(
                        Map.of(
                                "type", "document",
                                "title", "spec.pdf",
                                "source", Map.of("type", "base64", "media_type", "application/pdf", "data", "JVBERi0=")
                        )
                )
        )));

        UnifiedRequest unified = anthropicAdapter.parse(req);
        // 外部修改原 map 不应污染 parsed metadata
        rawMetadata.put("user_id", "mutated");

        assertEquals("u-1", unified.getMetadata().get("user_id"));
        assertNotNull(unified.getToolChoice());
        assertEquals("required", unified.getToolChoice().getType());

        assertNotNull(unified.getResponseFormat());
        assertEquals("json_schema", unified.getResponseFormat().getType());
        assertEquals("structured output", unified.getResponseFormat().getDescription());
        assertNotNull(unified.getResponseFormat().getSchema());

        assertEquals(1, unified.getMessages().size());
        UnifiedPart docPart = unified.getMessages().get(0).getParts().get(0);
        assertEquals(UnifiedPart.TYPE_FILE, docPart.getType());
        assertEquals("application/pdf", docPart.getFileMimeType());
        assertEquals("JVBERi0=", docPart.getBase64Data());
        assertEquals("spec.pdf", docPart.getFileName());
    }

    @Test
    @DisplayName("AnthropicProtocolAdapter: encodeStreamError 发出具名 event: error 且映射 PROVIDER_OVERLOADED -> overloaded_error，stop_reason content_filter -> refusal")
    void anthropicAdapter_streamErrorAndRefusal() throws Exception {
        StreamEncodeContext ctx = new StreamEncodeContext("msg_1", 1700000000L, "claude-sonnet-4-6");
        List<EncodedEvent> frames = anthropicAdapter.encodeStreamError(
                new ProtocolException(ErrorCode.PROVIDER_OVERLOADED, "upstream overloaded"), ctx);

        EncodedEvent errFrame = frames.stream()
                .filter(f -> "error".equals(f.eventName()))
                .findFirst()
                .orElseThrow();
        JsonNode json = mapper.readTree(errFrame.data());
        assertEquals("error", json.path("type").asText());
        assertEquals("overloaded_error", json.path("error").path("type").asText());

        UnifiedResponse resp = buildTextResponse("msg_2", "claude-sonnet-4-6", "blocked", "content_filter");
        @SuppressWarnings("unchecked")
        Map<String, Object> encoded = (Map<String, Object>) anthropicAdapter.encodeResponse(resp);
        assertEquals("refusal", encoded.get("stop_reason"));
    }

    @Test
    @DisplayName("OpenAiResponsesProtocolAdapter: 分片 signature_delta 拼接、thinking->text 块关闭、reasoning summary 不误关与非流式 annotations/fc_ 前缀")
    void responsesAdapter_enhancements() throws Exception {
        // 1. reasoning 仅传 summary 不应把 enabled 置为 false
        Map<String, Object> rawReq = Map.of(
                "model", "o3",
                "input", List.of(Map.of(
                        "role", "user",
                        "content", List.of(Map.of(
                                "type", "input_file",
                                "filename", "report.pdf",
                                "file_data", "data:application/pdf;base64,JVBERi0="
                        ))
                )),
                "reasoning", Map.of("summary", "detailed")
        );
        UnifiedRequest parsed = responsesAdapter.parse(rawReq);
        assertNotNull(parsed.getGenerationConfig().getReasoning());
        assertNotEquals(Boolean.FALSE, parsed.getGenerationConfig().getReasoning().getEnabled());
        assertEquals("detailed", parsed.getGenerationConfig().getReasoning().getSummary());
        UnifiedPart filePart = parsed.getMessages().get(0).getParts().get(0);
        assertEquals(UnifiedPart.TYPE_FILE, filePart.getType());
        assertEquals("report.pdf", filePart.getFileName());

        // 2. 流式多片 signature_delta 拼接 + reasoning 切换到 text 时关闭 reasoning item
        StreamEncodeContext ctx = new StreamEncodeContext("resp_1", 1700000000L, "o3");
        List<EncodedEvent> allFrames = new ArrayList<>();
        allFrames.addAll(responsesAdapter.initialStreamEvents(ctx));

        allFrames.addAll(responsesAdapter.encodeStreamEvent(UnifiedStreamEvent.thinkingDelta("step 1"), ctx));

        UnifiedStreamEvent sig1 = new UnifiedStreamEvent();
        sig1.setType("signature_delta");
        sig1.setContentBlock(Map.of("signature", "sig_part_1_"));
        allFrames.addAll(responsesAdapter.encodeStreamEvent(sig1, ctx));

        UnifiedStreamEvent sig2 = new UnifiedStreamEvent();
        sig2.setType("signature_delta");
        sig2.setContentBlock(Map.of("signature", "sig_part_2"));
        allFrames.addAll(responsesAdapter.encodeStreamEvent(sig2, ctx));

        allFrames.addAll(responsesAdapter.encodeStreamEvent(UnifiedStreamEvent.textDelta("final answer"), ctx));
        allFrames.addAll(responsesAdapter.encodeStreamEvent(UnifiedStreamEvent.done("stop"), ctx));

        JsonNode reasoningDone = allFrames.stream()
                .filter(f -> "response.output_item.done".equals(f.eventName()))
                .map(f -> {
                    try { return mapper.readTree(f.data()); } catch (Exception e) { throw new RuntimeException(e); }
                })
                .filter(n -> "reasoning".equals(n.path("item").path("type").asText()))
                .findFirst()
                .orElseThrow();
        String encrypted = reasoningDone.path("item").path("encrypted_content").asText();
        assertEquals(ThinkingSignatureEnvelope.encode(ThinkingSignatureEnvelope.KIND_THINKING, "sig_part_1_sig_part_2"), encrypted);

        // 3. 非流式响应包含 annotations: [] 且 function_call id 规范化 fc_ 前缀
        UnifiedResponse resp = buildTextResponse("resp_2", "gpt-5", "hi", "tool_calls");
        UnifiedToolCall tc = new UnifiedToolCall();
        tc.setId("call_123");
        tc.setToolName("get_weather");
        tc.setArgumentsJson("{\"city\":\"SH\"}");
        resp.getOutputs().get(0).setToolCalls(List.of(tc));

        @SuppressWarnings("unchecked")
        Map<String, Object> encoded = (Map<String, Object>) responsesAdapter.encodeResponse(resp);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> output = (List<Map<String, Object>>) encoded.get("output");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> msgContent = (List<Map<String, Object>>) output.get(0).get("content");
        assertTrue(msgContent.get(0).containsKey("annotations"));
        assertEquals("fc_call_123", output.get(1).get("id"));
        assertEquals("call_123", output.get(1).get("call_id"));
    }

    @Test
    @DisplayName("GeminiProtocolAdapter: snake_case 兼容、response_schema 同步到顶层 responseFormat、非图片 inline_data 转 TYPE_FILE 及 refusal -> SAFETY")
    void geminiAdapter_enhancements() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("model", "gemini-2.5-pro");
        raw.put("system_instruction", Map.of("parts", List.of(Map.of("text", "be concise"))));
        raw.put("generation_config", Map.of(
                "max_output_tokens", 512,
                "response_mime_type", "application/json",
                "response_schema", Map.of("type", "OBJECT", "properties", Map.of("a", Map.of("type", "STRING")))
        ));
        raw.put("contents", List.of(Map.of(
                "role", "user",
                "parts", List.of(Map.of(
                        "inline_data", Map.of("mime_type", "application/pdf", "data", "JVBERi0=")
                ))
        )));

        UnifiedRequest parsed = geminiAdapter.parse(raw);
        assertEquals("be concise", parsed.getSystemPrompt());
        assertEquals(512, parsed.getGenerationConfig().getMaxOutputTokens());
        assertNotNull(parsed.getResponseFormat(), "responseFormat must be synced to top-level UnifiedRequest");
        assertEquals("json_schema", parsed.getResponseFormat().getType());
        assertNotNull(parsed.getResponseFormat().getSchema());

        UnifiedPart filePart = parsed.getMessages().get(0).getParts().get(0);
        assertEquals(UnifiedPart.TYPE_FILE, filePart.getType());
        assertEquals("application/pdf", filePart.getFileMimeType());
        assertEquals("JVBERi0=", filePart.getBase64Data());

        UnifiedResponse resp = buildTextResponse("gem_1", "gemini-2.5-pro", "", "refusal");
        @SuppressWarnings("unchecked")
        Map<String, Object> encoded = (Map<String, Object>) geminiAdapter.encodeResponse(resp);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) encoded.get("candidates");
        assertEquals("SAFETY", candidates.get(0).get("finishReason"));
        assertEquals(ProtocolType.GEMINI, geminiAdapter.getProtocolType());
    }

    private static UnifiedResponse buildTextResponse(String id, String model, String text, String finishReason) {
        UnifiedPart part = new UnifiedPart();
        part.setType(UnifiedPart.TYPE_TEXT);
        part.setText(text);
        UnifiedOutput out = new UnifiedOutput();
        out.setRole("assistant");
        out.setParts(List.of(part));
        UnifiedResponse resp = new UnifiedResponse();
        resp.setId(id);
        resp.setModel(model);
        resp.setFinishReason(finishReason);
        resp.setOutputs(List.of(out));
        return resp;
    }
}
