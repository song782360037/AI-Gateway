package com.code.aigateway.sdk.protocol;

/** Recognizes upstream size limits while retaining the cause for native protocol replay. */
public final class GenerationLimits {
    private GenerationLimits() {}

    /** True when a turn was cut short by the context window or output budget. */
    static boolean isTruncated(String reason) {
        return "model_context_window_exceeded".equals(reason) || "length".equals(reason)
                || "max_tokens".equals(reason) || "MAX_TOKENS".equals(reason);
    }

    /** Whether a provider ended generation before completing its function arguments. */
    public static boolean isIncomplete(String reason) {
        return isTruncated(reason) || "content_filter".equals(reason) || "error".equals(reason);
    }
}
