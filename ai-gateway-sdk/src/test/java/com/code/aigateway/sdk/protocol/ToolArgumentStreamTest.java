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
        // 空参数属于合法的零参数工具调用，不在拒绝之列
        for (String arguments : List.of("null", "[]", "{\"key\":", "{} {}")) {
            var ctx = new StreamEncodeContext("r", 1, "m");
            adapter.encodeStreamEvent(UnifiedStreamEvent.toolCall("a", "lookup", 0), ctx);
            adapter.encodeStreamEvent(UnifiedStreamEvent.toolCallDelta(0, arguments), ctx);
            assertThatThrownBy(() -> adapter.encodeStreamEvent(UnifiedStreamEvent.done("tool_calls"), ctx))
                    .isInstanceOf(ProtocolException.class).hasMessageContaining("complete JSON object");
        }
        var ctx = new StreamEncodeContext("r", 1, "m");
        adapter.encodeStreamEvent(UnifiedStreamEvent.toolCall("a", "lookup", 0), ctx);
        adapter.encodeStreamEvent(UnifiedStreamEvent.toolCallDelta(0, "{}"), ctx);
        assertThat(adapter.encodeStreamEvent(UnifiedStreamEvent.done("tool_calls"), ctx)).isNotEmpty();
    }

    /** 零参数工具调用：全程没有任何参数分片也必须正常收尾。 */
    @ParameterizedTest
    @MethodSource("adapters")
    void zeroArgumentToolCallFinishesSuccessfully(ProtocolAdapter adapter) {
        var ctx = new StreamEncodeContext("r", 1, "m");
        adapter.encodeStreamEvent(UnifiedStreamEvent.toolCall("a", "get_time", 0), ctx);
        assertThat(adapter.encodeStreamEvent(UnifiedStreamEvent.done("tool_calls"), ctx)).isNotEmpty();
    }

    /** 空串参数分片与缺失分片等价，同样按零参数调用收尾。 */
    @ParameterizedTest
    @MethodSource("adapters")
    void blankArgumentDeltaFinishesSuccessfully(ProtocolAdapter adapter) {
        var ctx = new StreamEncodeContext("r", 1, "m");
        adapter.encodeStreamEvent(UnifiedStreamEvent.toolCall("a", "get_time", 0), ctx);
        adapter.encodeStreamEvent(UnifiedStreamEvent.toolCallDelta(0, ""), ctx);
        assertThat(adapter.encodeStreamEvent(UnifiedStreamEvent.done("tool_calls"), ctx)).isNotEmpty();
    }
}
