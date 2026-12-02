package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.model.UnifiedGenerationConfig;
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
 * Anthropic 入站：顶层 output_config.effort 与 tool_choice=none。
 */
class AnthropicEffortAndToolChoiceParseTest {

    private final AnthropicProtocolAdapter adapter = new AnthropicProtocolAdapter(new ObjectMapper());

    private UnifiedRequest parse(Map<String, ?> extra) {
        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("model", "claude-sonnet-4-6");
        request.put("max_tokens", 1024);
        request.put("messages", List.of(Map.of("role", "user", "content", "hi")));
        request.putAll(extra);
        return adapter.parse(request);
    }

    @Test
    void topLevelEffortEnablesReasoningWithoutThinkingBlock() {
        UnifiedGenerationConfig config = parse(Map.of("output_config", Map.of("effort", "high"))).getGenerationConfig();

        assertTrue(config.getReasoning().getEnabled());
        assertEquals("high", config.getReasoning().getEffort());
        assertNull(config.getReasoning().getBudgetTokens());
    }

    @Test
    void topLevelEffortIsIgnoredWhenThinkingIsDisabled() {
        UnifiedGenerationConfig config = parse(Map.of(
                "thinking", Map.of("type", "disabled"),
                "output_config", Map.of("effort", "high"))).getGenerationConfig();

        assertFalse(config.getReasoning().getEnabled());
        assertNull(config.getReasoning().getEffort());
    }

    @Test
    void topLevelEffortWinsOverBudgetOnlyAsEffortField() {
        UnifiedGenerationConfig config = parse(Map.of(
                "thinking", Map.of("type", "enabled", "budget_tokens", 5000),
                "output_config", Map.of("effort", "low"))).getGenerationConfig();

        assertTrue(config.getReasoning().getEnabled());
        assertEquals("low", config.getReasoning().getEffort());
        assertEquals(5000, config.getReasoning().getBudgetTokens());
    }

    @Test
    void toolChoiceNoneIsAccepted() {
        UnifiedRequest request = parse(Map.of("tool_choice", "none"));

        assertEquals("none", request.getToolChoice().getType());
    }
}
