package com.code.aigateway.core.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 同协议回放前的原生历史修复。
 * <p>
 * 客户端协议与上游协议相同时，网关会原样回放客户端的 {@code messages} / {@code input} /
 * {@code contents}，以保留网关未建模的原生字段。但客户端裁剪历史（Claude Code、LiteLLM、
 * 各类中转都会）常留下孤儿工具结果或未应答的工具调用，上游会直接返回 400。
 * </p>
 * <p>
 * 这里在回放前对<b>原始结构</b>做与统一模型等价的配对修复：丢弃孤儿结果、为未应答调用补占位结果。
 * 所有方法都遵循"无缺陷则原样返回入参"的约定，避免无谓地改动请求体而破坏上游的 prompt cache 前缀。
 * </p>
 */
public final class NativeHistoryRepair {

    /** 被中断、没有结果回传的工具调用所使用的占位结果文本。 */
    public static final String INTERRUPTED_TOOL_RESULT =
            "Tool execution was interrupted before a result was produced.";

    /** tool 消息里的图片被挪到紧随的 user 消息时，留在 tool 消息中的关联说明。 */
    public static final String TOOL_RESULT_IMAGE_NOTE =
            "[Image returned by this tool call is attached in the following user message.]";

    /** tool 消息里的文件被挪到紧随的 user 消息时，留在 tool 消息中的关联说明。 */
    public static final String TOOL_RESULT_FILE_NOTE =
            "[File returned by this tool call is attached in the following user message.]";

    private NativeHistoryRepair() {
    }

    // ==================== OpenAI Chat ====================

    /**
     * 修复 OpenAI Chat 原生 messages：丢弃孤儿 tool 消息、为未应答 tool_calls 补占位结果，
     * 并把 tool 消息里的图片/文件挪到紧随其后的 user 消息（OpenAI 的 tool 消息只接受文本）。
     *
     * @return 无需修复时返回入参本身
     */
    public static Object repairChatMessages(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return raw;
        }
        List<Object> result = new ArrayList<>(list.size());
        Set<String> openCalls = new LinkedHashSet<>();
        Map<String, List<Map<String, Object>>> media = new LinkedHashMap<>();
        boolean changed = false;

        for (Object item : list) {
            if (!(item instanceof Map<?, ?> message)) {
                changed |= flushChatPlaceholders(result, openCalls);
                changed |= flushChatMedia(result, media);
                result.add(item);
                continue;
            }
            Object role = message.get("role");
            if (!"tool".equals(role)) {
                changed |= flushChatPlaceholders(result, openCalls);
                changed |= flushChatMedia(result, media);
            }
            if ("assistant".equals(role)) {
                if (message.get("tool_calls") instanceof List<?> calls) {
                    for (Object call : calls) {
                        if (call instanceof Map<?, ?> map && map.get("id") instanceof String id && !id.isEmpty()) {
                            openCalls.add(id);
                        }
                    }
                }
            } else if ("tool".equals(role)) {
                if (!(message.get("tool_call_id") instanceof String id) || !openCalls.contains(id)) {
                    changed = true;
                    continue;
                }
                openCalls.remove(id);
                Map<String, Object> hoisted = hoistChatToolMedia(message, id, media);
                if (hoisted != null) {
                    changed = true;
                    result.add(hoisted);
                    continue;
                }
            }
            result.add(message);
        }
        changed |= flushChatPlaceholders(result, openCalls);
        changed |= flushChatMedia(result, media);
        return changed ? result : raw;
    }

    /** tool 消息里的非文本 part 不能留在 tool 消息里，改为暂存并在工具轮结束后挪到 user 消息。 */
    private static Map<String, Object> hoistChatToolMedia(Map<?, ?> message, String toolCallId,
                                                          Map<String, List<Map<String, Object>>> media) {
        if (!(message.get("content") instanceof List<?> parts)) {
            return null;
        }
        List<Object> textParts = new ArrayList<>();
        List<Map<String, Object>> hoisted = new ArrayList<>();
        for (Object part : parts) {
            if (part instanceof Map<?, ?> map && !"text".equals(map.get("type"))) {
                hoisted.add(copyMap(map));
            } else {
                textParts.add(part);
            }
        }
        if (hoisted.isEmpty()) {
            return null;
        }
        media.put(toolCallId, hoisted);
        List<Object> kept = new ArrayList<>(textParts);
        kept.add(Map.of("type", "text", "text",
                allImages(hoisted) ? TOOL_RESULT_IMAGE_NOTE : TOOL_RESULT_FILE_NOTE));
        Map<String, Object> copy = copyMap(message);
        copy.put("content", kept);
        return copy;
    }

    private static boolean flushChatPlaceholders(List<Object> result, Set<String> openCalls) {
        if (openCalls.isEmpty()) {
            return false;
        }
        for (String id : openCalls) {
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("role", "tool");
            tool.put("tool_call_id", id);
            tool.put("content", INTERRUPTED_TOOL_RESULT);
            result.add(tool);
        }
        openCalls.clear();
        return true;
    }

    private static boolean flushChatMedia(List<Object> result, Map<String, List<Map<String, Object>>> media) {
        if (media.isEmpty()) {
            return false;
        }
        List<Object> parts = new ArrayList<>();
        for (Map.Entry<String, List<Map<String, Object>>> entry : media.entrySet()) {
            List<Map<String, Object>> items = entry.getValue();
            parts.add(Map.of("type", "text", "text", mediaNote(entry.getKey(), items)));
            parts.addAll(items);
        }
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("role", "user");
        user.put("content", parts);
        result.add(user);
        media.clear();
        return true;
    }

    /**
     * 每个 tool_call 一条带 tool_call_id 的说明，图片与文件分别措辞，便于模型把附件与工具结果对应。
     *
     * @param allImages 是否全部为图片 part
     * @param anyImages 是否包含图片 part
     */
    public static String mediaNote(String toolCallId, int count, boolean allImages, boolean anyImages) {
        if (allImages) {
            return count == 1
                    ? "[Image returned by tool call " + toolCallId + "]"
                    : "[" + count + " images returned by tool call " + toolCallId + "]";
        }
        if (!anyImages) {
            return count == 1
                    ? "[File returned by tool call " + toolCallId + "]"
                    : "[" + count + " files returned by tool call " + toolCallId + "]";
        }
        return "[" + count + " attachments returned by tool call " + toolCallId + "]";
    }

    private static String mediaNote(String toolCallId, List<Map<String, Object>> items) {
        boolean anyImages = items.stream().anyMatch(part -> "image_url".equals(part.get("type")));
        return mediaNote(toolCallId, items.size(), allImages(items), anyImages);
    }

    private static boolean allImages(List<Map<String, Object>> items) {
        return items.stream().allMatch(part -> "image_url".equals(part.get("type")));
    }

    // ==================== Anthropic Messages ====================

    /**
     * 修复 Anthropic 原生 messages：丢弃孤儿 tool_result、为未应答 tool_use 补占位 tool_result。
     * <p>tool_result 块保持在 user 消息内容的最前面，符合 Anthropic 对工具结果位置的要求。</p>
     *
     * @return 无需修复时返回入参本身
     */
    public static Object repairAnthropicMessages(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return raw;
        }
        List<Object> result = new ArrayList<>(list.size());
        List<String> pending = new ArrayList<>();
        boolean changed = false;

        for (Object item : list) {
            if (!(item instanceof Map<?, ?> message)) {
                changed |= flushAnthropicPlaceholders(result, pending);
                result.add(item);
                continue;
            }
            Object role = message.get("role");
            if ("user".equals(role)) {
                Map<String, Object> repaired = repairAnthropicUserMessage(message, pending);
                if (repaired == null) {
                    changed = true;
                    continue;
                }
                if (repaired != message) {
                    changed = true;
                }
                result.add(repaired);
                continue;
            }
            changed |= flushAnthropicPlaceholders(result, pending);
            if ("assistant".equals(role) && message.get("content") instanceof List<?> blocks) {
                for (Object block : blocks) {
                    if (block instanceof Map<?, ?> map && "tool_use".equals(map.get("type"))
                            && map.get("id") instanceof String id && !id.isEmpty()) {
                        pending.add(id);
                    }
                }
            }
            result.add(message);
        }
        changed |= flushAnthropicPlaceholders(result, pending);
        return changed ? result : raw;
    }

    /**
     * @return 入参本身表示无需修改；null 表示整条消息应被丢弃
     */
    private static Map<String, Object> repairAnthropicUserMessage(Map<?, ?> message, List<String> pending) {
        Object content = message.get("content");
        List<Object> blocks = new ArrayList<>();
        if (content instanceof List<?> list) {
            blocks.addAll(list);
        } else if (content instanceof String text && !text.isEmpty()) {
            blocks.add(Map.of("type", "text", "text", text));
        }

        List<Object> keptResults = new ArrayList<>();
        List<Object> others = new ArrayList<>();
        Set<String> answered = new LinkedHashSet<>();
        boolean modified = false;
        for (Object block : blocks) {
            if (block instanceof Map<?, ?> map && "tool_result".equals(map.get("type"))) {
                if (map.get("tool_use_id") instanceof String id && pending.contains(id) && answered.add(id)) {
                    keptResults.add(block);
                } else {
                    modified = true;
                }
            } else {
                others.add(block);
            }
        }

        List<Object> placeholders = new ArrayList<>();
        for (String id : pending) {
            if (!answered.contains(id)) {
                placeholders.add(anthropicPlaceholderResult(id));
                modified = true;
            }
        }
        pending.clear();
        if (!modified) {
            return copyOf(message);
        }

        List<Object> merged = new ArrayList<>();
        merged.addAll(keptResults);
        merged.addAll(placeholders);
        merged.addAll(others);
        if (merged.isEmpty()) {
            return null;
        }
        Map<String, Object> copy = copyMap(message);
        copy.put("content", merged);
        return copy;
    }

    private static boolean flushAnthropicPlaceholders(List<Object> result, List<String> pending) {
        if (pending.isEmpty()) {
            return false;
        }
        List<Object> blocks = new ArrayList<>();
        for (String id : pending) {
            blocks.add(anthropicPlaceholderResult(id));
        }
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("role", "user");
        user.put("content", blocks);
        result.add(user);
        pending.clear();
        return true;
    }

    private static Map<String, Object> anthropicPlaceholderResult(String toolUseId) {
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "tool_result");
        block.put("tool_use_id", toolUseId);
        block.put("content", INTERRUPTED_TOOL_RESULT);
        block.put("is_error", true);
        return block;
    }

    // ==================== Gemini ====================

    /**
     * 修复 Gemini 原生 contents：丢弃孤儿 functionResponse、为未应答 functionCall 补占位结果，
     * 并在目标模型要求时给缺少 {@code thoughtSignature} 的 functionCall 注入占位签名。
     *
     * @param requireThoughtSignature 目标模型是否要求 functionCall 携带 thoughtSignature
     * @param signaturePlaceholder    缺失签名时注入的占位值
     * @return 无需修复时返回入参本身
     */
    public static Object repairGeminiContents(Object raw, boolean requireThoughtSignature, String signaturePlaceholder) {
        if (!(raw instanceof List<?> list)) {
            return raw;
        }
        List<Object> result = new ArrayList<>(list.size());
        List<String> pending = new ArrayList<>();
        boolean changed = false;

        for (Object item : list) {
            if (!(item instanceof Map<?, ?> turn)) {
                changed |= flushGeminiPlaceholders(result, pending);
                result.add(item);
                continue;
            }
            if ("model".equals(turn.get("role"))) {
                changed |= flushGeminiPlaceholders(result, pending);
                Map<String, Object> repaired = repairGeminiModelTurn(turn, pending,
                        requireThoughtSignature, signaturePlaceholder);
                if (repaired != turn) {
                    changed = true;
                }
                result.add(repaired);
            } else {
                Map<String, Object> repaired = repairGeminiResponseTurn(turn, pending);
                if (repaired == null) {
                    changed = true;
                    continue;
                }
                if (repaired != turn) {
                    changed = true;
                }
                result.add(repaired);
            }
        }
        changed |= flushGeminiPlaceholders(result, pending);
        return changed ? result : raw;
    }

    private static Map<String, Object> repairGeminiModelTurn(Map<?, ?> turn, List<String> pending,
                                                             boolean requireThoughtSignature, String signaturePlaceholder) {
        if (!(turn.get("parts") instanceof List<?> parts)) {
            return copyOf(turn);
        }
        List<Object> repaired = new ArrayList<>(parts.size());
        boolean modified = false;
        for (Object part : parts) {
            if (!(part instanceof Map<?, ?> map) || !(map.get("functionCall") instanceof Map<?, ?> call)) {
                repaired.add(part);
                continue;
            }
            String name = call.get("name") instanceof String value && !value.isBlank() ? value : "tool";
            pending.add(name);
            if (requireThoughtSignature && !map.containsKey("thoughtSignature")) {
                Map<String, Object> copy = copyMap(map);
                copy.put("thoughtSignature", signaturePlaceholder);
                repaired.add(copy);
                modified = true;
            } else {
                repaired.add(part);
            }
        }
        if (!modified) {
            return copyOf(turn);
        }
        Map<String, Object> copy = copyMap(turn);
        copy.put("parts", repaired);
        return copy;
    }

    /**
     * @return 入参本身表示无需修改；null 表示整轮内容应被丢弃
     */
    private static Map<String, Object> repairGeminiResponseTurn(Map<?, ?> turn, List<String> pending) {
        if (!(turn.get("parts") instanceof List<?> parts)) {
            pending.clear();
            return copyOf(turn);
        }
        List<Object> keptResponses = new ArrayList<>();
        List<Object> others = new ArrayList<>();
        boolean modified = false;
        for (Object part : parts) {
            if (part instanceof Map<?, ?> map && map.get("functionResponse") instanceof Map<?, ?> response) {
                String name = response.get("name") instanceof String value ? value : null;
                if (name != null && pending.remove(name)) {
                    keptResponses.add(part);
                } else {
                    modified = true;
                }
            } else {
                others.add(part);
            }
        }
        List<Object> placeholders = new ArrayList<>();
        for (String name : pending) {
            placeholders.add(geminiPlaceholderResponse(name));
            modified = true;
        }
        pending.clear();
        if (!modified) {
            return copyOf(turn);
        }
        List<Object> merged = new ArrayList<>();
        merged.addAll(keptResponses);
        merged.addAll(placeholders);
        merged.addAll(others);
        if (merged.isEmpty()) {
            return null;
        }
        Map<String, Object> copy = copyMap(turn);
        copy.put("parts", merged);
        return copy;
    }

    private static boolean flushGeminiPlaceholders(List<Object> result, List<String> pending) {
        if (pending.isEmpty()) {
            return false;
        }
        List<Object> parts = new ArrayList<>();
        for (String name : pending) {
            parts.add(geminiPlaceholderResponse(name));
        }
        Map<String, Object> turn = new LinkedHashMap<>();
        turn.put("role", "user");
        turn.put("parts", parts);
        result.add(turn);
        pending.clear();
        return true;
    }

    private static Map<String, Object> geminiPlaceholderResponse(String name) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("name", name);
        response.put("response", Map.of("error", INTERRUPTED_TOOL_RESULT));
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("functionResponse", response);
        return part;
    }

    // ==================== OpenAI Responses ====================

    /**
     * 修复 Responses 原生 input：丢弃孤儿 function_call_output、为未应答 function_call 补占位输出。
     *
     * @return 无需修复时返回入参本身
     */
    public static Object repairResponsesInput(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return raw;
        }
        Set<String> calls = new LinkedHashSet<>();
        Set<String> answered = new LinkedHashSet<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map) || !(map.get("call_id") instanceof String id) || id.isEmpty()) {
                continue;
            }
            String type = String.valueOf(map.get("type"));
            if ("function_call".equals(type) || "custom_tool_call".equals(type)) {
                calls.add(id);
            } else if ("function_call_output".equals(type) || "custom_tool_call_output".equals(type)) {
                answered.add(id);
            }
        }

        List<Object> result = new ArrayList<>(list.size());
        boolean changed = false;
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                result.add(item);
                continue;
            }
            String type = String.valueOf(map.get("type"));
            boolean isOutput = "function_call_output".equals(type) || "custom_tool_call_output".equals(type);
            boolean isCall = "function_call".equals(type) || "custom_tool_call".equals(type);
            String callId = map.get("call_id") instanceof String id && !id.isEmpty() ? id : null;
            if (isOutput && (callId == null || !calls.contains(callId))) {
                changed = true;
                continue;
            }
            result.add(item);
            if (isCall && callId != null && !answered.contains(callId)) {
                Map<String, Object> placeholder = new LinkedHashMap<>();
                placeholder.put("type", "function_call".equals(type) ? "function_call_output" : "custom_tool_call_output");
                placeholder.put("call_id", callId);
                placeholder.put("output", INTERRUPTED_TOOL_RESULT);
                result.add(placeholder);
                changed = true;
            }
        }
        return changed ? result : raw;
    }

    // ==================== 工具方法 ====================

    /** 浅拷贝并只保留字符串键，避免修改客户端原始对象。 */
    private static Map<String, Object> copyMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> {
            if (key instanceof String name) {
                copy.put(name, value);
            }
        });
        return copy;
    }

    /**
     * 未修改时返回入参本身，便于调用方用 {@code ==} 判断是否发生改动。
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> copyOf(Map<?, ?> source) {
        return (Map<String, Object>) source;
    }
}
