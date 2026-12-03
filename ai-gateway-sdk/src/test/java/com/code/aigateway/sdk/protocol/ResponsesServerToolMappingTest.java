package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.model.UnifiedMessage;
import com.code.aigateway.sdk.model.UnifiedOutput;
import com.code.aigateway.sdk.model.UnifiedPart;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedResponse;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Responses 内置工具 ↔ Anthropic 服务端工具块 */
class ResponsesServerToolMappingTest {

    private final OpenAiResponsesProtocolAdapter adapter = new OpenAiResponsesProtocolAdapter(new ObjectMapper());

    @Test
    @DisplayName("tools 中的 web_search / code_interpreter 映射为服务端工具类别")
    void toolsMapToServerCategories() {
        UnifiedRequest request = adapter.parse(Map.of("model", "m", "input", "hi", "tools", List.of(
                Map.of("type", "web_search"),
                Map.of("type", "code_interpreter", "container", Map.of("type", "auto")),
                Map.of("type", "function", "name", "f", "parameters", Map.of("type", "object")))));

        assertThat(request.getTools()).extracting(com.code.aigateway.sdk.model.UnifiedTool::getToolCategory)
                .containsExactly("server_web_search", "server_code_execution", null);
    }

    @Test
    @DisplayName("input 中的 web_search_call → server_tool_use + web_search_tool_result 块")
    void webSearchCallBecomesServerToolParts() {
        UnifiedRequest request = adapter.parse(Map.of("model", "m", "input", List.of(Map.of(
                "type", "web_search_call", "id", "ws_1", "status", "completed",
                "action", Map.of("type", "search", "query", "latest news")))));

        UnifiedMessage assistant = request.getMessages().get(0);
        assertThat(assistant.getParts()).hasSize(2);
        UnifiedPart use = assistant.getParts().get(0);
        assertThat(use.getType()).isEqualTo(UnifiedPart.TYPE_SERVER_TOOL_USE);
        assertThat(use.getAttributes()).containsEntry("name", "web_search").containsEntry("id", "ws_1");
        assertThat((Map<String, Object>) use.getAttributes().get("input")).containsEntry("query", "latest news");
        UnifiedPart result = assistant.getParts().get(1);
        assertThat(result.getType()).isEqualTo(UnifiedPart.TYPE_WEB_SEARCH_TOOL_RESULT);
        assertThat(result.getAttributes()).containsEntry("tool_use_id", "ws_1");
    }

    @Test
    @DisplayName("Anthropic server_tool_use 块编码为 web_search_call output item")
    void serverToolUseEncodesAsWebSearchCall() {
        UnifiedPart use = new UnifiedPart();
        use.setType(UnifiedPart.TYPE_SERVER_TOOL_USE);
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("type", "server_tool_use");
        attrs.put("id", "srvtoolu_1");
        attrs.put("name", "web_search");
        attrs.put("input", Map.of("query", "weather"));
        use.setAttributes(attrs);
        UnifiedPart result = new UnifiedPart();
        result.setType(UnifiedPart.TYPE_WEB_SEARCH_TOOL_RESULT);
        result.setAttributes(Map.of("type", "web_search_tool_result", "tool_use_id", "srvtoolu_1"));
        UnifiedPart text = new UnifiedPart();
        text.setType("text");
        text.setText("Sunny");
        UnifiedOutput output = new UnifiedOutput();
        output.setParts(List.of(text, use, result));
        UnifiedResponse response = new UnifiedResponse();
        response.setId("resp-1");
        response.setModel("claude");
        response.setOutputs(List.of(output));

        @SuppressWarnings("unchecked")
        Map<String, Object> encoded = (Map<String, Object>) adapter.encodeResponse(response);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) encoded.get("output");
        assertThat(items).hasSize(2);
        assertThat(items.get(0)).containsEntry("type", "web_search_call").containsEntry("id", "srvtoolu_1");
        assertThat((Map<String, Object>) items.get(0).get("action")).containsEntry("query", "weather");
        assertThat(items.get(1)).containsEntry("type", "message");
    }

    @Test
    @DisplayName("流式 server_tool_use 块 → output_item.added/done(web_search_call)")
    void streamServerToolCall() {
        StreamEncodeContext ctx = new StreamEncodeContext("resp-2", 1L, "claude");
        UnifiedStreamEvent block = new UnifiedStreamEvent();
        block.setType(UnifiedStreamEvent.TYPE_CONTENT_BLOCK);
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("type", "server_tool_use");
        content.put("id", "srvtoolu_2");
        content.put("name", "web_search");
        content.put("input", Map.of("query", "q"));
        block.setContentBlock(content);

        List<EncodedEvent> events = adapter.encodeStreamEvent(block, ctx);

        assertThat(events).extracting(EncodedEvent::eventName)
                .containsSubsequence("response.created", "response.output_item.added", "response.output_item.done");
        assertThat(events.get(events.size() - 1).data()).contains("\"web_search_call\"").contains("srvtoolu_2").contains("\"q\"");
    }
}

class ResponsesRefusalMappingTest {

    private final OpenAiResponsesProtocolAdapter adapter = new OpenAiResponsesProtocolAdapter(new ObjectMapper());

    @Test
    @DisplayName("input 中的 refusal part 解析为带标记的文本，可跨协议回放")
    void refusalInputBecomesMarkedText() {
        UnifiedRequest request = adapter.parse(Map.of("model", "m", "input", List.of(Map.of(
                "type", "message", "role", "assistant",
                "content", List.of(Map.of("type", "refusal", "refusal", "I cannot help with that"))))));

        UnifiedPart part = request.getMessages().get(0).getParts().get(0);
        assertThat(part.getType()).isEqualTo("text");
        assertThat(part.getText()).isEqualTo("I cannot help with that");
        assertThat(part.getAttributes()).containsEntry("refusal", Boolean.TRUE);
    }

    @Test
    @DisplayName("带 refusal 标记的文本编码为 refusal content part")
    void markedTextEncodesAsRefusal() {
        UnifiedPart refusal = new UnifiedPart();
        refusal.setType("text");
        refusal.setText("Sorry, no");
        refusal.setAttributes(Map.of("refusal", Boolean.TRUE));
        UnifiedPart text = new UnifiedPart();
        text.setType("text");
        text.setText("But here is context");
        UnifiedOutput output = new UnifiedOutput();
        output.setParts(List.of(refusal, text));
        UnifiedResponse response = new UnifiedResponse();
        response.setId("resp-r");
        response.setModel("gpt");
        response.setFinishReason("content_filter");
        response.setOutputs(List.of(output));

        @SuppressWarnings("unchecked")
        Map<String, Object> encoded = (Map<String, Object>) adapter.encodeResponse(response);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) encoded.get("output");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> content = (List<Map<String, Object>>) items.get(0).get("content");
        assertThat(content).hasSize(2);
        assertThat(content.get(0)).containsEntry("type", "refusal").containsEntry("refusal", "Sorry, no");
        assertThat(content.get(1)).containsEntry("type", "output_text").containsEntry("text", "But here is context");
    }
}
