package com.code.aigateway.provider.anthropic;

import com.code.aigateway.sdk.model.UnifiedStreamEvent;
import com.code.aigateway.sdk.protocol.StreamRetentionBudget;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.sdk.error.ErrorCode;
import java.util.Map;
import java.util.HashMap;

/**
 * Anthropic 流式解析状态跟踪器
 */
class AnthropicStreamState {
    String messageId;
    Integer inputTokens;
    /** Anthropic 原始 input_tokens（归一化前保存，用于协议编码还原） */
    Integer rawInputTokens;
    Integer outputTokens;
    Integer cachedInputTokens;
    Integer cacheCreationInputTokens;
    Integer cacheCreation5mInputTokens;
    Integer cacheCreation1hInputTokens;
    Integer totalTokens;
    final Map<Integer, String> toolIds = new HashMap<>();
    final java.util.Set<Integer> explicitEmptyInputs = new java.util.HashSet<>();
    final StreamRetentionBudget budget = new StreamRetentionBudget();
    UnifiedStreamEvent pendingEnd;

    /** 当前服务器端工具 content block 类型（server_tool_use/web_search_tool_result/code_execution_tool_result） */
    private StringBuilder serverArguments;
    private StringBuilder serverText;
    /** 当前服务器端工具 content block 的完整数据（在 content_block_start 时捕获） */
    Map<String, Object> currentServerToolBlock;
    /** 当前服务器端工具 content block 的上游 index */
    int currentServerToolIndex = -1;

    /** Reserve only the identity retained between an ordinary call's start and stop. */
    void openTool(int index, String id) {
        if (index < 0 || id == null || id.isBlank() || index == currentServerToolIndex || toolIds.containsKey(index)) {
            throw malformed("Invalid Anthropic tool_use identity");
        }
        budget.reserveEntry();
        budget.reserveText(id);
        toolIds.put(index, id);
    }

    /** Return the allowance as soon as the call closes. */
    String closeTool(int index) {
        String id = toolIds.remove(index);
        if (id != null) {
            budget.releaseEntry();
            budget.releaseCharacters(id.length());
        }
        return id;
    }

    /** Charge the complete hosted block before retaining it across frames. */
    void openServer(int index, Map<String, Object> block) {
        if (index < 0 || currentServerToolBlock != null || toolIds.containsKey(index)) {
            throw malformed("Overlapping Anthropic server tool block");
        }
        budget.reserveJson(block);
        currentServerToolIndex = index;
        currentServerToolBlock = block;
    }

    /** Append each retained fragment once, including text sent as many small deltas. */
    void appendServer(String value, boolean input) {
        if (value.isEmpty()) return;
        budget.reserveText(value);
        if (input) {
            if (serverArguments == null) serverArguments = new StringBuilder();
            serverArguments.append(value);
        } else {
            if (serverText == null) serverText = new StringBuilder();
            serverText.append(value);
        }
    }

    /** Release the reserved tree before materializing the final content event. */
    Map<String, Object> closeServer() {
        Map<String, Object> block = currentServerToolBlock;
        budget.releaseJson(block);
        if (serverArguments != null) {
            budget.releaseCharacters(serverArguments.length());
            block.put("input", serverArguments.toString());
        }
        if (serverText != null) {
            budget.releaseCharacters(serverText.length());
            var result = new java.util.ArrayList<Object>();
            if (block.get("content") instanceof java.util.List<?> items) result.addAll(items);
            result.add(Map.of("type", "text", "text", serverText.toString()));
            block.put("content", result);
        }
        serverText = null;
        serverArguments = null;
        currentServerToolBlock = null;
        currentServerToolIndex = -1;
        return block;
    }

    /** Drop per-subscription references on completion, failure or cancellation. */
    void clear() {
        toolIds.clear();
        explicitEmptyInputs.clear();
        serverText = null;
        serverArguments = null;
        currentServerToolBlock = null;
        currentServerToolIndex = -1;
        pendingEnd = null;
        budget.clear();
    }

    private GatewayException malformed(String message) {
        return new GatewayException(ErrorCode.STREAM_PARSE_ERROR, message);
    }
}
