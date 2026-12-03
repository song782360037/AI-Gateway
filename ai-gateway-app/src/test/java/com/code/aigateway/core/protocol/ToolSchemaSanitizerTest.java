package com.code.aigateway.core.protocol;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ToolSchemaSanitizerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @SuppressWarnings("unchecked")
    private static Map<String, Object> schema(String json) {
        try {
            return MAPPER.readValue(json, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Nested
    @DisplayName("Anthropic")
    class Anthropic {

        @Test
        @DisplayName("递归移除 $schema/$id/additionalProperties，保留业务字段与嵌套 required")
        void stripsUnsupportedKeywords() {
            Map<String, Object> input = schema("""
                    {"type":"object","$schema":"http://json-schema.org/draft-07/schema#","additionalProperties":false,
                     "properties":{"city":{"type":"string","additionalProperties":false,"description":"城市"},
                                   "days":{"$id":"inner","type":"integer","exclusiveMinimum":0}},
                     "required":["city"]}
                    """);

            Map<String, Object> out = ToolSchemaSanitizer.sanitize(input, ToolSchemaSanitizer.Target.ANTHROPIC);

            assertThat(out).doesNotContainKeys("$schema", "additionalProperties");
            assertThat(out).containsEntry("type", "object");
            Map<String, Object> props = (Map<String, Object>) out.get("properties");
            assertThat(props.get("city")).isEqualTo(Map.of("type", "string", "description", "城市"));
            assertThat(props.get("days")).isEqualTo(Map.of("type", "integer", "exclusiveMinimum", 0));
            assertThat(out.get("required")).isEqualTo(List.of("city"));
        }

        @Test
        @DisplayName("根级 oneOf 各分支都是对象时合并属性，required 取交集")
        void mergesRootOneOf() {
            Map<String, Object> input = schema("""
                    {"oneOf":[
                       {"type":"object","properties":{"kind":{"type":"string"},"radius":{"type":"number"}},"required":["kind","radius"]},
                       {"type":"object","properties":{"kind":{"type":"string"},"width":{"type":"number"},"height":{"type":"number"}},"required":["kind","width"]}
                     ]}
                    """);

            Map<String, Object> out = ToolSchemaSanitizer.sanitize(input, ToolSchemaSanitizer.Target.ANTHROPIC);

            assertThat(out).containsEntry("type", "object").doesNotContainKey("oneOf");
            Map<String, Object> props = (Map<String, Object>) out.get("properties");
            assertThat(props).containsOnlyKeys("kind", "radius", "width", "height");
            assertThat(out.get("required")).isEqualTo(List.of("kind"));
        }

        @Test
        @DisplayName("根级组合含非对象分支时保持原样，不隐式包装")
        void leavesNonObjectRootAlone() {
            Map<String, Object> input = schema("""
                    {"anyOf":[{"type":"string"},{"type":"object","properties":{"a":{"type":"string"}}}]}
                    """);

            Map<String, Object> out = ToolSchemaSanitizer.sanitize(input, ToolSchemaSanitizer.Target.ANTHROPIC);

            assertThat(out).containsKey("anyOf").doesNotContainKey("type");
        }

        @Test
        @DisplayName("不修改原始 schema（请求可能 failover 到其他上游）")
        void doesNotMutateInput() {
            Map<String, Object> input = schema("""
                    {"type":"object","$schema":"x","properties":{"a":{"type":"string"}}}
                    """);

            ToolSchemaSanitizer.sanitize(input, ToolSchemaSanitizer.Target.ANTHROPIC);

            assertThat(input).containsKey("$schema");
            assertThat(input.get("properties")).isNotSameAs(
                    ToolSchemaSanitizer.sanitize(input, ToolSchemaSanitizer.Target.ANTHROPIC).get("properties"));
        }
    }

    @Nested
    @DisplayName("Gemini")
    class Gemini {

        @Test
        @DisplayName("移除 OpenAPI 子集不支持的字段，exclusiveMinimum 放宽为 minimum")
        void stripsOpenApiUnsupported() {
            Map<String, Object> input = schema("""
                    {"properties":{"q":{"type":"string","patternProperties":{"^x":{}},"exclusiveMinimum":3},
                                   "opts":{"type":"object","additionalProperties":{"type":"string"}}},
                     "required":["q"]}
                    """);

            Map<String, Object> out = ToolSchemaSanitizer.sanitize(input, ToolSchemaSanitizer.Target.GEMINI);

            assertThat(out).containsEntry("type", "object");
            Map<String, Object> props = (Map<String, Object>) out.get("properties");
            assertThat(props.get("q")).isEqualTo(Map.of("type", "string", "minimum", 3));
            assertThat(props.get("opts")).isEqualTo(Map.of("type", "object"));
            assertThat(out.get("required")).isEqualTo(List.of("q"));
        }

        @Test
        @DisplayName("已显式给出 minimum 时不覆盖")
        void keepsExplicitMinimum() {
            Map<String, Object> out = ToolSchemaSanitizer.sanitize(
                    schema("{\"type\":\"object\",\"properties\":{\"n\":{\"type\":\"integer\",\"minimum\":1,\"exclusiveMinimum\":3}}}"),
                    ToolSchemaSanitizer.Target.GEMINI);

            Map<String, Object> n = (Map<String, Object>) ((Map<String, Object>) out.get("properties")).get("n");
            assertThat(n).containsEntry("minimum", 1).doesNotContainKey("exclusiveMinimum");
        }
    }

    @Test
    @DisplayName("空 schema 原样返回")
    void emptySchema() {
        assertThat(ToolSchemaSanitizer.sanitize(null, ToolSchemaSanitizer.Target.GEMINI)).isNull();
        Map<String, Object> empty = Map.of();
        assertThat(ToolSchemaSanitizer.sanitize(empty, ToolSchemaSanitizer.Target.ANTHROPIC)).isSameAs(empty);
    }
}
