package com.code.aigateway.core.protocol;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 跨协议工具参数（JSON Schema）清洗。
 * <p>
 * 客户端按 OpenAI / Pydantic / Zod 风格书写的 JSON Schema 往往包含目标上游不接受的关键字；
 * 同协议直通（native passthrough）不经过本类，只有跨协议转换时才清洗。
 * 清洗总是产出新对象，绝不修改原始 {@code UnifiedRequest}（同一请求可能 failover 到其他协议的上游）。
 * </p>
 * <ul>
 *   <li>严格区分 {@code properties} 下的用户参数名与 Schema 关键字，绝不误删同名业务参数。</li>
 *   <li>Anthropic：{@code input_schema} 根节点必须是 {@code type: object}；根级 oneOf/anyOf 合并属性时取
 *       {@code required} 交集，allOf 取并集；{@code strict=true} 时保留 {@code additionalProperties}。</li>
 *   <li>Gemini：展开局部 {@code $defs}/{@code definitions} 引用（带环检测），转换联合类型
 *       {@code type: ["string","null"]} 为 {@code nullable: true}，转换 {@code const} 为 {@code enum}，
 *       放宽数值型 {@code exclusiveMinimum}/{@code exclusiveMaximum}，并过滤不受支持的 {@code format}。</li>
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
    private static final Set<String> STRIP_GEMINI = Set.of(
            "additionalProperties", "propertyNames", "default", "examples", "$defs", "definitions");
    /** Gemini OpenAPI Schema 子集接受的 string format 白名单 */
    private static final Set<String> GEMINI_ALLOWED_FORMATS = Set.of("enum", "date-time");
    private static final List<String> ROOT_COMBINATORS = List.of("oneOf", "anyOf", "allOf");

    private ToolSchemaSanitizer() {
    }

    /** 返回适合目标上游的参数 schema（默认非严格模式）；入参为空时原样返回 */
    public static Map<String, Object> sanitize(Map<String, Object> schema, Target target) {
        return sanitize(schema, target, false);
    }

    /**
     * 返回适合目标上游的参数 schema。
     *
     * @param schema 原始 JSON Schema
     * @param target 目标上游类型
     * @param strict 是否为严格模式（Anthropic strict=true 时保留 additionalProperties: false）
     */
    public static Map<String, Object> sanitize(Map<String, Object> schema, Target target, boolean strict) {
        if (schema == null || schema.isEmpty()) {
            return schema;
        }
        Map<String, Object> copy = MAPPER.convertValue(schema, MAP_TYPE);
        Map<String, Map<String, Object>> defs = target == Target.GEMINI ? collectDefs(copy) : Map.of();
        Object resolved = target == Target.GEMINI && !defs.isEmpty()
                ? inlineRefs(copy, defs, new HashSet<>())
                : copy;
        Map<String, Object> cleaned = asMap(clean(resolved, target, strict, false));
        return target == Target.ANTHROPIC ? normalizeAnthropicRoot(cleaned) : normalizeGeminiRoot(cleaned);
    }

    /** 收集顶层 $defs / definitions 映射供 Gemini 局部 $ref 展开使用 */
    private static Map<String, Map<String, Object>> collectDefs(Map<String, Object> root) {
        Map<String, Map<String, Object>> defs = new LinkedHashMap<>();
        for (String key : List.of("$defs", "definitions")) {
            if (root.get(key) instanceof Map<?, ?> defMap) {
                for (Map.Entry<?, ?> entry : defMap.entrySet()) {
                    if (entry.getValue() instanceof Map<?, ?> defVal) {
                        defs.put("#/" + key + "/" + entry.getKey(), asMap(defVal));
                    }
                }
            }
        }
        return defs;
    }

    /** 递归内联局部 $ref（#/$defs/X 或 #/definitions/X），带环检测防止无限递归 */
    private static Object inlineRefs(Object node, Map<String, Map<String, Object>> defs, Set<String> visiting) {
        if (node instanceof Map<?, ?> map) {
            if (map.get("$ref") instanceof String ref && defs.containsKey(ref) && !visiting.contains(ref)) {
                visiting.add(ref);
                try {
                    Map<String, Object> resolved = new LinkedHashMap<>(asMap(inlineRefs(defs.get(ref), defs, visiting)));
                    // 保留与 $ref 同级的补充字段（如 description）
                    for (Map.Entry<?, ?> entry : map.entrySet()) {
                        String k = String.valueOf(entry.getKey());
                        if (!"$ref".equals(k)) {
                            resolved.put(k, inlineRefs(entry.getValue(), defs, visiting));
                        }
                    }
                    return resolved;
                } finally {
                    visiting.remove(ref);
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String k = String.valueOf(entry.getKey());
                if ("$defs".equals(k) || "definitions".equals(k)) {
                    continue;
                }
                out.put(k, inlineRefs(entry.getValue(), defs, visiting));
            }
            return out;
        }
        if (node instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(inlineRefs(item, defs, visiting));
            }
            return out;
        }
        return node;
    }

    private static Object clean(Object node, Target target, boolean strict, boolean isPropertiesMap) {
        if (node instanceof Map<?, ?> map) {
            // properties 映射的键是业务参数名，绝不能按 Schema 关键字规则过滤；其值本身是子 Schema
            if (isPropertiesMap) {
                Map<String, Object> propsOut = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    propsOut.put(String.valueOf(entry.getKey()), clean(entry.getValue(), target, strict, false));
                }
                return propsOut;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                Object value = entry.getValue();
                if (STRIP_COMMON.contains(key)
                        || (target == Target.GEMINI && STRIP_GEMINI.contains(key))
                        || (target == Target.ANTHROPIC && !strict && "additionalProperties".equals(key))) {
                    continue;
                }
                if (target == Target.GEMINI) {
                    if (value instanceof Number) {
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
                    // type: ["string", "null"] → type: "string", nullable: true
                    if ("type".equals(key) && value instanceof List<?> typeList) {
                        List<String> nonNullTypes = new ArrayList<>();
                        boolean nullable = false;
                        for (Object t : typeList) {
                            String ts = String.valueOf(t);
                            if ("null".equals(ts)) {
                                nullable = true;
                            } else {
                                nonNullTypes.add(ts);
                            }
                        }
                        if (!nonNullTypes.isEmpty()) {
                            out.put("type", nonNullTypes.getFirst());
                        }
                        if (nullable) {
                            out.put("nullable", true);
                        }
                        continue;
                    }
                    // const: "foo" → enum: ["foo"]
                    if ("const".equals(key)) {
                        out.putIfAbsent("enum", List.of(value));
                        continue;
                    }
                    // Gemini 仅接受部分 format（如 date-time/enum），过滤 uri/uuid/email 等未知 format
                    if ("format".equals(key) && value instanceof String fmt && !GEMINI_ALLOWED_FORMATS.contains(fmt)) {
                        continue;
                    }
                }
                boolean childIsProps = "properties".equals(key) && value instanceof Map<?, ?>;
                out.put(key, clean(value, target, strict, childIsProps));
            }
            return out;
        }
        if (node instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(clean(item, target, strict, false));
            }
            return out;
        }
        return node;
    }

    /** Anthropic 要求根节点为对象：缺少 type 但含 properties 时补 object；根级组合关键字合并为单一对象 */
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
            boolean isAllOf = "allOf".equals(combinator);
            for (Map<String, Object> variant : objects) {
                if (variant.get("properties") instanceof Map<?, ?> props) {
                    props.forEach((k, v) -> properties.put(String.valueOf(k), v));
                }
                Set<Object> variantRequired = variant.get("required") instanceof List<?> l ? new LinkedHashSet<>(l) : Set.of();
                if (isAllOf) {
                    // allOf 要求满足所有分支，required 应取并集
                    if (required == null) {
                        required = new LinkedHashSet<>(variantRequired);
                    } else {
                        required.addAll(variantRequired);
                    }
                } else {
                    // oneOf / anyOf 仅所有分支都要求的字段才保持必填，否则会与原语义冲突
                    required = required == null ? new LinkedHashSet<>(variantRequired) : retainAll(required, variantRequired);
                }
            }
            merged.put("properties", properties);
            if (required != null && !required.isEmpty()) {
                merged.put("required", new ArrayList<>(required));
            }
            return merged;
        }
        // 根节点未显式声明 type 但包含 properties 时补 type: object
        if (!schema.containsKey("type") && schema.get("properties") instanceof Map<?, ?>) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("type", "object");
            out.putAll(schema);
            return out;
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
