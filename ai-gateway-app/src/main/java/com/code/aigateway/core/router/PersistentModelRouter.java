package com.code.aigateway.core.router;

import com.code.aigateway.common.util.CustomHeaderUtils;
import com.code.aigateway.core.GatewayMetadataKeys;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.core.resilience.CircuitBreakerManager;
import com.code.aigateway.core.runtime.RoutingSnapshotHolder;
import com.code.aigateway.core.trace.TraceDetails;
import com.code.aigateway.provider.ProviderType;
import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.model.ProtocolType;
import com.code.aigateway.sdk.model.UnifiedRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 基于持久化快照的模型路由器
 *
 * <p>优先读取本地不可变快照完成路由，避免聊天热路径直接访问 MySQL / Redis。</p>
 * <p>当本地快照缺失或未命中时，自动降级到 YAML 路由器。</p>
 * <p>当快照和 YAML 都未命中路由规则时，走透传分支：按 Provider 优先级透传原始模型名。</p>
 */
@Slf4j
@Primary
@Component
@RequiredArgsConstructor
public class PersistentModelRouter implements ModelRouter {

    /** 本地路由快照持有器 */
    private final RoutingSnapshotHolder routingSnapshotHolder;

    /** YAML 兜底路由器 */
    private final ConfigBasedModelRouter fallbackRouter;

    /** Auto 智能路由选择器 */
    private final AutoRouteSelector autoRouteSelector;

    /** API Key 选择策略组件 */
    private final ProviderKeySelector providerKeySelector;

    /** Prompt Cache 亲和性路由器（可选注入，兼容既有单测构造器） */
    @Autowired(required = false)
    private PromptCacheAffinityRouter promptCacheAffinityRouter;

    /** 熔断器管理器（用于亲和目标熔断时自动跳过粘性） */
    @Autowired(required = false)
    private CircuitBreakerManager circuitBreakerManager;

    /** 同优先级多通道轮转负载均衡计数器 */
    private final AtomicInteger equalPriorityRoundRobin = new AtomicInteger(0);

    void setPromptCacheAffinityRouter(PromptCacheAffinityRouter promptCacheAffinityRouter) {
        this.promptCacheAffinityRouter = promptCacheAffinityRouter;
    }

    void setCircuitBreakerManager(CircuitBreakerManager circuitBreakerManager) {
        this.circuitBreakerManager = circuitBreakerManager;
    }

    @Override
    public RouteResult route(UnifiedRequest request) {
        if (request.getModel() == null || request.getModel().isBlank()) {
            throw new GatewayException(ErrorCode.INVALID_REQUEST, "model is required");
        }

        RoutingConfigSnapshot snapshot = routingSnapshotHolder.get();
        if (snapshot == null) {
            if (autoRouteSelector.isAutoModel(request.getModel())) {
                throw new GatewayException(ErrorCode.MODEL_NOT_FOUND, "auto route snapshot not initialized");
            }
            log.warn("[持久化路由] 本地快照不存在，回退到 YAML 路由，model: {}", request.getModel());
            return fallbackRouter.route(request);
        }

        // 1. 精确匹配（O(1) HashMap 查找）
        List<RouteCandidate> candidates = snapshot.getCandidates(request.getModel());
        if (!candidates.isEmpty()) {
            return selectCandidate(candidates, request);
        }

        // 2. 模式匹配（GLOB 优先于 REGEX，遍历预编译列表）
        PatternMatchResult patternMatch = matchPatternRouteDetail(snapshot.getPatternRoutes(), request.getModel());
        if (patternMatch != null) {
            return selectCandidate(patternMatch.route().candidates(), request);
        }

        // 3. Auto 智能路由必须在 YAML fallback 和透传前处理
        if (autoRouteSelector.isAutoModel(request.getModel())) {
            return autoRouteSelector.select(snapshot, request);
        }

        // 4. 快照未命中，回退到 YAML 路由
        log.info("[持久化路由] 快照未命中，回退到 YAML 路由，model: {}，快照版本: {}",
                request.getModel(), snapshot.getVersion());
        try {
            return fallbackRouter.route(request);
        } catch (GatewayException ex) {
            // 仅当 YAML 也找不到模型别名时，才走透传分支
            if (ex.getErrorCode() == ErrorCode.MODEL_NOT_FOUND) {
                List<RouteResult> passthrough = buildPassthroughCandidates(
                        snapshot, request.getModel(), request.getRequestProtocol(), false, new ArrayList<>());
                if (passthrough.isEmpty()) {
                    throw new GatewayException(ErrorCode.PROVIDER_NOT_FOUND,
                            "no providers support protocol " + request.getRequestProtocol() + " for model " + request.getModel());
                }
                return passthrough.get(0);
            }
            throw ex;
        }
    }

    /**
     * 返回全部候选路由（用于故障转移）。
     */
    @Override
    public List<RouteResult> routeAll(UnifiedRequest request) {
        return routePlanInternal(request, false).candidates();
    }

    /**
     * 返回全部候选路由与完整决策追踪元数据（用于真实请求热路径）。
     */
    @Override
    public RoutePlan routePlan(UnifiedRequest request) {
        return routePlanInternal(request, false);
    }

    /**
     * 只读规划候选路由（用于预请求查看，绝不推进轮询计数器，也不在空候选时直接抛异常而丢失淘汰原因）。
     */
    public RoutePlan previewRoutePlan(UnifiedRequest request) {
        return routePlanInternal(request, true);
    }

    private RoutePlan routePlanInternal(UnifiedRequest request, boolean dryRun) {
        if (request.getModel() == null || request.getModel().isBlank()) {
            throw new GatewayException(ErrorCode.INVALID_REQUEST, "model is required");
        }

        RoutingConfigSnapshot snapshot = routingSnapshotHolder.get();
        if (snapshot == null) {
            if (autoRouteSelector.isAutoModel(request.getModel())) {
                throw new GatewayException(ErrorCode.MODEL_NOT_FOUND, "auto route snapshot not initialized");
            }
            List<RouteResult> yamlCandidates = fallbackRouter.routeAll(request);
            return buildYamlPlan(yamlCandidates, request, null);
        }

        // 1. 精确匹配
        List<RouteCandidate> candidates = snapshot.getCandidates(request.getModel());
        if (!candidates.isEmpty()) {
            return buildMatchedPlan(candidates, request, snapshot, "EXACT",
                    request.getModel(), "精确别名匹配，按 Provider 优先级降序排列", dryRun);
        }

        // 2. 模式匹配
        PatternMatchResult patternMatch = matchPatternRouteDetail(snapshot.getPatternRoutes(), request.getModel());
        if (patternMatch != null) {
            RoutingConfigSnapshot.PatternRoute pr = patternMatch.route();
            String branch = pr.matchType().name();
            String basis = pr.matchType() == MatchType.GLOB
                    ? String.format("通配规则（GLOB: %s）优先于 REGEX 命中，按 Provider 优先级降序排列", pr.originalPattern())
                    : String.format("正则规则（REGEX: %s）命中，按 Provider 优先级降序排列", pr.originalPattern());
            return buildMatchedPlan(pr.candidates(), request, snapshot, branch, pr.originalPattern(), basis, dryRun);
        }

        // 3. Auto 智能路由必须在 YAML fallback 和透传前处理
        if (autoRouteSelector.isAutoModel(request.getModel())) {
            return autoRouteSelector.selectPlan(snapshot, request, dryRun);
        }

        // 4. 回退到 YAML 路由
        try {
            List<RouteResult> yamlCandidates = fallbackRouter.routeAll(request);
            return buildYamlPlan(yamlCandidates, request, snapshot.getVersion());
        } catch (GatewayException ex) {
            // 仅当 YAML 也找不到模型别名时，才走透传分支
            if (ex.getErrorCode() == ErrorCode.MODEL_NOT_FOUND) {
                List<TraceDetails.FilteredCandidate> filtered = new ArrayList<>();
                List<RouteResult> passthrough = buildPassthroughCandidates(
                        snapshot, request.getModel(), request.getRequestProtocol(), dryRun, filtered);
                TraceDetails.RouteDecisionTrace decision = TraceDetails.RouteDecisionTrace.builder()
                        .requestedModel(request.getModel())
                        .requestProtocol(request.getRequestProtocol())
                        .snapshotVersion(snapshot.getVersion())
                        .branch("PASSTHROUGH")
                        .matchedRule("passthrough:" + request.getModel())
                        .selectionBasis("未命中精确/模式/Auto/YAML 规则，走透传分支（全部支持当前协议的启用通道，按优先级降序）")
                        .totalRawCandidates(snapshot.getAllProvidersByPriority().size())
                        .filteredCandidates(filtered)
                        .build();
                return RoutePlan.of(passthrough, decision);
            }
            throw ex;
        }
    }

    private RoutePlan buildYamlPlan(List<RouteResult> yamlCandidates, UnifiedRequest request, Long snapshotVersion) {
        if (yamlCandidates != null) {
            for (RouteResult r : yamlCandidates) {
                if (r.getRouteSelectionReason() == null) {
                    r.setRouteSelectionReason("YAML 兜底配置命中（gateway.modelAliases）");
                }
            }
        }
        TraceDetails.RouteDecisionTrace decision = TraceDetails.RouteDecisionTrace.builder()
                .requestedModel(request.getModel())
                .requestProtocol(request.getRequestProtocol())
                .snapshotVersion(snapshotVersion)
                .branch("YAML")
                .matchedRule("yaml:" + request.getModel())
                .selectionBasis("快照未命中，回退到 application.yml 静态别名映射")
                .totalRawCandidates(yamlCandidates != null ? yamlCandidates.size() : 0)
                .filteredCandidates(List.of())
                .build();
        return RoutePlan.of(yamlCandidates, decision);
    }

    /**
     * 从模式匹配规则列表中查找命中的规则（保留 PatternRoute 元数据）。
     */
    private PatternMatchResult matchPatternRouteDetail(List<RoutingConfigSnapshot.PatternRoute> patternRoutes,
                                                       String modelName) {
        RoutingConfigSnapshot.PatternRoute regexMatch = null;

        for (RoutingConfigSnapshot.PatternRoute pr : patternRoutes) {
            if (pr.compiledPattern().matcher(modelName).matches()) {
                // GLOB 优先，找到 GLOB 匹配立即返回
                if (pr.matchType() == MatchType.GLOB) {
                    log.debug("[持久化路由] GLOB 匹配命中，pattern: {}，model: {}", pr.originalPattern(), modelName);
                    return new PatternMatchResult(pr);
                }
                // REGEX 匹配先暂存，确认没有 GLOB 匹配后再使用
                if (regexMatch == null) {
                    regexMatch = pr;
                    log.debug("[持久化路由] REGEX 匹配命中，pattern: {}，model: {}", pr.originalPattern(), modelName);
                }
            }
        }

        return regexMatch != null ? new PatternMatchResult(regexMatch) : null;
    }

    /**
     * 从候选列表中按协议过滤并选出首选候选，构建 RouteResult。
     * Key 选择在此处完成：从 ProviderEntry 中获取可用 Key 列表，按策略选中一个。
     * 当候选的 Provider 无可用 Key 时，自动尝试下一个候选。
     */
    private RouteResult selectCandidate(List<RouteCandidate> candidates, UnifiedRequest request) {
        String requestProtocol = request.getRequestProtocol();
        RoutingConfigSnapshot snapshot = routingSnapshotHolder.get();

        for (RouteCandidate c : candidates) {
            if (!c.supportsProtocol(requestProtocol)) {
                continue;
            }
            RoutingConfigSnapshot.ProviderEntry providerEntry = snapshot.getProviderMap().get(c.getProviderCode());
            SelectedKeyInfo keyInfo = resolveKey(providerEntry, false);
            if (keyInfo == null) {
                log.warn("[持久化路由] Provider {} 无可用 Key，尝试下一个候选", c.getProviderCode());
                continue;
            }
            return RouteResult.builder()
                    .providerType(resolveProviderType(c.getProviderType(), request.getModel()))
                    .providerName(c.getProviderCode())
                    .targetModel(c.getTargetModel())
                    .providerBaseUrl(c.getProviderBaseUrl())
                    .providerTimeoutSeconds(c.getProviderTimeoutSeconds())
                    .providerApiKey(keyInfo.entry().apiKey())
                    .providerAuthMode(providerEntry.authMode())
                    .customHeaders(c.getCustomHeaders())
                    .thinkingCompatMode(c.getThinkingCompatMode())
                    .providerKeyEntries(providerEntry.apiKeys())
                    .keySelectionStrategy(providerEntry.keySelectionStrategy())
                    .usedApiKeyPrefix(keyInfo.entry().apiKeyPrefix())
                    .usedApiKeyRemark(keyInfo.entry().remark())
                    .providerKeyId(keyInfo.id())
                    .keySelectionReason(keyInfo.reason())
                    .providerPriority(c.getProviderPriority())
                    .build();
        }

        throw new GatewayException(ErrorCode.PROVIDER_NOT_FOUND,
                "no providers with available keys support protocol " + requestProtocol + " for model " + request.getModel());
    }

    /**
     * 从候选列表中按协议和 Key 过滤，构建完整的 RoutePlan（记录所有淘汰原因）。
     */
    private RoutePlan buildMatchedPlan(List<RouteCandidate> candidates,
                                       UnifiedRequest request,
                                       RoutingConfigSnapshot snapshot,
                                       String branch,
                                       String matchedRule,
                                       String selectionBasis,
                                       boolean dryRun) {
        String requestProtocol = request.getRequestProtocol();
        List<RouteResult> selected = new ArrayList<>();
        List<TraceDetails.FilteredCandidate> filtered = new ArrayList<>();

        String affinityKey = resolveAndStoreAffinityKey(request);
        PromptCacheAffinityRouter.AffinityTarget affinityTarget =
                (!dryRun && affinityKey != null && promptCacheAffinityRouter != null)
                        ? promptCacheAffinityRouter.lookup(affinityKey) : null;

        for (RouteCandidate c : candidates) {
            if (!c.supportsProtocol(requestProtocol)) {
                filtered.add(TraceDetails.FilteredCandidate.builder()
                        .providerCode(c.getProviderCode())
                        .providerType(c.getProviderType())
                        .targetModel(c.getTargetModel())
                        .stage("PROTOCOL")
                        .reason(String.format("通道不支持入站协议 %s（支持集合: %s）",
                                requestProtocol, c.getSupportedProtocols()))
                        .build());
                continue;
            }
            RoutingConfigSnapshot.ProviderEntry providerEntry = snapshot.getProviderMap().get(c.getProviderCode());
            if (providerEntry == null || !providerEntry.enabled()) {
                filtered.add(TraceDetails.FilteredCandidate.builder()
                        .providerCode(c.getProviderCode())
                        .providerType(c.getProviderType())
                        .targetModel(c.getTargetModel())
                        .stage("PROVIDER_DISABLED")
                        .reason("提供商未启用或未加载到运行时快照")
                        .build());
                continue;
            }
            Long preferredKeyId = (affinityTarget != null && c.getProviderCode().equals(affinityTarget.providerCode()))
                    ? affinityTarget.providerKeyId() : null;
            SelectedKeyInfo keyInfo = resolveKey(providerEntry, dryRun, preferredKeyId);
            if (keyInfo == null) {
                log.warn("[持久化路由] Provider {} 无可用 Key，从故障转移列表中跳过", c.getProviderCode());
                filtered.add(TraceDetails.FilteredCandidate.builder()
                        .providerCode(c.getProviderCode())
                        .providerType(c.getProviderType())
                        .targetModel(c.getTargetModel())
                        .stage("NO_API_KEY")
                        .reason("提供商无可用 API Key")
                        .build());
                continue;
            }
            int priority = c.getProviderPriority() != null ? c.getProviderPriority() : 0;
            String candidateReason = String.format("命中 %s 规则「%s」，Provider 优先级=%d", branch, matchedRule, priority);
            selected.add(RouteResult.builder()
                    .providerType(resolveProviderType(c.getProviderType(), request.getModel()))
                    .providerName(c.getProviderCode())
                    .targetModel(c.getTargetModel())
                    .providerBaseUrl(c.getProviderBaseUrl())
                    .providerTimeoutSeconds(c.getProviderTimeoutSeconds())
                    .providerApiKey(keyInfo.entry().apiKey())
                    .providerAuthMode(providerEntry.authMode())
                    .customHeaders(c.getCustomHeaders())
                    .thinkingCompatMode(c.getThinkingCompatMode())
                    .providerKeyEntries(providerEntry.apiKeys())
                    .keySelectionStrategy(providerEntry.keySelectionStrategy())
                    .usedApiKeyPrefix(keyInfo.entry().apiKeyPrefix())
                    .usedApiKeyRemark(keyInfo.entry().remark())
                    .providerKeyId(keyInfo.id())
                    .keySelectionReason(keyInfo.reason())
                    .providerPriority(priority)
                    .routeSelectionReason(candidateReason)
                    .build());
        }

        if (selected.isEmpty() && !dryRun) {
            throw new GatewayException(ErrorCode.PROVIDER_NOT_FOUND,
                    "no providers support protocol " + requestProtocol + " for model " + request.getModel());
        }

        // 同优先级内优先命中的 Prompt Cache 亲和通道（未熔断），否则轮转负载均衡
        reorderCandidatesForAffinityAndBalance(selected, affinityTarget, dryRun);

        TraceDetails.RouteDecisionTrace decision = TraceDetails.RouteDecisionTrace.builder()
                .requestedModel(request.getModel())
                .requestProtocol(requestProtocol)
                .snapshotVersion(snapshot.getVersion())
                .branch(branch)
                .matchedRule(matchedRule)
                .selectionBasis(selectionBasis)
                .totalRawCandidates(candidates.size())
                .filteredCandidates(filtered)
                .build();
        return RoutePlan.of(selected, decision);
    }

    /**
     * 解析 provider 类型，并将非法枚举值转换为网关异常。
     */
    private ProviderType resolveProviderType(String providerType, String modelName) {
        try {
            return ProviderType.from(providerType);
        } catch (IllegalArgumentException ex) {
            throw new GatewayException(ErrorCode.PROVIDER_NOT_FOUND,
                    "unsupported provider type for model " + modelName + ": " + providerType);
        }
    }

    /**
     * 构建透传候选列表：使用快照中全部已启用且支持当前请求协议的 Provider，
     * targetModel 保持原始模型名。
     */
    private List<RouteResult> buildPassthroughCandidates(RoutingConfigSnapshot snapshot,
                                                          String originalModel,
                                                          String requestProtocol,
                                                          boolean dryRun,
                                                          List<TraceDetails.FilteredCandidate> filtered) {
        List<RouteResult> passthroughCandidates = new ArrayList<>();
        for (RoutingConfigSnapshot.ProviderEntry entry : snapshot.getAllProvidersByPriority()) {
            if (!isProviderProtocolSupported(entry, requestProtocol)) {
                filtered.add(TraceDetails.FilteredCandidate.builder()
                        .providerCode(entry.providerCode())
                        .providerType(entry.providerType())
                        .targetModel(originalModel)
                        .stage("PROTOCOL")
                        .reason(String.format("通道不支持入站协议 %s（支持集合: %s）",
                                requestProtocol, entry.supportedProtocols()))
                        .build());
                continue;
            }
            SelectedKeyInfo keyInfo = resolveKey(entry, dryRun);
            if (keyInfo == null) {
                filtered.add(TraceDetails.FilteredCandidate.builder()
                        .providerCode(entry.providerCode())
                        .providerType(entry.providerType())
                        .targetModel(originalModel)
                        .stage("NO_API_KEY")
                        .reason("提供商无可用 API Key")
                        .build());
                continue;
            }
            passthroughCandidates.add(RouteResult.builder()
                    .providerType(resolveProviderType(entry.providerType(), originalModel))
                    .providerName(entry.providerCode())
                    .targetModel(originalModel)
                    .providerBaseUrl(entry.baseUrl())
                    .providerApiKey(keyInfo.entry().apiKey())
                    .providerAuthMode(entry.authMode())
                    .providerTimeoutSeconds(entry.timeoutSeconds())
                    .customHeaders(CustomHeaderUtils.mergeCustomHeaders(snapshot.getGlobalCustomHeaders(), entry.customHeaders(), "透传路由"))
                    .thinkingCompatMode(entry.thinkingCompatMode())
                    .providerKeyEntries(entry.apiKeys())
                    .keySelectionStrategy(entry.keySelectionStrategy())
                    .usedApiKeyPrefix(keyInfo.entry().apiKeyPrefix())
                    .usedApiKeyRemark(keyInfo.entry().remark())
                    .providerKeyId(keyInfo.id())
                    .keySelectionReason(keyInfo.reason())
                    .providerPriority(entry.priority())
                    .routeSelectionReason(String.format("透传分支，按 Provider 优先级=%d 排序", entry.priority()))
                    .build());
        }

        if (!dryRun) {
            log.info("[持久化路由] 无路由规则，走透传分支，model: {}，候选数: {}",
                    originalModel, passthroughCandidates.size());
        }
        return passthroughCandidates;
    }

    /**
     * 判断 ProviderEntry 是否支持当前请求协议。
     */
    private boolean isProviderProtocolSupported(RoutingConfigSnapshot.ProviderEntry entry, String requestProtocol) {
        if (requestProtocol == null) {
            return true;
        }
        List<String> supported = entry.supportedProtocols();
        if (supported == null || supported.isEmpty()) {
            return true;
        }
        String normalized = ProtocolType.normalize(requestProtocol);
        return supported.stream()
                .anyMatch(s -> ProtocolType.normalize(s).equals(normalized));
    }

    /**
     * 从 ProviderEntry 中按策略选择一个 API Key（无需 Key 的 Provider 使用占位条目）。
     */
    private ProviderKeyEntry selectKey(RoutingConfigSnapshot.ProviderEntry entry) {
        if (entry == null) {
            log.warn("[持久化路由] Provider 无可用 API Key");
            return null;
        }
        if (entry.noAuth()) {
            return ProviderKeyEntry.ANONYMOUS;
        }
        if (entry.apiKeys() == null || entry.apiKeys().isEmpty()) {
            log.warn("[持久化路由] Provider {} 无可用 API Key", entry.providerCode());
            return null;
        }
        return providerKeySelector.select(entry.providerCode(), entry.apiKeys(), entry.keySelectionStrategy());
    }

    /** 无需 Key 的 Provider 复用占位条目，id 不落库 */
    private SelectedKeyInfo resolveKey(RoutingConfigSnapshot.ProviderEntry entry, boolean dryRun) {
        return resolveKey(entry, dryRun, null);
    }

    /** 无需 Key 的 Provider 复用占位条目，支持指定亲和 Key ID */
    private SelectedKeyInfo resolveKey(RoutingConfigSnapshot.ProviderEntry entry, boolean dryRun, Long preferredKeyId) {
        if (entry == null) {
            return null;
        }
        if (entry.noAuth()) {
            return new SelectedKeyInfo(ProviderKeyEntry.ANONYMOUS, null, "该提供商无需 API Key");
        }
        if (entry.apiKeys() == null || entry.apiKeys().isEmpty()) {
            return null;
        }
        if (dryRun) {
            ProviderKeySelector.KeySelectionPreview preview = providerKeySelector.peek(
                    entry.providerCode(), entry.apiKeys(), entry.keySelectionStrategy());
            return preview.selected() == null ? null : new SelectedKeyInfo(preview.selected(), preview.selected().id(), preview.reason());
        }
        ProviderKeyEntry selected = preferredKeyId != null
                ? providerKeySelector.selectWithAffinity(
                        entry.providerCode(), entry.apiKeys(), entry.keySelectionStrategy(), preferredKeyId)
                : providerKeySelector.select(
                        entry.providerCode(), entry.apiKeys(), entry.keySelectionStrategy());
        if (selected == null) {
            return null;
        }
        String reason = providerKeySelector.describeSelection(entry.apiKeys(), entry.keySelectionStrategy(), selected);
        if (preferredKeyId != null && preferredKeyId.equals(selected.id())) {
            reason = reason + " (Prompt Cache affinity)";
        }
        return new SelectedKeyInfo(selected, selected.id(), reason);
    }

    private String resolveAndStoreAffinityKey(UnifiedRequest request) {
        if (promptCacheAffinityRouter == null || request == null) {
            return null;
        }
        String key = promptCacheAffinityRouter.resolveAffinityKey(request);
        if (key != null) {
            if (request.getInternalContext() == null) {
                request.setInternalContext(new HashMap<>());
            }
            request.getInternalContext().put(GatewayMetadataKeys.PROMPT_CACHE_AFFINITY_KEY, key);
        }
        return key;
    }

    private void reorderCandidatesForAffinityAndBalance(List<RouteResult> selected,
                                                        PromptCacheAffinityRouter.AffinityTarget affinityTarget,
                                                        boolean dryRun) {
        if (dryRun || selected.size() <= 1) {
            return;
        }
        int i = 0;
        while (i < selected.size()) {
            int priority = selected.get(i).getProviderPriority() != null ? selected.get(i).getProviderPriority() : 0;
            int j = i + 1;
            while (j < selected.size()) {
                int p = selected.get(j).getProviderPriority() != null ? selected.get(j).getProviderPriority() : 0;
                if (p != priority) {
                    break;
                }
                j++;
            }
            int groupSize = j - i;
            if (groupSize > 1) {
                int stickyIdx = -1;
                if (affinityTarget != null) {
                    for (int k = i; k < j; k++) {
                        RouteResult candidate = selected.get(k);
                        if (affinityTarget.providerCode().equals(candidate.getProviderName())
                                && (circuitBreakerManager == null || !circuitBreakerManager.isCircuitOpen(
                                        candidate.getProviderName(), candidate.getTargetModel()))) {
                            stickyIdx = k;
                            break;
                        }
                    }
                }
                if (stickyIdx > i) {
                    RouteResult sticky = selected.remove(stickyIdx);
                    sticky.setRouteSelectionReason(
                            (sticky.getRouteSelectionReason() != null ? sticky.getRouteSelectionReason() : "")
                                    + "（Prompt Cache 亲和命中）");
                    selected.add(i, sticky);
                } else if (stickyIdx == i) {
                    RouteResult sticky = selected.get(i);
                    sticky.setRouteSelectionReason(
                            (sticky.getRouteSelectionReason() != null ? sticky.getRouteSelectionReason() : "")
                                    + "（Prompt Cache 亲和命中）");
                } else {
                    int shift = Math.floorMod(equalPriorityRoundRobin.getAndIncrement(), groupSize);
                    if (shift > 0) {
                        Collections.rotate(selected.subList(i, j), -shift);
                    }
                }
            } else if (affinityTarget != null) {
                RouteResult only = selected.get(i);
                if (affinityTarget.providerCode().equals(only.getProviderName())
                        && (circuitBreakerManager == null || !circuitBreakerManager.isCircuitOpen(
                                only.getProviderName(), only.getTargetModel()))) {
                    only.setRouteSelectionReason(
                            (only.getRouteSelectionReason() != null ? only.getRouteSelectionReason() : "")
                                    + "（Prompt Cache 亲和命中）");
                }
            }
            i = j;
        }
    }

    private record PatternMatchResult(RoutingConfigSnapshot.PatternRoute route) {}

    /** entry 为 ANONYMOUS 占位条目时 id 为 null，确保不写入 provider_key_id */
    private record SelectedKeyInfo(ProviderKeyEntry entry, Long id, String reason) {}
}
