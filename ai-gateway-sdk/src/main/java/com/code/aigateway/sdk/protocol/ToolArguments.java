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

    /** Read exactly one JSON object; the exception contains the field path but no argument data. */
    public static Map<?, ?> read(ObjectMapper mapper, Object raw, ErrorCode code, String path) {
        if (raw instanceof String text && !text.isBlank()) {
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
        read(mapper, raw, code, path);
        return (String) raw;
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
