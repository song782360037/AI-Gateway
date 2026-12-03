package com.code.aigateway.core.capability;

import com.code.aigateway.core.router.RouteResult;
import com.code.aigateway.core.trace.TraceDetails;
import com.code.aigateway.provider.ProviderType;
import com.code.aigateway.sdk.model.ProtocolType;
import com.code.aigateway.sdk.model.UnifiedMessage;
import com.code.aigateway.sdk.model.UnifiedPart;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedTool;

import java.util.ArrayList;
import java.util.List;

/**
 * 协议直通与跨协议转换特征分析器。
 * <p>
 * 仅做只读判断，为真实链路追踪与预请求查看提供清晰的协议适配说明。
 * </p>
 */
public final class ProtocolTransformAnalyzer {

    private ProtocolTransformAnalyzer() {}

    public static TraceDetails.ProtocolTransformInfo analyze(UnifiedRequest request, RouteResult candidate) {
        if (candidate == null || candidate.getProviderType() == null) {
            return null;
        }
        String reqProtoRaw = request != null && request.getRequestProtocol() != null
                ? request.getRequestProtocol() : "unknown";
        String reqProtoNormalized = ProtocolType.normalize(reqProtoRaw);
        ProviderType upstream = candidate.getProviderType();
        String upstreamProto = toProtocolName(upstream);
        boolean sameProtocol = isSameProtocol(reqProtoNormalized, upstream);

        List<String> notes = new ArrayList<>();
        if (sameProtocol) {
            notes.add("客户端与上游同协议，原生消息历史直通透传");
        } else {
            notes.add("跨协议转换：经 UnifiedRequest 统一语义模型重建上游请求");
            if (request != null && request.getTools() != null && !request.getTools().isEmpty()
                    && (upstream == ProviderType.ANTHROPIC || upstream == ProviderType.GEMINI)) {
                notes.add("工具参数 JSON Schema 清洗（合并根级 oneOf/anyOf，移除不兼容关键字）");
            }
            if (isReasoningEnabled(request)) {
                notes.add("思考/推理配置跨协议语义映射（ReasoningSemanticMapper）");
            }
            if (upstream == ProviderType.GEMINI && hasRemoteHttpImage(request)) {
                notes.add("HTTP(S) 图片 URL 预拉取内联（含 SSRF 防护，失败回退 fileUri）");
            }
            if (hasBuiltInTool(request)) {
                notes.add("内置工具（web_search / code_interpreter / googleSearch）跨协议映射");
            }
        }
        if (upstream == ProviderType.ANTHROPIC && "simplified".equalsIgnoreCase(candidate.getThinkingCompatMode())
                && isReasoningEnabled(request)) {
            notes.add("Anthropic thinkingCompatMode=simplified：仅透传 type 字段");
        }

        String displayReqProto = toDisplayName(reqProtoNormalized, reqProtoRaw);
        String summary = sameProtocol
                ? "同协议直通（" + displayReqProto + "）"
                : "跨协议转换（" + displayReqProto + " → " + upstreamProto + "）";

        return TraceDetails.ProtocolTransformInfo.builder()
                .sameProtocol(sameProtocol)
                .requestProtocol(displayReqProto)
                .upstreamProtocol(upstreamProto)
                .summary(summary)
                .notes(notes)
                .build();
    }

    public static boolean isSameProtocol(String normalizedRequestProtocol, ProviderType upstream) {
        if (normalizedRequestProtocol == null || upstream == null) {
            return false;
        }
        String norm = ProtocolType.normalize(normalizedRequestProtocol);
        return switch (upstream) {
            case OPENAI -> "openai_chat".equals(norm)
                    || "openai".equals(norm)
                    || "openai_embedding".equals(norm)
                    || "rerank".equals(norm);
            case OPENAI_RESPONSES -> "openai_responses".equals(norm);
            case ANTHROPIC -> "anthropic".equals(norm);
            case GEMINI -> "gemini".equals(norm);
        };
    }

    private static String toDisplayName(String norm, String fallback) {
        if (norm == null) return fallback;
        return switch (norm) {
            case "openai_chat", "openai" -> "openai-chat";
            case "openai_responses" -> "openai-responses";
            case "openai_embedding" -> "openai-embedding";
            case "anthropic" -> "anthropic";
            case "gemini" -> "gemini";
            case "rerank" -> "rerank";
            default -> fallback;
        };
    }

    private static String toProtocolName(ProviderType providerType) {
        return switch (providerType) {
            case OPENAI -> "openai-chat";
            case OPENAI_RESPONSES -> "openai-responses";
            case ANTHROPIC -> "anthropic";
            case GEMINI -> "gemini";
        };
    }

    private static boolean isReasoningEnabled(UnifiedRequest request) {
        return request != null
                && request.getGenerationConfig() != null
                && request.getGenerationConfig().getReasoning() != null
                && Boolean.TRUE.equals(request.getGenerationConfig().getReasoning().getEnabled());
    }

    private static boolean hasRemoteHttpImage(UnifiedRequest request) {
        if (request == null || request.getMessages() == null) {
            return false;
        }
        for (UnifiedMessage msg : request.getMessages()) {
            if (msg.getParts() == null) {
                continue;
            }
            for (UnifiedPart part : msg.getParts()) {
                if ("image".equals(part.getType()) && part.getUrl() != null) {
                    String lower = part.getUrl().toLowerCase();
                    if (lower.startsWith("http://") || lower.startsWith("https://")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean hasBuiltInTool(UnifiedRequest request) {
        if (request == null || request.getTools() == null) {
            return false;
        }
        for (UnifiedTool tool : request.getTools()) {
            if (tool == null) {
                continue;
            }
            String type = tool.getType();
            if ("web_search".equals(type) || "code_interpreter".equals(type)
                    || "google_search".equals(type) || "code_execution".equals(type)
                    || "responses_native".equals(tool.getToolCategory())) {
                return true;
            }
        }
        return false;
    }
}
