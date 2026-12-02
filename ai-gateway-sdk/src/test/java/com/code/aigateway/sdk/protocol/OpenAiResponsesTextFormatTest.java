package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedResponseFormat;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenAI Responses 入站：text.format（结构化输出）映射为统一的 responseFormat。
 */
class OpenAiResponsesTextFormatTest {

    private final OpenAiResponsesProtocolAdapter adapter = new OpenAiResponsesProtocolAdapter(new ObjectMapper());

    @Test
    void jsonSchemaFormatIsParsedIntoResponseFormat() {
        UnifiedRequest request = adapter.parse(Map.of(
                "model", "gpt-x",
                "input", "hi",
                "text", Map.of("format", Map.of(
                        "type", "json_schema",
                        "name", "answer",
                        "strict", true,
                        "description", "structured answer",
                        "schema", Map.of("type", "object")))));

        UnifiedResponseFormat format = request.getResponseFormat();
        assertEquals("json_schema", format.getType());
        assertEquals("answer", format.getName());
        assertEquals(true, format.getStrict());
        assertEquals("structured answer", format.getDescription());
        assertEquals("object", format.getSchema().get("type"));
    }

    @Test
    void jsonObjectFormatIsParsed() {
        UnifiedRequest request = adapter.parse(Map.of(
                "model", "gpt-x", "input", "hi", "text", Map.of("format", Map.of("type", "json_object"))));

        assertEquals("json_object", request.getResponseFormat().getType());
    }

    @Test
    void plainTextFormatAndVerbosityDoNotProduceResponseFormat() {
        UnifiedRequest request = adapter.parse(Map.of(
                "model", "gpt-x", "input", "hi",
                "text", Map.of("format", Map.of("type", "text"), "verbosity", "low")));

        assertNull(request.getResponseFormat());
        assertTrue(request.getMessages().size() == 1);
    }
}
