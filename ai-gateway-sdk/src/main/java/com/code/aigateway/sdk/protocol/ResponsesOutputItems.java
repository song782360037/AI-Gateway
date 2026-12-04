package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.model.UnifiedStreamEvent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Request-scoped output items in wire order, indexed separately from upstream tool slots. */
final class ResponsesOutputItems {
    final List<Map<String, Object>> items = new ArrayList<>();
    final Map<Integer, StringBuilder> fragments = new LinkedHashMap<>();
    final Map<Integer, StringBuilder> signatures = new LinkedHashMap<>();
    final Map<Integer, Integer> toolsBySlot = new HashMap<>();
    private final StreamRetentionBudget budget = new StreamRetentionBudget();
    private final ToolCallSlots slots = new ToolCallSlots(budget);
    long sequence;
    boolean started;
    boolean finished;

    /** Store the mutable snapshot after its added event has been serialized. */
    void open(int index, Map<String, Object> item) {
        budget.reserveJson(item);
        items.add(index, item);
        fragments.put(index, new StringBuilder());
    }

    /** A closed fragment remains charged because the final output snapshot still holds its text. */
    void append(int index, String value) {
        if (value == null) return;
        budget.reserveText(value);
        fragments.get(index).append(value);
    }

    /** Accumulate chunked signature deltas for a reasoning output item. */
    void appendSignature(int index, String value) {
        if (value == null || value.isEmpty()) return;
        budget.reserveText(value);
        signatures.computeIfAbsent(index, ignored -> new StringBuilder()).append(value);
    }

    /** Return accumulated signature text (or null if none) and release buffer reference. */
    String consumeSignature(int index) {
        StringBuilder sb = signatures.remove(index);
        return sb != null && !sb.isEmpty() ? sb.toString() : null;
    }

    /** Drop snapshots once the terminal event has been serialized. */
    void clear() {
        items.clear();
        fragments.clear();
        signatures.clear();
        toolsBySlot.clear();
        slots.clear();
        budget.clear();
    }

    /** Register only the identities supplied by the upstream. */
    void openTool(int index, Map<String, Object> item, UnifiedStreamEvent event) {
        int slot = slots.open(event.getItemId(), event.getToolCallId(), event.getOutputIndex());
        open(index, item);
        toolsBySlot.put(slot, index);
    }

    /** An unidentified delta is unambiguous only when a single tool is present. */
    int toolIndex(UnifiedStreamEvent event) {
        return toolsBySlot.get(slots.resolve(event.getItemId(), event.getToolCallId(), event.getOutputIndex()));
    }
}
