package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.error.ProtocolException;

import java.util.List;
import java.util.Map;

/** Bounds retained stream state, independently of the number or size of SSE frames. */
public final class StreamRetentionBudget {
    // Four million UTF-16 units (up to 8 MiB of character payload, excluding JVM overhead).
    static final int MAX_CHARACTERS = 4 * 1024 * 1024;
    static final int MAX_ENTRIES = 16 * 1024;
    private int characters;
    private int entries;

    /** Charge a string before retaining it or appending it to an accumulator. */
    public void reserveText(String value) {
        if (value == null) return;
        if (value.length() > MAX_CHARACTERS - characters) throw limitExceeded();
        characters += value.length();
    }

    /** Bound bookkeeping even for a stream of empty events. */
    public void reserveEntry() {
        if (entries >= MAX_ENTRIES) throw limitExceeded();
        entries++;
    }

    /** Return the bookkeeping allowance for one discarded entry. */
    public void releaseEntry() {
        if (entries == 0) throw new IllegalStateException("No retained stream entry");
        entries--;
    }

    /** Return the allowance only when the payload is no longer retained. */
    public void releaseCharacters(int count) {
        if (count < 0 || count > characters) throw new IllegalStateException("Invalid retained character count");
        characters -= count;
    }

    /** Release all allowances after dropping the stream's retained references. */
    public void clear() {
        characters = 0;
        entries = 0;
    }

    /** Account for retained JSON collections without serializing their contents to a second buffer. */
    public void reserveJson(Object value) {
        accountJson(value, 0, true);
    }

    /** Release the same unmodified JSON tree previously reserved. */
    public void releaseJson(Object value) {
        accountJson(value, 0, false);
    }

    private void accountJson(Object value, int depth, boolean retain) {
        if (depth > 128) throw limitExceeded();
        if (retain) reserveEntry(); else releaseEntry();
        if (value instanceof String text) {
            accountText(text, retain);
        } else if (value instanceof Map<?, ?> map) {
            for (var entry : map.entrySet()) {
                if (entry.getKey() instanceof String key) accountText(key, retain);
                accountJson(entry.getValue(), depth + 1, retain);
            }
        } else if (value instanceof List<?> list) {
            for (Object child : list) accountJson(child, depth + 1, retain);
        }
    }

    private void accountText(String text, boolean retain) {
        if (retain) reserveText(text); else releaseCharacters(text.length());
    }
    private static ProtocolException limitExceeded() {
        return new ProtocolException(ErrorCode.STREAM_PARSE_ERROR, "Stream retention limit exceeded");
    }
}
