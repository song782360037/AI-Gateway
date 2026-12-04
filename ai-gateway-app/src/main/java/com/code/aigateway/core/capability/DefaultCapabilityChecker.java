package com.code.aigateway.core.capability;

import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.core.router.RouteResult;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.provider.ProviderType;
import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.model.UnifiedMessage;
import com.code.aigateway.sdk.model.UnifiedPart;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 默认能力检查器
 * <p>
 * 当前阶段 tools、tool_choice、thinking、reasoning 等能力优先交由
 * Parser 与 ProviderClient 做语义归一和协议映射。
 * 这里仅保留最轻量的兜底入口，避免在主链路提前拦截可转换场景。
 * </p>
 *
 * @author sst
 */
@Component
public class DefaultCapabilityChecker implements CapabilityChecker {

    /**
     * 验证请求能力
     * <p>
     * reasoning / thinking 跨协议场景允许继续透传，由目标 ProviderClient
     * 在出站阶段完成字段映射，不在这里直接 reject。
     * </p>
     *
     * @param request      统一的请求模型
     * @param routeResult  路由结果
     */
    @Override
    public void validate(UnifiedRequest request, RouteResult routeResult) {
        ProviderType provider = routeResult.getProviderType();
        validateResponsesTools(request, provider);
        Integer n = request.getGenerationConfig() == null ? null : request.getGenerationConfig().getN();
        if (n != null && n > 1 && provider != ProviderType.OPENAI && provider != ProviderType.GEMINI) {
            throw unsupported("n", "This upstream does not support multiple choices (n > 1)");
        }
        if (provider != ProviderType.ANTHROPIC) {
            String param = request.anthropicServerToolParam();
            if (param != null) {
                throw unsupported(param, "Anthropic server tool execution and its history require an Anthropic upstream");
            }
        }
        if (("rerank".equals(request.getRequestProtocol()) || "openai-embedding".equals(request.getRequestProtocol()))
                && provider != ProviderType.OPENAI) {
            throw unsupported("model", "This provider does not implement " + request.getRequestProtocol());
        }
        if (provider != ProviderType.GEMINI && "gemini".equals(request.getRequestProtocol())
                && request.getTools() != null && request.getTools().stream().anyMatch(tool ->
                "google_search".equals(tool.getType()) || "code_execution".equals(tool.getType()))) {
            throw unsupported("tools", "Gemini built-in tools require a Gemini upstream");
        }
        if (request.getMessages() == null) {
            return;
        }
        boolean seenConversationTurn = false;
        for (UnifiedMessage message : request.getMessages()) {
            boolean isInstructionRole = "developer".equals(message.getRole()) || "system".equals(message.getRole());
            if (!isInstructionRole) {
                seenConversationTurn = true;
            }
            // 前导 developer 指令（位于首条 user/assistant 之前）可无损合并进 Anthropic/Gemini 的顶层 system；
            // 对话中段出现的 system/developer 指令无法在 Anthropic/Gemini 保留语义和位置，显式拒绝以便 Failover。
            if (seenConversationTurn && isInstructionRole
                    && (provider == ProviderType.ANTHROPIC || provider == ProviderType.GEMINI)) {
                throw unsupported("openai-responses".equals(request.getRequestProtocol()) ? "input" : "messages",
                        "This upstream cannot preserve the role and position of the " + message.getRole() + " instruction");
            }
            if (provider != ProviderType.GEMINI && message.getToolCalls() != null
                    && message.getToolCalls().stream().anyMatch(call -> call.getThoughtSignature() != null)) {
                throw unsupported("contents", "Signed Gemini tool calls require a Gemini upstream");
            }
            // Anthropic is_error 的 tool_result 由 OpenAI 两个上游以文本说明保留语义，其余上游原生支持
            if (message.getParts() == null) {
                continue;
            }
            for (UnifiedPart part : message.getParts()) {
                // 带网关信封的 encrypted_content 已还原为 signature，可交给 Anthropic 上游回放；其余原生 reasoning 项需要 Responses 上游
                boolean nativeReasoning = part.getAttributes() != null
                        && part.getAttributes().get("responses_reasoning") instanceof Map<?, ?> reasoning
                        && reasoning.get("encrypted_content") != null
                        && part.getAttributes().get("signature") == null
                        && !"redacted_thinking".equals(part.getAttributes().get("anthropic_type"));
                if (provider != ProviderType.OPENAI_RESPONSES && ("responses_native".equals(part.getType()) || nativeReasoning)) {
                    throw unsupported("input", "This history item requires a Responses upstream");
                }
                // OpenAI Chat 上游的 tool 消息不能携带图片，由 OpenAiProviderClient 挪到紧随的 user 消息，无需拒绝
            }
        }
    }

    /** Responses 服务端工具与原生选择策略需要由 Responses 上游解释。 */
    private void validateResponsesTools(UnifiedRequest request, ProviderType provider) {
        if (provider == ProviderType.OPENAI_RESPONSES || !"openai-responses".equals(request.getRequestProtocol())) return;
        if (request.getTools() != null && request.getTools().stream()
                .anyMatch(tool -> "responses_native".equals(tool.getToolCategory()))) {
            throw unsupported("tools", "This tool declaration requires a Responses upstream");
        }
        if (request.getToolChoice() != null && "responses_native".equals(request.getToolChoice().getType())) {
            throw unsupported("tool_choice", "This tool choice requires a Responses upstream");
        }
    }

    /** 标明候选无法保留的协议字段，供路由选择下一个候选。 */
    private GatewayException unsupported(String param, String message) {
        return new GatewayException(ErrorCode.CAPABILITY_NOT_SUPPORTED, message, param);
    }
}
