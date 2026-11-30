package com.code.aigateway.core.token;

import com.code.aigateway.sdk.model.UnifiedMessage;
import com.code.aigateway.sdk.model.UnifiedPart;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedResponseFormat;
import com.code.aigateway.sdk.model.UnifiedTool;
import com.code.aigateway.sdk.model.UnifiedToolCall;

import java.util.List;
import java.util.Map;

/** 遍历实际输入字段。图片按视觉输入预算估算，忽略传输层的 Base64 编码长度。 */
public final class RequestTokenEstimate {
    private static final int IMAGE_BUDGET = 1024;
    private RequestTokenEstimate() {}

    /** 路由时模型尚未选定，采用线性估算，避免在请求线程上对长历史执行 BPE。 */
    public static int forRouting(UnifiedRequest request) {
        Counter counter = new Counter();
        Map<String, Object> nativeHistory = request.getNativeHistory() == null ? Map.of() : request.getNativeHistory();
        boolean hasNativeMessages = nativeHistory.containsKey("messages") || nativeHistory.containsKey("contents")
                || nativeHistory.containsKey("input");
        // Chat 的 system 消息保留在 messages；其他三种协议另有系统提示字段。
        if (nativeHistory.containsKey("system") || nativeHistory.containsKey("instructions") || nativeHistory.containsKey("systemInstruction")) {
            counter.value(nativeHistory.get("system"));
            counter.value(nativeHistory.get("instructions"));
            counter.value(nativeHistory.get("systemInstruction"), Position.GEMINI_CONTENT);
        } else if (!hasNativeMessages || !nativeHistory.containsKey("messages")
                || "anthropic".equals(request.getRequestProtocol())) {
            counter.value(request.getSystemPrompt());
        }
        if (hasNativeMessages) {
            counter.value(nativeHistory.get("messages"), Position.MESSAGE);
            counter.value(nativeHistory.get("contents"), Position.GEMINI_CONTENT);
            counter.value(nativeHistory.get("input"), Position.RESPONSES_ITEM);
        } else if (request.getMessages() != null) {
            for (UnifiedMessage message : request.getMessages()) counter.message(message);
        }
        if (nativeHistory.containsKey("tools")) {
            counter.value(nativeHistory.get("tools"));
        } else if (request.getTools() != null) {
            for (UnifiedTool tool : request.getTools()) {
                counter.value(tool.getName());
                counter.value(tool.getType());
                counter.value(tool.getDescription());
                counter.value(tool.getInputSchema());
                counter.value(tool.getAllowedCallers());
            }
        }
        if (nativeHistory.containsKey("tool_choice")) {
            counter.value(nativeHistory.get("tool_choice"));
        } else if (request.getToolChoice() != null) {
            counter.value(request.getToolChoice().getType());
            counter.value(request.getToolChoice().getToolName());
        }
        UnifiedResponseFormat format = request.getResponseFormat() != null ? request.getResponseFormat()
                : request.getGenerationConfig() == null ? null : request.getGenerationConfig().getResponseFormat();
        if (format != null) {
            counter.value(format.getType());
            counter.value(format.getName());
            counter.value(format.getSchema());
        }
        return (int) Math.min(Integer.MAX_VALUE, Math.max(1L, counter.tokens));
    }

    /** 原生历史中的内容块位置；工具参数、schema 和不透明原生项均按普通 JSON 估算。 */
    private enum Position { JSON, MESSAGE, CONTENT_BLOCK, RESPONSES_ITEM, GEMINI_CONTENT, GEMINI_PART }

    private static final class Counter {
        private long tokens;

        /** 计入客户端回放的内容块、调用元数据、参数及结果。 */
        private void message(UnifiedMessage message) {
            tokens += 4;
            value(message.getRole());
            value(message.getToolCallId());
            value(message.getToolName());
            if (message.getToolCalls() != null) {
                for (UnifiedToolCall call : message.getToolCalls()) {
                    value(call.getId());
                    value(call.getToolName());
                    value(call.getArgumentsJson());
                    value(call.getThoughtSignature());
                }
            }
            if (message.getParts() == null) return;
            for (UnifiedPart part : message.getParts()) {
                if (UnifiedPart.TYPE_IMAGE.equals(part.getType())) {
                    tokens += IMAGE_BUDGET;
                } else {
                    value(part.getText());
                    value(part.getUrl());
                    value(part.getFileUri());
                    value(part.getBase64Data());
                }
                value(part.getAttributes());
            }
        }

        /** 逐项估算结构化 JSON，避免将整份历史或 schema 再序列化成大字符串。 */
        private void value(Object node) {
            value(node, Position.JSON);
        }

        /** 仅在协议声明的内容块位置，将图像编码替换为视觉输入预算。 */
        private void value(Object node, Position position) {
            if (node instanceof String text) {
                tokens += estimateText(text);
            } else if (node instanceof List<?> items) {
                tokens += 2;
                for (Object item : items) value(item, position);
            } else if (node instanceof Map<?, ?> fields) {
                Object type = fields.get("type");
                if (position == Position.CONTENT_BLOCK && ("image".equals(type) || "image_url".equals(type) || "input_image".equals(type))) {
                    tokens += IMAGE_BUDGET;
                    return;
                }
                tokens += 2;
                for (var entry : fields.entrySet()) {
                    tokens += 2;
                    String key = String.valueOf(entry.getKey());
                    value(key);
                    Object child = entry.getValue();
                    if (position == Position.GEMINI_PART && ("inlineData".equals(key) || "fileData".equals(key))
                            && child instanceof Map<?, ?> file && file.get("mimeType") instanceof String mime && mime.startsWith("image/")) {
                        tokens += IMAGE_BUDGET;
                    } else {
                        value(child, fieldPosition(position, fields, key));
                    }
                }
            } else if (node != null) {
                tokens += estimateText(String.valueOf(node));
            }
        }

        /** 只沿协议定义的子字段进入媒体内容块。 */
        private Position fieldPosition(Position parent, Map<?, ?> fields, String key) {
            Object type = fields.get("type");
            return switch (parent) {
                case MESSAGE -> "content".equals(key) ? Position.CONTENT_BLOCK : Position.JSON;
                case CONTENT_BLOCK -> "tool_result".equals(type) && "content".equals(key) ? Position.CONTENT_BLOCK : Position.JSON;
                case RESPONSES_ITEM -> {
                    boolean messageContent = "content".equals(key) && ("message".equals(type) || type == null && fields.containsKey("role"));
                    boolean toolOutput = "function_call_output".equals(type) && "output".equals(key);
                    yield messageContent || toolOutput ? Position.CONTENT_BLOCK : Position.JSON;
                }
                case GEMINI_CONTENT -> "parts".equals(key) ? Position.GEMINI_PART : Position.JSON;
                case GEMINI_PART -> "functionResponse".equals(key) ? Position.GEMINI_CONTENT : Position.JSON;
                case JSON -> Position.JSON;
            };
        }

        /** ASCII 文本以四个字符为单位，非 ASCII 按 Unicode 码点估算。 */
        private int estimateText(String text) {
            long units = 0;
            for (int i = 0; i < text.length();) {
                int cp = text.codePointAt(i);
                units += cp < 128 ? 1 : 4;
                i += Character.charCount(cp);
            }
            return (int) ((units + 3) / 4);
        }
    }
}
