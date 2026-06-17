package com.code.aigateway.provider.anthropic;

import java.util.Map;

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
    Integer totalTokens;
    String currentToolId;
    String currentToolName;
    StringBuilder currentToolArgs;
    int currentToolIndex = -1;

    /** 当前服务器端工具 content block 类型（server_tool_use/web_search_tool_result/code_execution_tool_result） */
    String currentServerToolType;
    /** 当前服务器端工具 content block 的完整数据（在 content_block_start 时捕获） */
    Map<String, Object> currentServerToolBlock;
    /** 当前服务器端工具 content block 的上游 index */
    int currentServerToolIndex = -1;
}
