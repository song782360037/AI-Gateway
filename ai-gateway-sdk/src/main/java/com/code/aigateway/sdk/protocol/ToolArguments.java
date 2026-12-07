package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.error.ProtocolException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

/** Validate completed function arguments at the protocol boundary. */
public final class ToolArguments {
    private ToolArguments() {}

    /**
     * Read exactly one JSON object; the exception contains the field path but no argument data.
     * <p>无参数工具调用在多个上游以空串或缺失字段出现（OpenAI 兼容上游对零参数函数发
     * {@code arguments: ""} 且不再发参数分片），空值按空对象处理，避免把合法的零参数调用判成协议错误。</p>
     */
    public static Map<?, ?> read(ObjectMapper mapper, Object raw, ErrorCode code, String path) {
        if (isAbsent(raw)) return Map.of();
        if (raw instanceof String text) {
            try {
                Map<?, ?> value = mapper.readerFor(Map.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(text);
                if (value != null) return value;
            } catch (JsonProcessingException malformed) {
                // Jackson diagnostics can include argument data.
            }
        }
        throw invalid(code, path);
    }

    /** Preserve the original encoded argument string after validation. */
    public static String text(ObjectMapper mapper, Object raw, ErrorCode code, String path) {
        if (isAbsent(raw)) return EMPTY_OBJECT;
        read(mapper, raw, code, path);
        return (String) raw;
    }

    /** 零参数工具调用的规范编码。 */
    public static final String EMPTY_OBJECT = "{}";

    /** 缺失或空白的参数文本表示"无参数"，与"非法 JSON"区分开。 */
    private static boolean isAbsent(Object raw) {
        return raw == null || raw instanceof String text && text.isBlank();
    }

    /** Encode object-valued function arguments from Anthropic or Gemini. */
    public static String object(ObjectMapper mapper, Object raw, ErrorCode code, String path) {
        if (raw instanceof Map<?, ?> || raw instanceof com.fasterxml.jackson.databind.JsonNode node && node.isObject()) {
            try {
                return mapper.writeValueAsString(raw);
            } catch (JsonProcessingException malformed) {
                // Report the same field error as for a missing object.
            }
        }
        throw invalid(code, path);
    }

    /** Locate malformed arguments without exposing their contents. */
    private static ProtocolException invalid(ErrorCode code, String path) {
        return new ProtocolException(code, path + " must contain exactly one complete JSON object", path);
    }
}
