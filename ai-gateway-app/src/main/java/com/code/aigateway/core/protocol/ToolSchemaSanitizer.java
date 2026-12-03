package com.code.aigateway.core.protocol;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 跨协议工具参数（JSON Schema）清洗。
 * <p>
 * 客户端按 OpenAI 风格书写的 JSON Schema 往往包含目标上游不接受的关键字；
 * 同协议直通（native passthrough）不经过本类，只有跨协议转换时才清洗。
 * 清洗总是产出新对象，绝不修改原始 {@code UnifiedRequest}（同一请求可能 failover 到其他协议的上游）。
 * </p>
 * <ul>
 *   <li>Anthropic：input_schema 根节点必须是 {@code type: object}；根级 oneOf/anyOf/allOf 若各分支都是对象则合并属性，
 *       否则保持原样交由上游报错（不做隐式包装，避免改变工具入参契约）。递归移除 $schema/$id/$comment/patternProperties/additionalProperties。</li>
 *   <li>Gemini：函数参数采用 OpenAPI Schema 子集，递归移除 $schema/$id/$comment/patternProperties/additionalProperties/propertyNames，
 *       数值型 exclusiveMinimum/Maximum 放宽为 minimum/Maximum；根节点缺少 type 但含 properties 时补 {@code type: object}。</li>
 * </ul>
 */
public final class ToolSchemaSanitizer {

    public enum Target {
        ANTHROPIC,
        GEMINI
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private static final Set<String> STRIP_COMMON = Set.of("$schema", "$id", "$comment", "patternProperties");
    private static final Set<String> STRIP_GEMINI = Set.of("additionalProperties", "propertyNames");
    private static final List<String> ROOT_COMBINATORS = List.of("oneOf", "anyOf", "allOf");

    private ToolSchemaSanitizer() {
    }

    /** 返回适合目标上游的参数 schema；入参为空时原样返回 */
    public static Map<String, Object> sanitize(Map<String, Object> schema, Target target) {
        if (schema == null || schema.isEmpty()) {
            return schema;
        }
        Map<String, Object> copy = MAPPER.convertValue(schema, MAP_TYPE);
        Map<String, Object> cleaned = asMap(clean(copy, target));
        return target == Target.ANTHROPIC ? normalizeAnthropicRoot(cleaned) : normalizeGeminiRoot(cleaned);
    }

    private static Object clean(Object node, Target target) {
        if (node instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                Object value = entry.getValue();
                if (STRIP_COMMON.contains(key)
                        || (target == Target.GEMINI && STRIP_GEMINI.contains(key))
                        || (target == Target.ANTHROPIC && "additionalProperties".equals(key))) {
                    continue;
                }
                if (target == Target.GEMINI && value instanceof Number) {
                    // 数值型 exclusive* 在 OpenAPI 子集中不存在，放宽为闭区间（仅放宽约束，不会导致拒绝）
                    if ("exclusiveMinimum".equals(key)) {
                        out.putIfAbsent("minimum", value);
                        continue;
                    }
                    if ("exclusiveMaximum".equals(key)) {
                        out.putIfAbsent("maximum", value);
                        continue;
                    }
                }
                out.put(key, clean(value, target));
            }
            return out;
        }
        if (node instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(clean(item, target));
            }
            return out;
        }
        return node;
    }

    /** Anthropic 要求根节点为对象：各分支都是对象的根级组合关键字合并为单一对象 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> normalizeAnthropicRoot(Map<String, Object> schema) {
        if ("object".equals(schema.get("type"))) {
            return schema;
        }
        for (String combinator : ROOT_COMBINATORS) {
            Object variants = schema.get(combinator);
            if (!(variants instanceof List<?> list) || list.isEmpty()) {
                continue;
            }
            List<Map<String, Object>> objects = new ArrayList<>();
            for (Object variant : list) {
                Map<String, Object> asMap = variant instanceof Map<?, ?> m ? asMap(m) : null;
                if (asMap == null || !"object".equals(asMap.get("type"))) {
                    objects = null;
                    break;
                }
                objects.add(asMap);
            }
            if (objects == null) {
                continue;
            }
            Map<String, Object> merged = new LinkedHashMap<>();
            for (String key : List.of("title", "description")) {
                if (schema.containsKey(key)) {
                    merged.put(key, schema.get(key));
                }
            }
            merged.put("type", "object");
            Map<String, Object> properties = new LinkedHashMap<>();
            Set<Object> required = null;
            for (Map<String, Object> variant : objects) {
                if (variant.get("properties") instanceof Map<?, ?> props) {
                    props.forEach((k, v) -> properties.put(String.valueOf(k), v));
                }
                Set<Object> variantRequired = variant.get("required") instanceof List<?> l ? new LinkedHashSet<>(l) : Set.of();
                // 仅所有分支都要求的字段才保持必填，否则会与原语义冲突
                required = required == null ? new LinkedHashSet<>(variantRequired) : retainAll(required, variantRequired);
            }
            merged.put("properties", properties);
            if (required != null && !required.isEmpty()) {
                merged.put("required", new ArrayList<>(required));
            }
            return merged;
        }
        return schema;
    }

    private static Set<Object> retainAll(Set<Object> target, Set<Object> other) {
        target.retainAll(other);
        return target;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> normalizeGeminiRoot(Map<String, Object> schema) {
        if (!schema.containsKey("type") && schema.get("properties") instanceof Map<?, ?>) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("type", "object");
            out.putAll(schema);
            return out;
        }
        return schema;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object node) {
        return node instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }
}
