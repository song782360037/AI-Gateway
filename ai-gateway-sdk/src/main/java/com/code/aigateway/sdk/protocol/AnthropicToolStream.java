package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Serialize parallel provider calls into sequential Anthropic content blocks. */
final class AnthropicToolStream {
    private final Map<Integer, UnifiedStreamEvent> callsByIndex = new HashMap<>();
    private final StreamRetentionBudget budget = new StreamRetentionBudget();
    private final ToolCallSlots slots = new ToolCallSlots(budget);
    private final List<UnifiedStreamEvent> pending = new ArrayList<>();
    private final Map<UnifiedStreamEvent, StringBuilder> arguments = new IdentityHashMap<>();
    private UnifiedStreamEvent active;

    /** Hold tool arguments until the final reason confirms that the model finished the call. */
    boolean defer(UnifiedStreamEvent event) {
        if ("tool_call".equals(event.getType())) {
            int index = slots.open(event.getItemId(), event.getToolCallId(), event.getOutputIndex());
            callsByIndex.put(index, event);
            arguments.put(event, new StringBuilder());
            if (active == null) {
                active = event;
            }
            queue(event);
            return true;
        }
        if ("tool_call_delta".equals(event.getType())) {
            int index = slots.resolve(event.getItemId(), event.getToolCallId(), event.getOutputIndex());
            UnifiedStreamEvent target = callsByIndex.get(index);
            if (event.getArgumentsDelta() != null) {
                budget.reserveText(event.getArgumentsDelta());
                arguments.get(target).append(event.getArgumentsDelta());
            }
            return true;
        }
        if (active == null) return false;
        queue(event);
        return true;
    }

    /** Charge queued payloads, including opaque signatures and hosted-tool results. */
    private void queue(UnifiedStreamEvent event) {
        budget.reserveEntry();
        budget.reserveText(event.getTextDelta());
        budget.reserveText(event.getThinkingDelta());
        budget.reserveText(event.getToolName());
        if (event.getContentBlock() != null) budget.reserveJson(event.getContentBlock());
        if (event.getMetadata() != null) budget.reserveJson(event.getMetadata());
        if (event.getLogprobs() != null) budget.reserveJson(event.getLogprobs());
        pending.add(event);
    }

    /** Release queued content and its matching arguments when the upstream turn ends. */
    List<UnifiedStreamEvent> finish(ObjectMapper mapper, boolean complete) {
        try {
            return orderedEvents(mapper, complete);
        } finally {
            active = null;
            pending.clear();
            arguments.clear();
            slots.clear();
            callsByIndex.clear();
            budget.clear();
        }
    }

    /** Keep each call contiguous and preserve the original order of following blocks. */
    private List<UnifiedStreamEvent> orderedEvents(ObjectMapper mapper, boolean complete) {
        if (complete) {
            for (StringBuilder json : arguments.values()) {
                ToolArguments.read(mapper, json.toString(), ErrorCode.STREAM_PARSE_ERROR, "tool_call.arguments");
            }
        }
        List<UnifiedStreamEvent> ordered = new ArrayList<>();
        for (UnifiedStreamEvent event : pending) {
            if (!complete && "tool_call".equals(event.getType())) continue;
            ordered.add(event);
            StringBuilder json = arguments.get(event);
            if (json != null && !json.isEmpty()) {
                ordered.add(UnifiedStreamEvent.toolCallDelta(event.getOutputIndex(), json.toString()));
            }
        }
        return ordered;
    }
}
