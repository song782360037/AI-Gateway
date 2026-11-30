package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.error.ProtocolException;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.Map;

/** Validate each Chat choice's streamed arguments before emitting a successful finish_reason. */
final class ChatToolArgumentStream {
    private final Map<Integer, Map<Integer, StringBuilder>> choices = new HashMap<>();
    private final StreamRetentionBudget budget;

    /** Share the stream allowance with Chat's tool identity tables. */
    ChatToolArgumentStream(StreamRetentionBudget budget) { this.budget = budget; }

    /** A provider has started a call in an already resolved output slot. */
    void open(UnifiedStreamEvent event, int index) {
        int choice = event.getChoiceIndex() == null ? 0 : event.getChoiceIndex();
        budget.reserveEntry();
        if (choices.computeIfAbsent(choice, ignored -> new HashMap<>()).putIfAbsent(index, new StringBuilder()) != null) {
            throw new ProtocolException(ErrorCode.STREAM_PARSE_ERROR, "Duplicate Chat tool call");
        }
    }

    /** Account for a fragment before retaining it for validation. */
    void append(UnifiedStreamEvent event, int index) {
        int choice = event.getChoiceIndex() == null ? 0 : event.getChoiceIndex();
        StringBuilder args = choices.getOrDefault(choice, Map.of()).get(index);
        if (args == null) throw new ProtocolException(ErrorCode.STREAM_PARSE_ERROR, "Unmatched Chat tool argument delta");
        String fragment = event.getArgumentsDelta();
        if (fragment != null) {
            budget.reserveText(fragment);
            args.append(fragment);
        }
    }

    /** Validate completed calls and release their retained fragments at the choice boundary. */
    void finish(ObjectMapper mapper, UnifiedStreamEvent event) {
        int choice = event.getOutputIndex() == null ? 0 : event.getOutputIndex();
        Map<Integer, StringBuilder> calls = choices.remove(choice);
        if (calls == null) return;
        for (var call : calls.entrySet()) {
            StringBuilder args = call.getValue();
            budget.releaseCharacters(args.length());
            budget.releaseEntry();
            if (!GenerationLimits.isIncomplete(event.getFinishReason())) {
                ToolArguments.read(mapper, args.toString(), ErrorCode.STREAM_PARSE_ERROR,
                        "choices[" + choice + "].tool_calls[" + call.getKey() + "].function.arguments");
            }
        }
    }

    /** Release a failed or cancelled stream without validating it as a successful completion. */
    void clear() {
        choices.clear();
    }
}
