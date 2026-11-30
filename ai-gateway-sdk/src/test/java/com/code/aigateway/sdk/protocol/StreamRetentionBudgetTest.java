package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.error.ProtocolException;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StreamRetentionBudgetTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final String fragment = "x".repeat(StreamRetentionBudget.MAX_CHARACTERS / 64);

    @Test
    void geminiChargesParallelArgumentsAgainstOneLimitAndReleasesOnClear() {
        var state = new GeminiToolStreamState();
        state.start(UnifiedStreamEvent.toolCall("a", "lookup", 0));
        state.start(UnifiedStreamEvent.toolCall("b", "lookup", 1));
        for (int i = 0; i < 63; i++) state.append(UnifiedStreamEvent.toolCallDelta(i % 2, fragment));
        assertThatThrownBy(() -> state.append(UnifiedStreamEvent.toolCallDelta(1, fragment)))
                .isInstanceOf(ProtocolException.class).hasMessageContaining("retention limit");
        state.clear();
        state.start(UnifiedStreamEvent.toolCall("a", "lookup", 0));
        state.append(UnifiedStreamEvent.toolCallDelta(0, "{}"));
        assertThat(state.finish(mapper)).hasSize(1);
    }

    @Test
    void anthropicChargesOnlyDeferredTextAndNestedResultBlocks() {
        var state = new AnthropicToolStream();
        for (int i = 0; i < 70; i++) assertThat(state.defer(UnifiedStreamEvent.textDelta(fragment))).isFalse();
        state.defer(UnifiedStreamEvent.toolCall("a", "lookup", 0));
        var result = new UnifiedStreamEvent();
        result.setType(UnifiedStreamEvent.TYPE_CONTENT_BLOCK);
        result.setContentBlock(Map.of("content", List.of(Map.of("text", fragment))));
        for (int i = 0; i < 63; i++) state.defer(result);
        assertThatThrownBy(() -> state.defer(result)).isInstanceOf(ProtocolException.class);
        assertThat(state.finish(mapper, false)).hasSize(63);
    }

    @Test
    void manyEmptyPendingEventsAreBounded() {
        var state = new AnthropicToolStream();
        state.defer(UnifiedStreamEvent.toolCall("a", "lookup", 0));
        assertThatThrownBy(() -> {
            for (int i = 0; i < StreamRetentionBudget.MAX_ENTRIES; i++) state.defer(UnifiedStreamEvent.textDelta(""));
        }).isInstanceOf(ProtocolException.class);
    }

    @Test
    void responsesKeepsClosedSnapshotChargedUntilTerminalSerialization() {
        var adapter = new OpenAiResponsesProtocolAdapter(mapper);
        var ctx = new StreamEncodeContext("response", 0L, "model");
        for (int i = 0; i < 63; i++) adapter.encodeStreamEvent(UnifiedStreamEvent.textDelta(fragment), ctx);
        adapter.encodeStreamEvent(UnifiedStreamEvent.toolCall("a", "lookup", 0), ctx);
        assertThatThrownBy(() -> adapter.encodeStreamEvent(UnifiedStreamEvent.toolCallDelta(0, fragment), ctx))
                .isInstanceOf(ProtocolException.class);
        adapter.encodeStreamEvent(UnifiedStreamEvent.done("length"), ctx);
        assertThat(ctx.responses().output.items).isEmpty();
        assertThat(ctx.responses().output.fragments).isEmpty();
    }
}
