package com.code.aigateway.sdk.protocol;

import com.code.aigateway.sdk.error.ProtocolException;
import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ToolArgumentStreamTest {
    static Stream<ProtocolAdapter> adapters() {
        var mapper = new ObjectMapper();
        return Stream.of(new OpenAiChatProtocolAdapter(mapper), new OpenAiResponsesProtocolAdapter(mapper),
                new AnthropicProtocolAdapter(mapper), new GeminiProtocolAdapter(mapper));
    }

    @ParameterizedTest
    @MethodSource("adapters")
    void successfulFinishRequiresAnExplicitCompleteObject(ProtocolAdapter adapter) {
        for (String arguments : List.of("", "null", "[]", "{\"key\":", "{} {}")) {
            var ctx = new StreamEncodeContext("r", 1, "m");
            adapter.encodeStreamEvent(UnifiedStreamEvent.toolCall("a", "lookup", 0), ctx);
            if (!arguments.isEmpty()) adapter.encodeStreamEvent(UnifiedStreamEvent.toolCallDelta(0, arguments), ctx);
            assertThatThrownBy(() -> adapter.encodeStreamEvent(UnifiedStreamEvent.done("tool_calls"), ctx))
                    .isInstanceOf(ProtocolException.class).hasMessageContaining("complete JSON object");
        }
        var ctx = new StreamEncodeContext("r", 1, "m");
        adapter.encodeStreamEvent(UnifiedStreamEvent.toolCall("a", "lookup", 0), ctx);
        adapter.encodeStreamEvent(UnifiedStreamEvent.toolCallDelta(0, "{}"), ctx);
        assertThat(adapter.encodeStreamEvent(UnifiedStreamEvent.done("tool_calls"), ctx)).isNotEmpty();
    }
}
