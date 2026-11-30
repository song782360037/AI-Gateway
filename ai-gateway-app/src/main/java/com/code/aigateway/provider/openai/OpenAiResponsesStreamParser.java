package com.code.aigateway.provider.openai;

import java.util.HashMap;
import java.util.Map;
import java.util.HexFormat;
import java.util.Objects;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.error.ProtocolException;
import com.code.aigateway.sdk.protocol.StreamRetentionBudget;
import com.code.aigateway.sdk.protocol.ToolCallSlots;

/**
 * OpenAI Responses API 流式解析状态跟踪器
 * <p>
 * 维护 tool call 的双索引（by itemId / by callId），
 * 处理 Responses API 流式事件中 tool call 的生命周期管理。
 * </p>
 */
class OpenAiResponsesStreamParser {

    private final StreamRetentionBudget budget = new StreamRetentionBudget();
    private final ToolCallSlots slots = new ToolCallSlots(budget);
    private final Map<Integer, StreamToolCallState> toolCallsBySlot = new HashMap<>();
    private boolean toolCallSeen;

    void rememberToolCall(String itemId, String callId, Integer outputIndex, String toolName) {
        int slot = slots.open(itemId, callId, outputIndex);
        budget.reserveEntry();
        budget.reserveText(toolName);
        StreamToolCallState state = new StreamToolCallState(itemId, callId, slot, toolName);
        toolCallsBySlot.put(slot, state);
        toolCallSeen = true;
    }

    /** Match an argument fragment by its upstream identity. */
    StreamToolCallState resolveToolCall(String itemId, String callId, Integer outputIndex) {
        return toolCallsBySlot.get(slots.resolve(itemId, callId, outputIndex));
    }

    /** Retain only bounded argument prefixes used to synthesize missing final deltas. */
    void append(StreamToolCallState state, String delta) {
        budget.reserveText(delta);
        state.arguments.append(delta);
    }

    /** Replace the retained argument payload with a bounded fingerprint until the response ends. */
    void forgetToolCall(StreamToolCallState state, boolean incomplete) {
        slots.close(state.outputIndex);
        state.closedIncomplete = incomplete;
        state.digest = fingerprint(state.arguments);
        budget.releaseCharacters(state.arguments.length());
        state.arguments = null;
        budget.reserveText(state.digest);
    }

    /** Verify the slot, aliases and name in a response's final output array. */
    StreamToolCallState snapshotCall(String itemId, String callId, int index, String name, boolean nativeStream) {
        StreamToolCallState known = toolCallsBySlot.get(index);
        if (known == null) {
            if (!nativeStream) throw conflict(index);
            // The native response can expose a snapshot-only item. Check it doesn't steal a streamed alias.
            slots.open(itemId, callId, index);
            slots.close(index);
            return null;
        }
        if ((itemId != null && !Objects.equals(itemId, known.itemId))
                || (callId != null && !Objects.equals(callId, known.callId))
                || (name != null && !Objects.equals(name, known.toolName))) throw conflict(index);
        return known;
    }

    /** Check an already delivered payload without retaining a second copy. */
    void checkClosed(StreamToolCallState state, String arguments) {
        if (state.closedIncomplete || arguments == null || !state.digest.equals(fingerprint(arguments))) throw conflict(state.outputIndex);
    }

    /** Digest the exact UTF-16 sequence without allocating an encoded copy of the argument payload. */
    private static String fingerprint(CharSequence value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (int i = 0; i < value.length(); i++) {
                char unit = value.charAt(i);
                digest.update((byte) (unit >>> 8));
                digest.update((byte) unit);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    /** Locate an inconsistent final snapshot without logging arguments. */
    private static ProtocolException conflict(int index) {
        String path = "output[" + index + "]";
        return new ProtocolException(ErrorCode.STREAM_PARSE_ERROR, path + " conflicts with the streamed tool call", path);
    }
    /** Completed function calls require a tool finish reason on the Chat and Messages APIs. */
    boolean hasToolCall() { return toolCallSeen; }

    /** Iterate the streamed items, including the fingerprints of already closed items. */
    java.util.Collection<StreamToolCallState> toolCalls() { return toolCallsBySlot.values(); }

    /** Release all completed and incomplete calls at the stream boundary. */
    void clear() {
        toolCallsBySlot.clear();
        slots.clear();
        budget.clear();
    }

    static class StreamToolCallState {
        final String itemId;
        final String callId;
        final Integer outputIndex;
        final String toolName;
        StringBuilder arguments = new StringBuilder();
        String digest;
        boolean closedIncomplete;

        StreamToolCallState(String itemId, String callId, Integer outputIndex, String toolName) {
            this.itemId = itemId;
            this.callId = callId;
            this.outputIndex = outputIndex;
            this.toolName = toolName;
        }
    }
}
