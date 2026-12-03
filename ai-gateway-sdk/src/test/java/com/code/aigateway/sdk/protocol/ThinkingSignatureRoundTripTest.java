package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.model.UnifiedMessage;
import com.code.aigateway.sdk.model.UnifiedOutput;
import com.code.aigateway.sdk.model.UnifiedPart;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedResponse;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Anthropic thinking 签名 ↔ Responses reasoning.encrypted_content 往返 */
class ThinkingSignatureRoundTripTest {

    private final OpenAiResponsesProtocolAdapter adapter = new OpenAiResponsesProtocolAdapter(new ObjectMapper());

    @Nested
    @DisplayName("信封编解码")
    class Envelope {

        @Test
        void roundTrips() {
            String value = ThinkingSignatureEnvelope.encode(ThinkingSignatureEnvelope.KIND_THINKING, "sig-中文+/=");
            ThinkingSignatureEnvelope.Decoded decoded = ThinkingSignatureEnvelope.decode(value);
            assertThat(decoded.kind()).isEqualTo("thinking");
            assertThat(decoded.payload()).isEqualTo("sig-中文+/=");
            assertThat(decoded.redacted()).isFalse();
        }

        @Test
        void rejectsForeignValues() {
            assertThat(ThinkingSignatureEnvelope.decode(null)).isNull();
            assertThat(ThinkingSignatureEnvelope.decode("gAAAAABopenai-opaque")).isNull();
            assertThat(ThinkingSignatureEnvelope.decode("anthropic-v1:thinking:not-base64!!")).isNull();
        }
    }

    @Test
    @DisplayName("Anthropic 上游的签名 thinking 编码为带 encrypted_content 的 reasoning item，解析后恢复 signature")
    void signedThinkingRoundTrip() {
        UnifiedPart thinking = new UnifiedPart();
        thinking.setType("thinking");
        thinking.setText("先想一下");
        thinking.setAttributes(new LinkedHashMap<>(Map.of("anthropic_type", "thinking", "signature", "SIG==1")));
        UnifiedPart text = new UnifiedPart();
        text.setType("text");
        text.setText("答案");
        UnifiedOutput output = new UnifiedOutput();
        output.setParts(List.of(thinking, text));
        UnifiedResponse response = new UnifiedResponse();
        response.setId("resp-1");
        response.setModel("claude");
        output.setParts(List.of(thinking, text));
        response.setOutputs(List.of(output));

        @SuppressWarnings("unchecked") Map<String, Object> encoded = (Map<String, Object>) adapter.encodeResponse(response);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) encoded.get("output");
        assertThat(items).hasSize(2);
        assertThat(items.get(0)).containsEntry("type", "reasoning");
        String encrypted = (String) items.get(0).get("encrypted_content");
        assertThat(encrypted).startsWith("anthropic-v1:thinking:");
        assertThat(items.get(1)).containsEntry("type", "message");

        // 客户端把该 output 作为 input 回放
        UnifiedRequest parsed = adapter.parse(Map.of("model", "claude", "input", items));
        UnifiedPart replayed = parsed.getMessages().get(0).getParts().get(0);
        assertThat(replayed.getType()).isEqualTo("thinking");
        assertThat(replayed.getAttributes()).containsEntry("signature", "SIG==1").containsEntry("anthropic_type", "thinking");
        assertThat(replayed.getText()).isEqualTo("先想一下");
    }

    @Test
    @DisplayName("redacted_thinking 的 data 同样经由 encrypted_content 往返")
    void redactedThinkingRoundTrip() {
        UnifiedPart thinking = new UnifiedPart();
        thinking.setType("thinking");
        thinking.setAttributes(new LinkedHashMap<>(Map.of("anthropic_type", "redacted_thinking", "data", "opaque-blob")));
        UnifiedOutput output = new UnifiedOutput();
        output.setParts(List.of(thinking));
        UnifiedResponse response = new UnifiedResponse();
        response.setId("resp-2");
        response.setModel("claude");
        response.setOutputs(List.of(output));

        @SuppressWarnings("unchecked") Map<String, Object> encoded = (Map<String, Object>) adapter.encodeResponse(response);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) encoded.get("output");
        assertThat(items.get(0).get("encrypted_content")).asString().startsWith("anthropic-v1:redacted_thinking:");

        UnifiedRequest parsed = adapter.parse(Map.of("model", "claude", "input", items));
        assertThat(parsed.getMessages().get(0).getParts().get(0).getAttributes())
                .containsEntry("anthropic_type", "redacted_thinking").containsEntry("data", "opaque-blob");
    }

    @Test
    @DisplayName("OpenAI 自己的 encrypted_content 不会被误当作 Anthropic 签名")
    void foreignEncryptedContentIsIgnored() {
        UnifiedRequest parsed = adapter.parse(Map.of("model", "o", "input", List.of(Map.of(
                "type", "reasoning", "id", "rs_1", "summary", List.of(), "encrypted_content", "gAAAAABopaque"))));

        UnifiedPart part = parsed.getMessages().get(0).getParts().get(0);
        assertThat(part.getAttributes()).doesNotContainKey("signature").doesNotContainKey("anthropic_type");
        assertThat(part.getAttributes()).containsKey("responses_reasoning");
    }

    @Test
    @DisplayName("流式：signature_delta 把签名写入当前 reasoning item，output_item.done 携带 encrypted_content")
    void streamSignatureDelta() {
        StreamEncodeContext ctx = new StreamEncodeContext("resp-3", 1700000000L, "claude");
        adapter.encodeStreamEvent(UnifiedStreamEvent.thinkingDelta("思考中"), ctx);
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("signature", "SIG-9");
        UnifiedStreamEvent signature = new UnifiedStreamEvent();
        signature.setType("signature_delta");
        signature.setContentBlock(block);

        List<EncodedEvent> events = adapter.encodeStreamEvent(signature, ctx);

        assertThat(events).isEmpty();
        // 关闭 reasoning 块后 output_item.done 中的 item 应带 encrypted_content
        List<EncodedEvent> done = adapter.encodeStreamEvent(UnifiedStreamEvent.toolCall("fc_1", "lookup", null), ctx);
        EncodedEvent itemDone = done.stream().filter(e -> "response.output_item.done".equals(e.eventName()))
                .findFirst().orElseThrow();
        Map<String, Object> item;
        try {
            item = new ObjectMapper().readValue(itemDone.data(), new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
            });
            item = (Map<String, Object>) item.get("item");
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        assertThat(item).containsEntry("type", "reasoning");
        assertThat(item.get("encrypted_content")).asString().startsWith("anthropic-v1:thinking:");
        assertThat(ThinkingSignatureEnvelope.decode((String) item.get("encrypted_content")).payload()).isEqualTo("SIG-9");
    }
}
