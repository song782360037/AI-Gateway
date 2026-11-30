package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.error.ProtocolException;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Maps a stream's tool identities to slots and verifies every identity supplied by a delta. */
public final class ToolCallSlots {
    private final Map<String, Integer> items = new HashMap<>();
    private final Map<String, Integer> calls = new HashMap<>();
    private final Set<Integer> used = new HashSet<>();
    private final Set<Integer> active = new HashSet<>();
    private final StreamRetentionBudget budget;
    private int next;

    /** Scope retained identities to a single protocol stream. */
    public ToolCallSlots() { this(new StreamRetentionBudget()); }

    /** Allow Chat choices to share the same retention limit. */
    public ToolCallSlots(StreamRetentionBudget budget) { this.budget = budget; }

    /** Register a new call, allocating a slot for protocols that omit the index. */
    public int open(String item, String call, Integer index) {
        int slot = index == null ? next : index;
        if (slot < 0 || used.contains(slot) || (item != null && items.containsKey(item))
                || (call != null && calls.containsKey(call))) {
            throw new ProtocolException(ErrorCode.STREAM_PARSE_ERROR, "Invalid or duplicate tool call identity");
        }
        budget.reserveEntry();
        budget.reserveText(item);
        budget.reserveText(call);
        used.add(slot);
        active.add(slot);
        if (item != null) items.put(item, slot);
        if (call != null) calls.put(call, slot);
        while (used.contains(next)) next++;
        return slot;
    }

    /** All explicit keys must point to the same active call; no keys require a single active call. */
    public int resolve(String item, String call, Integer index) {
        Integer slot = index;
        if (item != null) slot = match(slot, items.get(item));
        if (call != null) slot = match(slot, calls.get(call));
        if (slot == null && active.size() == 1) return active.iterator().next();
        if (slot == null || !active.contains(slot)) {
            throw new ProtocolException(ErrorCode.STREAM_PARSE_ERROR, "Unmatched tool call identity");
        }
        return slot;
    }

    /** Mark a completed item so later fragments cannot amend or reopen it. */
    public void close(int slot) { active.remove(slot); }

    /** Drop identities once the enclosing stream's lifetime ends. */
    public void clear() {
        items.clear();
        calls.clear();
        used.clear();
        active.clear();
        next = 0;
    }

    /** Reject unknown aliases and disagreeing slot numbers. */
    private Integer match(Integer current, Integer found) {
        if (found == null || current != null && !current.equals(found)) {
            throw new ProtocolException(ErrorCode.STREAM_PARSE_ERROR, "Unknown or conflicting tool call identity");
        }
        return found;
    }
}
