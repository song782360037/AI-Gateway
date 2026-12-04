package com.code.aigateway.core.router;

import com.code.aigateway.core.capability.CapabilityChecker;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.core.router.auto.AutoRequestProfile;
import com.code.aigateway.core.router.auto.AutoRouteRequestClassifier;
import com.code.aigateway.core.router.auto.AutoRouteScore;
import com.code.aigateway.core.router.auto.AutoRouteScorer;
import com.code.aigateway.core.trace.TraceDetails;
import com.code.aigateway.provider.ProviderType;
import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.model.UnifiedRequest;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Auto 智能路由选择器。
 */
@Component
public class AutoRouteSelector {

    private static final String AUTO_MODEL = "auto";
    private static final String AUTO_PREFIX = "auto:";
    private static final String DEFAULT_ROUTE_KEY = "default";

    private final AutoRouteRequestClassifier requestClassifier;
    private final AutoRouteScorer routeScorer;
    private final ProviderKeySelector providerKeySelector;
    private final CapabilityChecker capabilityChecker;

    public AutoRouteSelector(AutoRouteRequestClassifier requestClassifier,
                             AutoRouteScorer routeScorer,
                             ProviderKeySelector providerKeySelector,
                             CapabilityChecker capabilityChecker) {
        this.requestClassifier = requestClassifier;
        this.routeScorer = routeScorer;
        this.providerKeySelector = providerKeySelector;
        this.capabilityChecker = capabilityChecker;
    }

    public boolean isAutoModel(String modelName) {
        if (modelName == null) {
            return false;
        }
        String normalized = modelName.trim().toLowerCase();
        return AUTO_MODEL.equals(normalized) || normalized.startsWith(AUTO_PREFIX);
    }

    public RouteResult select(RoutingConfigSnapshot snapshot, UnifiedRequest request) {
        List<RouteResult> results = selectAll(snapshot, request);
        if (results.isEmpty()) {
            throw new GatewayException(ErrorCode.PROVIDER_NOT_FOUND,
                    "no auto route candidate available for model " + request.getModel());
        }
        return results.get(0);
    }

    public List<RouteResult> selectAll(RoutingConfigSnapshot snapshot, UnifiedRequest request) {
        return selectPlan(snapshot, request, false).candidates();
    }

    /**
     * 规划 Auto 智能路由候选并返回完整的请求画像、评分排序及被淘汰候选明细。
     *
     * @param dryRun true 时使用只读 peek 选 Key，绝不推进轮询计数器
     */
    public RoutePlan selectPlan(RoutingConfigSnapshot snapshot, UnifiedRequest request, boolean dryRun) {
        String routeKey = resolveRouteKey(request.getModel());
        RoutingConfigSnapshot.AutoRouteEntry entry = snapshot.getAutoRoute(routeKey);
        if (entry == null) {
            throw new GatewayException(ErrorCode.MODEL_NOT_FOUND, "auto route not configured: " + routeKey);
        }

        AutoRequestProfile profile = requestClassifier.classify(request);
        List<TraceDetails.FilteredCandidate> filtered = new ArrayList<>();
        List<RouteCandidate> available = new ArrayList<>();
        for (RouteCandidate candidate : entry.candidates()) {
            var provider = snapshot.getProviderMap().get(candidate.getProviderCode());
            if (provider == null || !provider.enabled()) {
                filtered.add(TraceDetails.FilteredCandidate.builder()
                        .providerCode(candidate.getProviderCode())
                        .providerType(candidate.getProviderType())
                        .targetModel(candidate.getTargetModel())
                        .stage("PROVIDER_DISABLED")
                        .reason("提供商未启用或未加载到运行时快照")
                        .build());
                continue;
            }
            if (provider.apiKeys() == null || provider.apiKeys().isEmpty()) {
                if (provider.noAuth()) {
                    // 无需 Key 的 Provider 没有可用 Key 也参与 Auto 路由
                    available.add(candidate);
                } else {
                    filtered.add(TraceDetails.FilteredCandidate.builder()
                            .providerCode(candidate.getProviderCode())
                            .providerType(candidate.getProviderType())
                            .targetModel(candidate.getTargetModel())
                            .stage("NO_API_KEY")
                            .reason("提供商无可用 API Key")
                            .build());
                }
                continue;
            }
            available.add(candidate);
        }

        for (RouteCandidate candidate : available) {
            String rejectReason = routeScorer.rejectReason(candidate, profile, request.getRequestProtocol());
            if (rejectReason != null) {
                String capReject = routeScorer.capabilityRejection(candidate, profile, request.getRequestProtocol());
                String stage;
                if ("请求协议不匹配".equals(capReject)) {
                    stage = "PROTOCOL";
                } else if (capReject != null) {
                    stage = "AUTO_CAPABILITY";
                } else {
                    stage = "AUTO_CAPACITY";
                }
                filtered.add(TraceDetails.FilteredCandidate.builder()
                        .providerCode(candidate.getProviderCode())
                        .providerType(candidate.getProviderType())
                        .targetModel(candidate.getTargetModel())
                        .stage(stage)
                        .reason(rejectReason)
                        .build());
            }
        }

        List<AutoRouteScorer.ScoredCandidate> rankedCandidates = routeScorer.rankWithScores(available, profile, request.getRequestProtocol());
        TraceDetails.AutoProfileSnapshot profileSnapshot = toProfileSnapshot(profile);

        if (rankedCandidates.isEmpty() || rankedCandidates.stream().noneMatch(scored -> canReplay(request, scored.candidate()))) {
            boolean capacityOnly = available.stream()
                    .filter(candidate -> routeScorer.capabilityRejection(candidate, profile, request.getRequestProtocol()) == null)
                    .anyMatch(candidate -> canReplay(request, candidate));
            if (capacityOnly) {
                if (dryRun) {
                    TraceDetails.RouteDecisionTrace decision = TraceDetails.RouteDecisionTrace.builder()
                            .requestedModel(request.getModel())
                            .requestProtocol(request.getRequestProtocol())
                            .snapshotVersion(snapshot.getVersion())
                            .branch("AUTO")
                            .matchedRule("auto:" + routeKey)
                            .selectionBasis("Auto 智能评分（SMART_SCORE）：估算输入/输出 Token 超出全部兼容候选容量上限")
                            .autoProfile(profileSnapshot)
                            .totalRawCandidates(entry.candidates().size())
                            .filteredCandidates(filtered)
                            .build();
                    return RoutePlan.of(List.of(), decision);
                }
                throw new GatewayException(ErrorCode.CONTEXT_LENGTH_EXCEEDED,
                        "Estimated input or requested output exceeds the configured model capacity");
            }
            if (rankedCandidates.isEmpty()) {
                if (dryRun) {
                    TraceDetails.RouteDecisionTrace decision = TraceDetails.RouteDecisionTrace.builder()
                            .requestedModel(request.getModel())
                            .requestProtocol(request.getRequestProtocol())
                            .snapshotVersion(snapshot.getVersion())
                            .branch("AUTO")
                            .matchedRule("auto:" + routeKey)
                            .selectionBasis("Auto 智能评分（SMART_SCORE）：无候选满足当前请求画像与协议要求")
                            .autoProfile(profileSnapshot)
                            .totalRawCandidates(entry.candidates().size())
                            .filteredCandidates(filtered)
                            .build();
                    return RoutePlan.of(List.of(), decision);
                }
                throw new GatewayException(ErrorCode.PROVIDER_NOT_FOUND,
                        "no auto route candidates match request profile for model " + request.getModel());
            }
        }

        List<RouteResult> results = new ArrayList<>(rankedCandidates.size());
        int rank = 1;
        for (AutoRouteScorer.ScoredCandidate scored : rankedCandidates) {
            RouteCandidate candidate = scored.candidate();
            AutoRouteScore score = scored.score();
            RouteResult built = buildRouteResult(candidate, request.getModel(), snapshot, score, rank, dryRun);
            if (built != null) {
                results.add(built);
                rank++;
            } else {
                filtered.add(TraceDetails.FilteredCandidate.builder()
                        .providerCode(candidate.getProviderCode())
                        .providerType(candidate.getProviderType())
                        .targetModel(candidate.getTargetModel())
                        .stage("NO_API_KEY")
                        .reason("提供商无可用 API Key")
                        .build());
            }
        }

        TraceDetails.RouteDecisionTrace decision = TraceDetails.RouteDecisionTrace.builder()
                .requestedModel(request.getModel())
                .requestProtocol(request.getRequestProtocol())
                .snapshotVersion(snapshot.getVersion())
                .branch("AUTO")
                .matchedRule("auto:" + routeKey)
                .selectionBasis(String.format("Auto 智能路由（策略 SMART_SCORE，意图 %s / 复杂度 %s），按综合评分降序排列",
                        profile.intent(), profile.complexity()))
                .autoProfile(profileSnapshot)
                .totalRawCandidates(entry.candidates().size())
                .filteredCandidates(filtered)
                .build();
        return RoutePlan.of(results, decision);
    }

    /** 核对容量不足的候选原本能否承载该请求的协议专属历史。 */
    private boolean canReplay(UnifiedRequest request, RouteCandidate candidate) {
        var route = RouteResult.builder().providerType(resolveProviderType(candidate.getProviderType(), request.getModel()))
                .providerName(candidate.getProviderCode()).targetModel(candidate.getTargetModel()).build();
        try {
            capabilityChecker.validate(request, route);
            return true;
        } catch (GatewayException ex) {
            if (ex.getErrorCode() != ErrorCode.CAPABILITY_NOT_SUPPORTED) throw ex;
            return false;
        }
    }

    private String resolveRouteKey(String modelName) {
        String normalized = modelName.trim().toLowerCase();
        if (AUTO_MODEL.equals(normalized)) {
            return DEFAULT_ROUTE_KEY;
        }
        String routeKey = normalized.substring(AUTO_PREFIX.length()).trim();
        if (routeKey.isEmpty()) {
            throw new GatewayException(ErrorCode.INVALID_REQUEST, "auto route key is required");
        }
        return routeKey;
    }

    private RouteResult buildRouteResult(RouteCandidate candidate, String modelName,
                                         RoutingConfigSnapshot snapshot,
                                         AutoRouteScore score, int rank, boolean dryRun) {
        RoutingConfigSnapshot.ProviderEntry providerEntry = snapshot.getProviderMap().get(candidate.getProviderCode());
        if (providerEntry == null) {
            return null;
        }
        // 无需 Key 的 Provider 使用占位条目，不进入 Key 池也不参与 Key 降级
        if (providerEntry.noAuth()) {
            return buildRouteResult(candidate, modelName, providerEntry, score, rank,
                    ProviderKeyEntry.ANONYMOUS, null, "该提供商无需 API Key");
        }
        if (providerEntry.apiKeys() == null || providerEntry.apiKeys().isEmpty()) {
            return null;
        }
        ProviderKeyEntry selectedKey;
        String keySelectionReason;
        Long keyId;
        if (dryRun) {
            ProviderKeySelector.KeySelectionPreview preview = providerKeySelector.peek(
                    providerEntry.providerCode(), providerEntry.apiKeys(), providerEntry.keySelectionStrategy());
            selectedKey = preview.selected();
            keyId = selectedKey != null ? selectedKey.id() : null;
            keySelectionReason = preview.reason();
        } else {
            selectedKey = providerKeySelector.select(
                    providerEntry.providerCode(), providerEntry.apiKeys(), providerEntry.keySelectionStrategy());
            keyId = selectedKey != null ? selectedKey.id() : null;
            keySelectionReason = providerKeySelector.describeSelection(
                    providerEntry.apiKeys(), providerEntry.keySelectionStrategy(), selectedKey);
        }
        if (selectedKey == null) {
            return null;
        }
        return buildRouteResult(candidate, modelName, providerEntry, score, rank, selectedKey, keyId, keySelectionReason);
    }

    private RouteResult buildRouteResult(RouteCandidate candidate, String modelName,
                                         RoutingConfigSnapshot.ProviderEntry providerEntry,
                                         AutoRouteScore score, int rank,
                                         ProviderKeyEntry selectedKey, Long keyId, String keySelectionReason) {
        TraceDetails.AutoScoreSnapshot scoreSnapshot = score != null ? TraceDetails.AutoScoreSnapshot.builder()
                .totalScore(round2(score.totalScore()))
                .policyFitScore(round2(score.policyFitScore()))
                .taskFitScore(round2(score.taskFitScore()))
                .capabilityScore(round2(score.capabilityScore()))
                .priorityScore(round2(score.priorityScore()))
                .reliabilityScore(round2(score.reliabilityScore()))
                .scoreBias(candidate.getScoreBias())
                .build() : null;

        String selectionReason = score != null
                ? String.format("Auto 评分第 %d 名（总分 %.2f，权重 %d，优先级 %d）",
                        rank, score.totalScore(),
                        candidate.getWeight() != null ? candidate.getWeight() : 100,
                        candidate.getProviderPriority() != null ? candidate.getProviderPriority() : 0)
                : "Auto 候选 #" + rank;

        return RouteResult.builder()
                .providerType(resolveProviderType(candidate.getProviderType(), modelName))
                .providerName(candidate.getProviderCode())
                .targetModel(candidate.getTargetModel())
                .providerBaseUrl(candidate.getProviderBaseUrl())
                .providerTimeoutSeconds(candidate.getProviderTimeoutSeconds())
                .providerApiKey(selectedKey.apiKey())
                .providerAuthMode(providerEntry.authMode())
                .customHeaders(candidate.getCustomHeaders())
                .thinkingCompatMode(candidate.getThinkingCompatMode())
                .providerKeyEntries(providerEntry.apiKeys())
                .keySelectionStrategy(providerEntry.keySelectionStrategy())
                .usedApiKeyPrefix(selectedKey.apiKeyPrefix())
                .usedApiKeyRemark(selectedKey.remark())
                .providerKeyId(keyId)
                .keySelectionReason(keySelectionReason)
                .providerPriority(candidate.getProviderPriority())
                .candidateWeight(candidate.getWeight())
                .autoScore(scoreSnapshot)
                .routeSelectionReason(selectionReason)
                .build();
    }

    private TraceDetails.AutoProfileSnapshot toProfileSnapshot(AutoRequestProfile profile) {
        if (profile == null) {
            return null;
        }
        return TraceDetails.AutoProfileSnapshot.builder()
                .visionRequired(profile.visionRequired())
                .toolsRequired(profile.toolsRequired())
                .toolChoiceRequired(profile.toolChoiceRequired())
                .reasoningRequired(profile.reasoningRequired())
                .jsonRequired(profile.jsonRequired())
                .streamRequired(profile.streamRequired())
                .estimatedInputTokens(profile.estimatedInputTokens())
                .requestedOutputTokens(profile.requestedOutputTokens())
                .complexity(profile.complexity() != null ? profile.complexity().name() : null)
                .intent(profile.intent() != null ? profile.intent().name() : null)
                .build();
    }

    private double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private ProviderType resolveProviderType(String providerType, String modelName) {
        try {
            return ProviderType.from(providerType);
        } catch (IllegalArgumentException ex) {
            throw new GatewayException(ErrorCode.PROVIDER_NOT_FOUND,
                    "unsupported provider type for model " + modelName + ": " + providerType);
        }
    }
}
