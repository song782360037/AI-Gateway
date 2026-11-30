package com.code.aigateway.provider.anthropic;

import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.sdk.error.ProtocolException;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AnthropicStreamStateTest {
    @Test
    void ordinaryAndHostedToolsShareOneCharacterBudget() {
        var state = new AnthropicStreamState();
        String chunk = "x".repeat(1024 * 1024);
        state.openTool(0, chunk);
        state.openServer(1, new HashMap<>(Map.of("content", List.of(chunk))));
        state.appendServer(chunk, false);
        assertThrows(ProtocolException.class, () -> state.appendServer(chunk, false));
        assertEquals(chunk, state.closeTool(0));
        state.appendServer(chunk, false);
        assertEquals(List.of(chunk, Map.of("type", "text", "text", chunk + chunk)), state.closeServer().get("content"));
        state.openTool(0, chunk.repeat(4));
        state.clear();
        assertTrue(state.toolIds.isEmpty());
    }

    @Test
    void fragmentedArgumentsAreReleasedAfterEachBlock() {
        var state = new AnthropicStreamState();
        for (int block = 0; block < 10; block++) {
            state.openServer(block, new HashMap<>(Map.of("type", "server_tool_use", "input", Map.of())));
            String chunk = "abcd".repeat(256);
            for (int i = 0; i < 1000; i++) state.appendServer(chunk, true);
            assertEquals(chunk.repeat(1000), state.closeServer().get("input"));
        }
    }

    @Test
    void validatesOverlapAndBoundsOpenSlotsIndependentlyOfIdSize() {
        var state = new AnthropicStreamState();
        state.openServer(0, Map.of());
        assertThrows(GatewayException.class, () -> state.openTool(0, "a"));
        assertThrows(GatewayException.class, () -> state.openServer(1, Map.of()));
        state.closeServer();
        for (int i = 0; i < 16 * 1024; i++) state.openTool(i, "a");
        assertThrows(ProtocolException.class, () -> state.openTool(16 * 1024, "b"));
        state.closeTool(0);
        state.openTool(16 * 1024, "b");
    }
}
