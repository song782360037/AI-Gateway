package com.code.aigateway.core.protocol;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("ToolSchemaSanitizer 跨协议清洗增强测试")
class ToolSchemaSanitizerEnhancementTest {

    @Test
    @DisplayName("不误删 properties 下与 Schema 关键字同名的用户业务参数（如 additionalProperties / $id / default）")
    @SuppressWarnings("unchecked")
    void shouldPreserveUserPropertiesNamedLikeSchemaKeywords() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("additionalProperties", Map.of("type", "string", "description", "business param"));
        props.put("$id", Map.of("type", "string"));
        props.put("default", Map.of("type", "boolean"));

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("$schema", "https://json-schema.org/draft/2020-12/schema");
        schema.put("type", "object");
        schema.put("additionalProperties", false);
        schema.put("properties", props);

        Map<String, Object> geminiCleaned = ToolSchemaSanitizer.sanitize(schema, ToolSchemaSanitizer.Target.GEMINI);
        assertFalse(geminiCleaned.containsKey("$schema"));
        assertFalse(geminiCleaned.containsKey("additionalProperties"));
        Map<String, Object> cleanedProps = (Map<String, Object>) geminiCleaned.get("properties");
        assertTrue(cleanedProps.containsKey("additionalProperties"), "user param named additionalProperties must stay");
        assertTrue(cleanedProps.containsKey("$id"), "user param named $id must stay");
        assertTrue(cleanedProps.containsKey("default"), "user param named default must stay");
    }

    @Test
    @DisplayName("Anthropic strict=true 保留 additionalProperties: false，根节点自动补 type: object，allOf 取 required 并集而 oneOf 取交集")
    @SuppressWarnings("unchecked")
    void anthropicStrictAndCombinators() {
        Map<String, Object> strictSchema = Map.of(
                "additionalProperties", false,
                "properties", Map.of("city", Map.of("type", "string"))
        );
        Map<String, Object> strictResult = ToolSchemaSanitizer.sanitize(strictSchema, ToolSchemaSanitizer.Target.ANTHROPIC, true);
        assertEquals("object", strictResult.get("type"));
        assertEquals(Boolean.FALSE, strictResult.get("additionalProperties"));

        Map<String, Object> allOfSchema = Map.of(
                "allOf", List.of(
                        Map.of("type", "object", "properties", Map.of("a", Map.of("type", "string")), "required", List.of("a")),
                        Map.of("type", "object", "properties", Map.of("b", Map.of("type", "integer")), "required", List.of("b"))
                )
        );
        Map<String, Object> allOfResult = ToolSchemaSanitizer.sanitize(allOfSchema, ToolSchemaSanitizer.Target.ANTHROPIC);
        List<String> allOfRequired = (List<String>) allOfResult.get("required");
        assertTrue(allOfRequired.containsAll(List.of("a", "b")), "allOf should union required fields");

        Map<String, Object> oneOfSchema = Map.of(
                "oneOf", List.of(
                        Map.of("type", "object", "properties", Map.of("a", Map.of("type", "string"), "shared", Map.of("type", "string")),
                                "required", List.of("a", "shared")),
                        Map.of("type", "object", "properties", Map.of("b", Map.of("type", "integer"), "shared", Map.of("type", "string")),
                                "required", List.of("b", "shared"))
                )
        );
        Map<String, Object> oneOfResult = ToolSchemaSanitizer.sanitize(oneOfSchema, ToolSchemaSanitizer.Target.ANTHROPIC);
        List<String> oneOfRequired = (List<String>) oneOfResult.get("required");
        assertEquals(List.of("shared"), oneOfRequired, "oneOf should intersect required fields");
    }

    @Test
    @DisplayName("Gemini 展开 $defs/$ref、联合类型转 nullable、const 转 enum、过滤不支持的 format")
    @SuppressWarnings("unchecked")
    void geminiRefNullableConstAndFormat() {
        Map<String, Object> schema = Map.of(
                "type", "object",
                "$defs", Map.of(
                        "Address", Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "street", Map.of("type", List.of("string", "null")),
                                        "website", Map.of("type", "string", "format", "uri"),
                                        "createdAt", Map.of("type", "string", "format", "date-time"),
                                        "kind", Map.of("const", "home")
                                )
                        )
                ),
                "properties", Map.of(
                        "addr", Map.of("$ref", "#/$defs/Address")
                )
        );

        Map<String, Object> cleaned = ToolSchemaSanitizer.sanitize(schema, ToolSchemaSanitizer.Target.GEMINI);
        assertFalse(cleaned.containsKey("$defs"));
        Map<String, Object> props = (Map<String, Object>) cleaned.get("properties");
        Map<String, Object> addr = (Map<String, Object>) props.get("addr");
        assertEquals("object", addr.get("type"));
        Map<String, Object> addrProps = (Map<String, Object>) addr.get("properties");

        Map<String, Object> street = (Map<String, Object>) addrProps.get("street");
        assertEquals("string", street.get("type"));
        assertEquals(Boolean.TRUE, street.get("nullable"));

        Map<String, Object> website = (Map<String, Object>) addrProps.get("website");
        assertFalse(website.containsKey("format"), "unsupported uri format must be stripped for Gemini");

        Map<String, Object> createdAt = (Map<String, Object>) addrProps.get("createdAt");
        assertEquals("date-time", createdAt.get("format"), "date-time format must be preserved");

        Map<String, Object> kind = (Map<String, Object>) addrProps.get("kind");
        assertFalse(kind.containsKey("const"));
        assertEquals(List.of("home"), kind.get("enum"));
    }
}
