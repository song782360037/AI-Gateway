package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.model.UnifiedGenerationConfig;
import com.code.aigateway.sdk.model.UnifiedReasoningConfig;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gemini 入站 thinkingConfig 解析：REST 规范使用 camelCase，同时兼容 snake_case 变体。
 */
class GeminiThinkingConfigParseTest {

    private final GeminiProtocolAdapter adapter = new GeminiProtocolAdapter(new ObjectMapper());

    private UnifiedReasoningConfig parseReasoning(Map<String, ?> generationConfig) {
        UnifiedRequest request = adapter.parse(Map.of(
                "model", "gemini-2.5-flash",
                "contents", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", "hi")))),
                "generationConfig", generationConfig));
        UnifiedGenerationConfig config = request.getGenerationConfig();
        return config == null ? null : config.getReasoning();
    }

    @Test
    void camelCaseZeroBudgetDisablesThinking() {
        UnifiedReasoningConfig reasoning = parseReasoning(Map.of("thinkingConfig", Map.of("thinkingBudget", 0)));

        // 显式关闭不能因为存在 thinkingConfig 对象而被反向开启
        assertFalse(reasoning.getEnabled());
        assertNull(reasoning.getEffort());
    }

    @Test
    void camelCaseBudgetAndIncludeThoughtsAreRead() {
        UnifiedReasoningConfig reasoning = parseReasoning(Map.of(
                "thinkingConfig", Map.of("thinkingBudget", 4096, "includeThoughts", true)));

        assertTrue(reasoning.getEnabled());
        assertEquals(4096, reasoning.getBudgetTokens());
        assertEquals("auto", reasoning.getSummary());
    }

    @Test
    void camelCaseThinkingLevelMapsToEffort() {
        UnifiedReasoningConfig reasoning = parseReasoning(Map.of("thinkingConfig", Map.of("thinkingLevel", "high")));

        assertTrue(reasoning.getEnabled());
        assertEquals("high", reasoning.getEffort());
        assertNull(reasoning.getBudgetTokens());
    }

    @Test
    void thinkingModeIsNormalizedIntoEffortSpace() {
        assertEquals("low", parseReasoning(Map.of("thinkingConfig", Map.of("thinkingMode", "minimal"))).getEffort());
        assertEquals("high", parseReasoning(Map.of("thinkingConfig", Map.of("thinkingMode", "thinking"))).getEffort());
    }

    @Test
    void snakeCaseVariantsStillWork() {
        UnifiedReasoningConfig reasoning = parseReasoning(Map.of(
                "thinkingConfig", Map.of("thinking_budget", 2048, "include_thoughts", false)));

        assertTrue(reasoning.getEnabled());
        assertEquals(2048, reasoning.getBudgetTokens());
    }

    @Test
    void toolConfigValidatedModeBehavesLikeAuto() {
        UnifiedRequest request = adapter.parse(Map.of(
                "model", "gemini-2.5-flash",
                "contents", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", "hi")))),
                "toolConfig", Map.of("functionCallingConfig", Map.of("mode", "VALIDATED"))));

        assertEquals("auto", request.getToolChoice().getType());
    }
}
