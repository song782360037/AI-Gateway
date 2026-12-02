package com.code.aigateway.api.request;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import lombok.AccessLevel;
import lombok.Getter;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 可扩展的入站请求 DTO 基类
 * <p>
 * 入站 DTO 只声明统计与校验必需的字段；其余字段由 {@link JsonAnySetter} 原样收集，
 * 并在序列化时通过 {@link JsonAnyGetter} 写回顶层，保证协议适配器看到完整的请求体。
 * </p>
 * <p>
 * 没有这一层时，{@code @JsonIgnoreProperties(ignoreUnknown = true)} 会在 SDK 解析之前
 * 静默丢弃网关未建模的字段（如 OpenAI 的 {@code store}/{@code prompt_cache_key}、
 * Responses 的 {@code text.format}、Anthropic 的 {@code mcp_servers} 等），
 * 使 SDK 解析器中对应的分支在真实 HTTP 链路上永远不可达。
 * </p>
 */
public abstract class ExtensibleRequest {

    /** DTO 未声明的字段，保持原始类型与出现顺序。 */
    @Getter(AccessLevel.NONE)
    private final Map<String, Object> additionalProperties = new LinkedHashMap<>();

    @JsonAnySetter
    public void addAdditionalProperty(String key, Object value) {
        additionalProperties.put(key, value);
    }

    @JsonAnyGetter
    public Map<String, Object> getAdditionalProperties() {
        return additionalProperties;
    }
}
