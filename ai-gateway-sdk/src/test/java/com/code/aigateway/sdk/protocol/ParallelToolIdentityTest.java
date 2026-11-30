package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.error.ProtocolException;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ParallelToolIdentityTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    static Stream<ProtocolAdapter> adapters() {
        return Stream.of(new OpenAiChatProtocolAdapter(MAPPER), new OpenAiResponsesProtocolAdapter(MAPPER),
                new AnthropicProtocolAdapter(MAPPER), new GeminiProtocolAdapter(MAPPER));
    }

    @ParameterizedTest
    @MethodSource("adapters")
    void acceptsReverseOrderAndChecksEveryExplicitIdentifier(ProtocolAdapter adapter) throws Exception {
        var ctx = new StreamEncodeContext("r", 1, "m", MAPPER);
        adapter.encodeStreamEvent(start("ia", "a", 0), ctx);
        adapter.encodeStreamEvent(start("ib", "b", 1), ctx);

        assertThatThrownBy(() -> adapter.encodeStreamEvent(delta("ib", "a", 0, "{}"), ctx))
                .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> adapter.encodeStreamEvent(delta(null, "unknown", 0, "{}"), ctx))
                .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> adapter.encodeStreamEvent(delta("ia", null, 42, "{}"), ctx))
                .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> adapter.encodeStreamEvent(delta(null, null, null, "{}"), ctx))
                .isInstanceOf(ProtocolException.class);
        assertThatThrownBy(() -> adapter.encodeStreamEvent(start("ic", "a", 2), ctx))
                .isInstanceOf(ProtocolException.class);

        var second = adapter.encodeStreamEvent(delta("ib", null, null, "{\"b\":2}"), ctx);
        var first = adapter.encodeStreamEvent(delta(null, "a", null, "{\"a\":"), ctx);
        adapter.encodeStreamEvent(delta(null, null, 0, "1}"), ctx);
        adapter.encodeStreamEvent(UnifiedStreamEvent.done("tool_calls"), ctx);
        if (adapter instanceof OpenAiChatProtocolAdapter) {
            assertThat(MAPPER.readTree(second.get(0).data()).at("/choices/0/delta/tool_calls/0/index").intValue()).isEqualTo(1);
            assertThat(MAPPER.readTree(first.get(0).data()).at("/choices/0/delta/tool_calls/0/index").intValue()).isZero();
        }
    }

    private static UnifiedStreamEvent start(String item, String call, Integer index) {
        var event = UnifiedStreamEvent.toolCall(call, "search", index);
        event.setItemId(item);
        return event;
    }

    private static UnifiedStreamEvent delta(String item, String call, Integer index, String args) {
        var event = UnifiedStreamEvent.toolCallDelta(index, args);
        event.setItemId(item);
        event.setToolCallId(call);
        return event;
    }
}
