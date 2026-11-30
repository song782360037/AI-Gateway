package com.code.aigateway.core.router.auto;

import com.code.aigateway.sdk.model.UnifiedGenerationConfig;
import com.code.aigateway.sdk.model.UnifiedPart;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedResponseFormat;
import com.code.aigateway.sdk.model.UnifiedToolChoice;
import com.code.aigateway.core.token.RequestTokenEstimate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Auto 路由请求画像分类器。
 */
@Component
public class AutoRouteRequestClassifier {

    public AutoRequestProfile classify(UnifiedRequest request) {
        int estimatedInputTokens = RequestTokenEstimate.forRouting(request);
        boolean visionRequired = hasImage(request);
        boolean toolsRequired = request.getTools() != null && !request.getTools().isEmpty()
                || request.getNativeHistory() != null && request.getNativeHistory().get("tools") instanceof List<?> tools && !tools.isEmpty()
                || request.getMessages() != null && request.getMessages().stream().anyMatch(message ->
                "tool".equals(message.getRole()) || message.getToolCalls() != null && !message.getToolCalls().isEmpty());
        boolean toolChoiceRequired = isToolChoiceRequired(request.getToolChoice());
        boolean reasoningRequired = isReasoningRequired(request.getGenerationConfig());
        boolean jsonRequired = isJsonRequired(request.getResponseFormat()) || request.getGenerationConfig() != null
                && isJsonRequired(request.getGenerationConfig().getResponseFormat());
        boolean streamRequired = Boolean.TRUE.equals(request.getStream());
        Integer requestedOutputTokens = request.getGenerationConfig() == null
                ? null : request.getGenerationConfig().getMaxOutputTokens();
        AutoRequestProfile.Intent intent = resolveIntent(request.getMetadata(), visionRequired, toolChoiceRequired, toolsRequired);
        AutoRequestProfile.Complexity complexity = resolveComplexity(estimatedInputTokens, visionRequired, toolsRequired,
                reasoningRequired, jsonRequired);

        return new AutoRequestProfile(
                visionRequired,
                toolsRequired,
                toolChoiceRequired,
                reasoningRequired,
                jsonRequired,
                streamRequired,
                estimatedInputTokens,
                requestedOutputTokens,
                complexity,
                intent);
    }

    private boolean hasImage(UnifiedRequest request) {
        if (request.getMessages() == null) {
            return false;
        }
        return request.getMessages().stream()
                .filter(message -> message.getParts() != null)
                .flatMap(message -> message.getParts().stream())
                .anyMatch(part -> UnifiedPart.TYPE_IMAGE.equalsIgnoreCase(part.getType()));
    }

    private boolean isToolChoiceRequired(UnifiedToolChoice toolChoice) {
        if (toolChoice == null || toolChoice.getType() == null) {
            return false;
        }
        String type = toolChoice.getType().toLowerCase(Locale.ROOT);
        return "required".equals(type) || "specific".equals(type);
    }

    private boolean isReasoningRequired(UnifiedGenerationConfig generationConfig) {
        if (generationConfig == null) {
            return false;
        }
        if (generationConfig.getReasoning() != null && Boolean.TRUE.equals(generationConfig.getReasoning().getEnabled())) {
            return true;
        }
        if (generationConfig.getThinkingBudgetTokens() != null && generationConfig.getThinkingBudgetTokens() > 0) {
            return true;
        }
        return generationConfig.getReasoningEffort() != null && !generationConfig.getReasoningEffort().isBlank();
    }

    private boolean isJsonRequired(UnifiedResponseFormat responseFormat) {
        return responseFormat != null
                && responseFormat.getType() != null
                && responseFormat.getType().toLowerCase(Locale.ROOT).startsWith("json");
    }

    private AutoRequestProfile.Intent resolveIntent(Map<String, Object> metadata,
                                                    boolean visionRequired,
                                                    boolean toolChoiceRequired,
                                                    boolean toolsRequired) {
        Object rawIntent = metadata == null ? null : metadata.get("intent");
        if (rawIntent instanceof String intentText) {
            try {
                return AutoRequestProfile.Intent.valueOf(intentText.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return AutoRequestProfile.Intent.BALANCED;
            }
        }
        if (visionRequired) {
            return AutoRequestProfile.Intent.VISION;
        }
        if (toolChoiceRequired || toolsRequired) {
            return AutoRequestProfile.Intent.AGENT;
        }
        return AutoRequestProfile.Intent.BALANCED;
    }

    private AutoRequestProfile.Complexity resolveComplexity(int estimatedInputTokens,
                                                            boolean visionRequired,
                                                            boolean toolsRequired,
                                                            boolean reasoningRequired,
                                                            boolean jsonRequired) {
        if (estimatedInputTokens > 6000 || reasoningRequired || (visionRequired && toolsRequired)) {
            return AutoRequestProfile.Complexity.COMPLEX;
        }
        if (estimatedInputTokens > 1000 || visionRequired || toolsRequired || jsonRequired) {
            return AutoRequestProfile.Complexity.NORMAL;
        }
        return AutoRequestProfile.Complexity.SIMPLE;
    }

}
