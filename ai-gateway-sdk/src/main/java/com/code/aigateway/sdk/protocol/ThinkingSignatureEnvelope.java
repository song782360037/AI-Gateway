package com.code.aigateway.sdk.protocol;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Anthropic thinking 签名 ↔ OpenAI Responses {@code reasoning.encrypted_content} 的往返信封。
 * <p>
 * Anthropic 要求回放历史时携带原样的 {@code signature}/{@code redacted_thinking.data}，而 Responses 协议
 * 为 reasoning item 提供的 opaque 字段是 {@code encrypted_content}。跨协议时把签名封装进该字段：
 * {@code anthropic-v1:<kind>:<base64url(payload)>}，kind 为 {@code thinking}（payload 为 signature）
 * 或 {@code redacted_thinking}（payload 为 data）。非本格式（如 OpenAI 自己生成的 encrypted_content）
 * {@link #decode} 返回 null，调用方应忽略而不是当作 Anthropic 签名使用。
 * </p>
 */
public final class ThinkingSignatureEnvelope {

    public static final String KIND_THINKING = "thinking";
    public static final String KIND_REDACTED = "redacted_thinking";

    private static final String PREFIX = "anthropic-v1:";
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private ThinkingSignatureEnvelope() {
    }

    public static String encode(String kind, String payload) {
        if (payload == null) {
            throw new IllegalArgumentException("payload must not be null");
        }
        return PREFIX + kind + ":" + ENCODER.encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    /** 解析本网关生成的信封；不是本格式时返回 null */
    public static Decoded decode(String value) {
        if (value == null || !value.startsWith(PREFIX)) {
            return null;
        }
        int colon = value.indexOf(':', PREFIX.length());
        if (colon < 0) {
            return null;
        }
        String kind = value.substring(PREFIX.length(), colon);
        try {
            String payload = new String(DECODER.decode(value.substring(colon + 1)), StandardCharsets.UTF_8);
            return new Decoded(kind, payload);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    public record Decoded(String kind, String payload) {
        public boolean redacted() {
            return KIND_REDACTED.equals(kind);
        }
    }
}
