package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Buffers argument deltas until Gemini can emit one complete functionCall part. */
final class GeminiToolStreamState {
    private record Call(String id, String name, Object signature, StringBuilder args) {}
    private final Map<Integer, Call> byIndex = new LinkedHashMap<>();
    private final StreamRetentionBudget budget = new StreamRetentionBudget();
    private final ToolCallSlots slots = new ToolCallSlots(budget);

    /** Open a slot and retain the ID for deltas carrying no index. */
    void start(UnifiedStreamEvent event) {
        int index = slots.open(event.getItemId(), event.getToolCallId(), event.getOutputIndex());
        Object signature = event.getMetadata() == null ? null : event.getMetadata().get("thoughtSignature");
        budget.reserveText(event.getToolName());
        if (signature != null) budget.reserveJson(signature);
        Call call = new Call(event.getToolCallId(), event.getToolName(), signature, new StringBuilder());
        byIndex.put(index, call);
    }

    /** Append each fragment only to its originating call. */
    void append(UnifiedStreamEvent event) {
        Call call = byIndex.get(slots.resolve(event.getItemId(), event.getToolCallId(), event.getOutputIndex()));
        if (event.getArgumentsDelta() != null) {
            budget.reserveText(event.getArgumentsDelta());
            call.args.append(event.getArgumentsDelta());
        }
    }

    /** Reject malformed arguments before exposing an executable tool call. */
    List<Map<String, Object>> finish(ObjectMapper mapper) {
        List<Map<String, Object>> parts = new ArrayList<>();
        for (Call call : byIndex.values()) {
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", call.name);
            if (call.id != null) function.put("id", call.id);
            function.put("args", ToolArguments.read(mapper, call.args.toString(), ErrorCode.STREAM_PARSE_ERROR, "tool_call.arguments"));
            Map<String, Object> part = new LinkedHashMap<>();
            part.put("functionCall", function);
            if (call.signature != null) part.put("thoughtSignature", call.signature);
            parts.add(part);
        }
        return parts;
    }

    /** Drop pending arguments, including incomplete calls after truncation. */
    void clear() {
        byIndex.clear();
        slots.clear();
        budget.clear();
    }
}
