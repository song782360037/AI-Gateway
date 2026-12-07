package com.code.aigateway.core.protocol;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 同协议回放前的原生历史修复测试。
 */
class NativeHistoryRepairTest {

    // ==================== OpenAI Chat ====================

    @Test
    void chat_dropsOrphanToolResultAndCompletesUnansweredCall() {
        List<Object> messages = new ArrayList<>(List.of(
                Map.of("role", "user", "content", "hi"),
                Map.of("role", "assistant", "content", "", "tool_calls", List.of(
                        Map.of("id", "call_a", "type", "function", "function", Map.of("name", "f", "arguments", "{}")))),
                Map.of("role", "tool", "tool_call_id", "call_ghost", "content", "孤儿结果"),
                Map.of("role", "user", "content", "继续")));

        Object repaired = NativeHistoryRepair.repairChatMessages(messages);

        assertThat(repaired).isInstanceOf(List.class);
        List<?> result = (List<?>) repaired;
        assertThat(result).hasSize(4);
        assertThat(((Map<?, ?>) result.get(2)).get("tool_call_id")).isEqualTo("call_a");
        assertThat(((Map<?, ?>) result.get(2)).get("content"))
                .isEqualTo(NativeHistoryRepair.INTERRUPTED_TOOL_RESULT);
        assertThat(((Map<?, ?>) result.get(3)).get("role")).isEqualTo("user");
    }

    @Test
    void chat_returnsSameInstanceWhenNothingToRepair() {
        List<Object> messages = List.of(
                Map.of("role", "user", "content", "hi"),
                Map.of("role", "assistant", "content", "ok"));

        assertThat(NativeHistoryRepair.repairChatMessages(messages)).isSameAs(messages);
    }

    @Test
    void chat_hoistsToolMessageMediaIntoFollowingUserMessage() {
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("role", "tool");
        tool.put("tool_call_id", "call_a");
        tool.put("content", List.of(
                Map.of("type", "text", "text", "截图完成"),
                Map.of("type", "image_url", "image_url", Map.of("url", "data:image/png;base64,AAA"))));
        List<Object> messages = new ArrayList<>(List.of(
                Map.of("role", "assistant", "content", "", "tool_calls", List.of(
                        Map.of("id", "call_a", "type", "function", "function", Map.of("name", "shot", "arguments", "{}")))),
                tool));

        List<?> result = (List<?>) NativeHistoryRepair.repairChatMessages(messages);

        assertThat(result).hasSize(3);
        Map<?, ?> repairedTool = (Map<?, ?>) result.get(1);
        assertThat(repairedTool.get("content")).isInstanceOf(List.class);
        assertThat(((List<?>) repairedTool.get("content"))).hasSize(2);
        assertThat(((Map<?, ?>) ((List<?>) repairedTool.get("content")).get(1)).get("text"))
                .isEqualTo(NativeHistoryRepair.TOOL_RESULT_IMAGE_NOTE);
        Map<?, ?> hoisted = (Map<?, ?>) result.get(2);
        assertThat(hoisted.get("role")).isEqualTo("user");
        assertThat(((Map<?, ?>) ((List<?>) hoisted.get("content")).get(0)).get("text"))
                .isEqualTo("[Image returned by tool call call_a]");
        assertThat(((Map<?, ?>) ((List<?>) hoisted.get("content")).get(1)).get("type")).isEqualTo("image_url");
    }

    // ==================== Anthropic ====================

    @Test
    void anthropic_dropsOrphanToolResultAndKeepsToolResultsFirst() {
        Map<String, Object> assistant = new LinkedHashMap<>();
        assistant.put("role", "assistant");
        assistant.put("content", List.of(
                Map.of("type", "tool_use", "id", "toolu_a", "name", "f", "input", Map.of())));
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("role", "user");
        user.put("content", List.of(
                Map.of("type", "text", "text", "说明"),
                Map.of("type", "tool_result", "tool_use_id", "toolu_ghost", "content", "孤儿"),
                Map.of("type", "tool_result", "tool_use_id", "toolu_a", "content", "结果")));

        List<?> result = (List<?>) NativeHistoryRepair.repairAnthropicMessages(List.of(assistant, user));

        assertThat(result).hasSize(2);
        List<?> blocks = (List<?>) ((Map<?, ?>) result.get(1)).get("content");
        assertThat(blocks).hasSize(2);
        assertThat(((Map<?, ?>) blocks.get(0)).get("type")).isEqualTo("tool_result");
        assertThat(((Map<?, ?>) blocks.get(0)).get("tool_use_id")).isEqualTo("toolu_a");
        assertThat(((Map<?, ?>) blocks.get(1)).get("type")).isEqualTo("text");
    }

    @Test
    void anthropic_completesUnansweredToolUseWithErrorResult() {
        Map<String, Object> assistant = new LinkedHashMap<>();
        assistant.put("role", "assistant");
        assistant.put("content", List.of(
                Map.of("type", "tool_use", "id", "toolu_a", "name", "f", "input", Map.of())));

        List<?> result = (List<?>) NativeHistoryRepair.repairAnthropicMessages(List.of(assistant));

        assertThat(result).hasSize(2);
        Map<?, ?> placeholder = (Map<?, ?>) result.get(1);
        assertThat(placeholder.get("role")).isEqualTo("user");
        List<?> blocks = (List<?>) placeholder.get("content");
        assertThat(blocks).hasSize(1);
        assertThat(((Map<?, ?>) blocks.get(0)).get("tool_use_id")).isEqualTo("toolu_a");
        assertThat(((Map<?, ?>) blocks.get(0)).get("is_error")).isEqualTo(true);
    }

    @Test
    void anthropic_returnsSameInstanceWhenNothingToRepair() {
        List<Object> messages = List.of(
                Map.of("role", "user", "content", "hi"),
                Map.of("role", "assistant", "content", List.of(Map.of("type", "text", "text", "ok"))));

        assertThat(NativeHistoryRepair.repairAnthropicMessages(messages)).isSameAs(messages);
    }

    // ==================== Gemini ====================

    @Test
    void gemini_injectsPlaceholderSignatureAndCompletesUnansweredCall() {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("role", "model");
        model.put("parts", List.of(Map.of("functionCall", Map.of("name", "get_weather", "args", Map.of()))));

        List<?> result = (List<?>) NativeHistoryRepair.repairGeminiContents(
                List.of(model), true, "skip_thought_signature_validator");

        assertThat(result).hasSize(2);
        List<?> parts = (List<?>) ((Map<?, ?>) result.get(0)).get("parts");
        assertThat(((Map<?, ?>) parts.get(0)).get("thoughtSignature")).isEqualTo("skip_thought_signature_validator");
        Map<?, ?> placeholder = (Map<?, ?>) ((List<?>) ((Map<?, ?>) result.get(1)).get("parts")).get(0);
        assertThat(((Map<?, ?>) placeholder.get("functionResponse")).get("name")).isEqualTo("get_weather");
    }

    @Test
    void gemini_keepsClientSignatureAndMatchedResponse() {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("role", "model");
        model.put("parts", List.of(Map.of("functionCall", Map.of("name", "f", "args", Map.of()),
                "thoughtSignature", "real-signature")));
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("role", "user");
        user.put("parts", List.of(Map.of("functionResponse", Map.of("name", "f", "response", Map.of("temp", 25)))));
        List<Object> contents = List.of(model, user);

        Object repaired = NativeHistoryRepair.repairGeminiContents(contents, true, "skip");

        assertThat(repaired).isSameAs(contents);
    }

    @Test
    void gemini_dropsOrphanFunctionResponse() {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("role", "model");
        model.put("parts", List.of(Map.of("text", "ok")));
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("role", "user");
        user.put("parts", List.of(
                Map.of("functionResponse", Map.of("name", "ghost", "response", Map.of())),
                Map.of("text", "继续")));

        List<?> result = (List<?>) NativeHistoryRepair.repairGeminiContents(List.of(model, user), false, "skip");

        List<?> parts = (List<?>) ((Map<?, ?>) result.get(1)).get("parts");
        assertThat(parts).hasSize(1);
        assertThat(((Map<?, ?>) parts.get(0)).get("text")).isEqualTo("继续");
    }

    // ==================== OpenAI Responses ====================

    @Test
    void responses_dropsOrphanOutputAndCompletesUnansweredCall() {
        List<Object> input = new ArrayList<>(List.of(
                Map.of("type", "function_call", "call_id", "call_a", "name", "f", "arguments", "{}"),
                Map.of("type", "function_call_output", "call_id", "call_ghost", "output", "孤儿"),
                Map.of("type", "function_call", "call_id", "call_b", "name", "g", "arguments", "{}"),
                Map.of("type", "function_call_output", "call_id", "call_b", "output", "ok")));

        List<?> result = (List<?>) NativeHistoryRepair.repairResponsesInput(input);

        assertThat(result).hasSize(4);
        assertThat(((Map<?, ?>) result.get(0)).get("call_id")).isEqualTo("call_a");
        assertThat(((Map<?, ?>) result.get(1)).get("type")).isEqualTo("function_call_output");
        assertThat(((Map<?, ?>) result.get(1)).get("call_id")).isEqualTo("call_a");
        assertThat(((Map<?, ?>) result.get(1)).get("output"))
                .isEqualTo(NativeHistoryRepair.INTERRUPTED_TOOL_RESULT);
        assertThat(((Map<?, ?>) result.get(2)).get("call_id")).isEqualTo("call_b");
        assertThat(((Map<?, ?>) result.get(3)).get("call_id")).isEqualTo("call_b");
    }

    @Test
    void responses_returnsSameInstanceWhenNothingToRepair() {
        List<Object> input = List.of(
                Map.of("type", "message", "role", "user", "content", List.of(Map.of("type", "input_text", "text", "hi"))),
                Map.of("type", "function_call", "call_id", "call_a", "name", "f", "arguments", "{}"),
                Map.of("type", "function_call_output", "call_id", "call_a", "output", "ok"));

        assertThat(NativeHistoryRepair.repairResponsesInput(input)).isSameAs(input);
    }
}
