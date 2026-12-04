package com.code.aigateway.core.service;

import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.core.GatewayMetadataKeys;
import com.code.aigateway.core.capability.CapabilityChecker;
import com.code.aigateway.core.capability.ProtocolTransformAnalyzer;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.core.protocol.ProtocolAdapter;
import com.code.aigateway.core.ratelimit.RateLimitService;
import com.code.aigateway.core.resilience.FailoverStrategy;
import com.code.aigateway.core.resilience.RuntimeMetricsTracker;
import com.code.aigateway.core.router.ModelRouter;
import com.code.aigateway.core.router.PromptCacheAffinityRouter;
import com.code.aigateway.core.router.RoutePlan;
import com.code.aigateway.core.router.RouteResult;
import com.code.aigateway.core.trace.TraceDetails;
import com.code.aigateway.core.stats.ActiveRequestTracker;
import com.code.aigateway.core.stats.RequestStatsCollector;
import com.code.aigateway.core.stats.RequestStatsContext;
import com.code.aigateway.provider.ProviderClient;
import com.code.aigateway.provider.ProviderClientFactory;
import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedResponse;
import com.code.aigateway.sdk.model.UnifiedUsage;
import org.springframework.beans.factory.annotation.Autowired;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

/**
 * 网关服务公共基类，提取路由、Failover、统计等非流式编排逻辑。
 */
public abstract class AbstractGatewayService {

    protected final ModelRouter modelRouter;
    protected final CapabilityChecker capabilityChecker;
    protected final ProviderClientFactory providerClientFactory;
    protected final RequestStatsCollector requestStatsCollector;
    protected final FailoverStrategy failoverStrategy;
    protected final ActiveRequestTracker activeRequestTracker;

    @Autowired(required = false)
    protected PromptCacheAffinityRouter promptCacheAffinityRouter;

    @Autowired(required = false)
    protected RuntimeMetricsTracker runtimeMetricsTracker;

    @Autowired(required = false)
    protected RateLimitService rateLimitService;

    @Autowired(required = false)
    protected GatewayProperties gatewayProperties;

    protected AbstractGatewayService(ModelRouter modelRouter, CapabilityChecker capabilityChecker, ProviderClientFactory providerClientFactory, RequestStatsCollector requestStatsCollector, FailoverStrategy failoverStrategy, ActiveRequestTracker activeRequestTracker) {
        this.modelRouter = modelRouter;
        this.capabilityChecker = capabilityChecker;
        this.providerClientFactory = providerClientFactory;
        this.requestStatsCollector = requestStatsCollector;
        this.failoverStrategy = failoverStrategy;
        this.activeRequestTracker = activeRequestTracker;
    }

    /**
     * 非流式请求编排模板：解析 → 预处理 → 路由 → Failover → Provider 调用 → 统计 → 响应编码。
     *
     * @param rawRequest   原始协议请求对象
     * @param adapter      协议适配器
     * @param context      统计上下文（可 null）
     * @param providerCall Provider 调用函数，如 ProviderClient::embedding
     */
    protected Mono<?> executeNonStreaming(Object rawRequest, ProtocolAdapter adapter,
                                          RequestStatsContext context,
                                          BiFunction<ProviderClient, UnifiedRequest, Mono<UnifiedResponse>> providerCall) {
        UnifiedRequest unifiedRequest = adapter.parse(rawRequest);
        onPreRoute(unifiedRequest, context);
        applyActiveRequestInfo(unifiedRequest, context);
        List<RouteResult> candidates = resolveCandidates(unifiedRequest, context);
        String correlationId = context != null ? context.getCorrelationId() : null;

        return failoverStrategy.executeWithFailover(candidates, routeResult -> {
            applyRouteContext(unifiedRequest, routeResult, correlationId, context);
            if (context != null) {
                applyFinalRouteContext(context, routeResult);
            }
            ProviderClient client = providerClientFactory.getClient(routeResult.getProviderType());
            return providerCall.apply(client, unifiedRequest);
        }, correlationId, context)
                .map(response -> {
                    Object encoded = response.getNativePayload() != null
                            && (unifiedRequest.getRequestProtocol().equals(response.getProvider())
                                || ("openai-chat".equals(unifiedRequest.getRequestProtocol())
                                    && "openai".equals(response.getProvider())))
                            ? response.getNativePayload() : adapter.encodeResponse(response);
                    requestStatsCollector.collectSuccess(context, response.getUsage());
                    long latencyMs = context != null ? context.elapsedMs() : 0L;
                    recordSuccessFeedback(unifiedRequest, context, response.getUsage(), latencyMs);
                    return encoded;
                })
                .doOnError(ex -> {
                    requestStatsCollector.collectError(context, ex);
                    recordFailureFeedback(context, ex);
                });
    }

    /**
     * 路由前预处理钩子，子类可覆写以插入自定义逻辑（如 ChatGatewayService 的 thinking 配置提取）。
     */
    protected void onPreRoute(UnifiedRequest request, RequestStatsContext context) {
        // 默认无操作
    }

    protected void applyActiveRequestInfo(UnifiedRequest unifiedRequest, RequestStatsContext context) {
        if (context == null || unifiedRequest == null) {
            return;
        }
        activeRequestTracker.updateRequestInfo(
                context.getCorrelationId(),
                unifiedRequest.getModel(),
                unifiedRequest.getStream()
        );
    }

    protected List<RouteResult> resolveCandidates(UnifiedRequest unifiedRequest, RequestStatsContext context) {
        if (context != null) {
            context.setTerminalStage("ROUTING");
            if (unifiedRequest != null) {
                if (unifiedRequest.getInternalContext() == null) {
                    unifiedRequest.setInternalContext(new HashMap<>());
                }
                unifiedRequest.getInternalContext().put(GatewayMetadataKeys.STATS_CONTEXT, context);
            }
        }
        RoutePlan routePlan;
        try {
            routePlan = modelRouter.routePlan(unifiedRequest);
            if (routePlan == null) {
                // 兼容仅 stub 了 routeAll 的测试 Mock 或简单实现
                routePlan = RoutePlan.of(modelRouter.routeAll(unifiedRequest), null);
            }
        } catch (GatewayException ex) {
            if (context != null) {
                TraceDetails details = getOrCreateTraceDetails(context);
                if (details.getRouteDecision() == null) {
                    details.setRouteDecision(TraceDetails.RouteDecisionTrace.builder()
                            .requestedModel(unifiedRequest.getModel())
                            .requestProtocol(unifiedRequest.getRequestProtocol())
                            .branch("FAILED")
                            .selectionBasis(ex.getMessage())
                            .build());
                }
            }
            throw ex;
        }

        List<RouteResult> candidates = routePlan != null && routePlan.candidates() != null
                ? routePlan.candidates() : List.of();
        TraceDetails.RouteDecisionTrace decision = routePlan != null ? routePlan.decision() : null;
        if (context != null) {
            context.setCandidateCount(candidates.size());
        }

        List<TraceDetails.FilteredCandidate> filtered = new ArrayList<>();
        if (decision != null && decision.getFilteredCandidates() != null) {
            filtered.addAll(decision.getFilteredCandidates());
        }

        if (candidates.isEmpty()) {
            recordRouteDecision(context, decision, unifiedRequest, List.of(), filtered);
            throw new GatewayException(ErrorCode.MODEL_NOT_FOUND,
                    "No available provider for model: " + unifiedRequest.getModel());
        }

        List<RouteResult> compatible = new ArrayList<>(candidates.size());
        GatewayException firstRejection = null;
        for (RouteResult candidate : candidates) {
            try {
                capabilityChecker.validate(unifiedRequest, candidate);
                compatible.add(candidate);
            } catch (GatewayException ex) {
                if (ex.getErrorCode() != ErrorCode.CAPABILITY_NOT_SUPPORTED) {
                    throw ex;
                }
                filtered.add(TraceDetails.FilteredCandidate.builder()
                        .providerCode(candidate.getProviderName())
                        .providerType(candidate.getProviderType() != null ? candidate.getProviderType().name() : null)
                        .targetModel(candidate.getTargetModel())
                        .stage("CAPABILITY_CHECK")
                        .reason(ex.getMessage())
                        .param(ex.getParam())
                        .build());
                if (firstRejection == null) {
                    firstRejection = ex;
                }
            }
        }

        List<TraceDetails.PlannedCandidate> planned = buildPlannedCandidates(unifiedRequest, compatible);
        recordRouteDecision(context, decision, unifiedRequest, planned, filtered);

        if (compatible.isEmpty()) {
            throw firstRejection;
        }
        if (context != null) {
            context.setCandidateCount(compatible.size());
            context.setRouteResult(compatible.get(0));
            applyFinalRouteContext(context, compatible.get(0));
        }
        return compatible;
    }

    private List<TraceDetails.PlannedCandidate> buildPlannedCandidates(UnifiedRequest request, List<RouteResult> candidates) {
        List<TraceDetails.PlannedCandidate> planned = new ArrayList<>(candidates.size());
        for (int i = 0; i < candidates.size(); i++) {
            RouteResult c = candidates.get(i);
            planned.add(TraceDetails.PlannedCandidate.builder()
                    .index(i)
                    .providerCode(c.getProviderName())
                    .providerType(c.getProviderType() != null ? c.getProviderType().name() : null)
                    .targetModel(c.getTargetModel())
                    .priority(c.getProviderPriority())
                    .weight(c.getCandidateWeight())
                    .rank(i + 1)
                    .autoScore(c.getAutoScore())
                    .selectionReason(c.getRouteSelectionReason())
                    .keyPoolSize(c.getProviderKeyEntries() != null ? c.getProviderKeyEntries().size() : null)
                    .keySelectionStrategy(c.getKeySelectionStrategy() != null ? c.getKeySelectionStrategy().name() : null)
                    .selectedKeyMasked(c.getUsedApiKeyPrefix())
                    .selectedKeyRemark(c.getUsedApiKeyRemark())
                    .keySelectionReason(c.getKeySelectionReason() != null ? c.getKeySelectionReason() : buildKeySelectionReason(c))
                    .protocolTransform(ProtocolTransformAnalyzer.analyze(request, c))
                    .build());
        }
        return planned;
    }

    private void recordRouteDecision(RequestStatsContext context,
                                     TraceDetails.RouteDecisionTrace decision,
                                     UnifiedRequest request,
                                     List<TraceDetails.PlannedCandidate> planned,
                                     List<TraceDetails.FilteredCandidate> filtered) {
        if (context == null) {
            return;
        }
        TraceDetails.RouteDecisionTrace target = decision;
        if (target == null) {
            target = TraceDetails.RouteDecisionTrace.builder()
                    .requestedModel(request.getModel())
                    .requestProtocol(request.getRequestProtocol())
                    .totalRawCandidates(planned.size() + filtered.size())
                    .build();
        }
        target.setSelectedCandidates(planned);
        target.setFilteredCandidates(filtered);
        getOrCreateTraceDetails(context).setRouteDecision(target);
    }

    protected void applyRouteContext(UnifiedRequest unifiedRequest, RouteResult routeResult,
                                     String correlationId, RequestStatsContext context) {
        applyBasicRouteContext(unifiedRequest, routeResult, correlationId);
        // 传递多 Key 信息到 metadata，供 ProviderClient Key 降级重试使用
        // 内部对象（候选 Key 含解密后的明文）只能放在 internalContext，与客户端 metadata 严格分离
        unifiedRequest.getInternalContext().put(GatewayMetadataKeys.PROVIDER_KEY_ENTRIES, routeResult.getProviderKeyEntries());
        unifiedRequest.getInternalContext().put(GatewayMetadataKeys.KEY_SELECTION_STRATEGY, routeResult.getKeySelectionStrategy());
        unifiedRequest.getInternalContext().put(GatewayMetadataKeys.USED_API_KEY_PREFIX, routeResult.getUsedApiKeyPrefix());
        // 认证方式：NONE 时 Provider 客户端不发送认证头，且允许 Key 为空
        unifiedRequest.getInternalContext().put(GatewayMetadataKeys.PROVIDER_AUTH_MODE, routeResult.getProviderAuthMode());
        unifiedRequest.getInternalContext().put(GatewayMetadataKeys.THINKING_COMPAT_MODE, routeResult.getThinkingCompatMode());
        unifiedRequest.getInternalContext().put(GatewayMetadataKeys.STATS_CONTEXT, context);
    }

    /**
     * 注入基础路由上下文（provider、model、executionContext）。
     * <p>CountTokensService 等非 Chat 服务也可复用，无需依赖 RequestStatsContext。</p>
     */
    public static void applyBasicRouteContext(UnifiedRequest req, RouteResult routeResult,
                                              String correlationId) {
        req.setProvider(routeResult.getProviderType().name().toLowerCase());
        req.setModel(routeResult.getTargetModel());
        if (req.getMetadata() == null) {
            req.setMetadata(new HashMap<>());
        }
        if (req.getInternalContext() == null) {
            req.setInternalContext(new HashMap<>());
        }
        req.setExecutionContext(buildExecutionContext(routeResult, correlationId));
    }

    protected void applyFinalRouteContext(RequestStatsContext context, RouteResult routeResult) {
        context.setRouteResult(routeResult);
        context.setFinalProviderCode(routeResult.getProviderName());
        context.setFinalProviderType(routeResult.getProviderType().name());
        context.setFinalTargetModel(routeResult.getTargetModel());
        context.setProviderApiKeyMasked(routeResult.getUsedApiKeyPrefix());
        context.setProviderKeyId(routeResult.getProviderKeyId());
        // 记录 Key 选择策略和原因到 trace details
        TraceDetails details = getOrCreateTraceDetails(context);
        details.setKeySelectionStrategy(routeResult.getKeySelectionStrategy() != null
                ? routeResult.getKeySelectionStrategy().name() : null);
        details.setKeySelectionReason(routeResult.getKeySelectionReason() != null
                ? routeResult.getKeySelectionReason() : buildKeySelectionReason(routeResult));
        activeRequestTracker.updateRoute(
                context.getCorrelationId(),
                routeResult.getProviderName(),
                routeResult.getTargetModel()
        );
    }

    /**
     * 获取或创建 trace details 对象，同时同步到 JSON 字段
     */
    private TraceDetails getOrCreateTraceDetails(RequestStatsContext context) {
        TraceDetails details = context.getTraceDetails();
        if (details == null) {
            details = new TraceDetails();
            context.setTraceDetails(details);
        }
        return details;
    }

    /**
     * 构建 Key 选择原因说明（英文，避免 DB 编码和国际化问题）
     */
    private String buildKeySelectionReason(RouteResult routeResult) {
        if (routeResult.getKeySelectionStrategy() == null || routeResult.getUsedApiKeyPrefix() == null) {
            return null;
        }
        return switch (routeResult.getKeySelectionStrategy()) {
            case ROUND_ROBIN -> "Round-robin selection";
            case RANDOM -> "Weighted random selection";
            case FALLBACK -> "Fallback by sort order";
        };
    }

    /** 成功回调：续期 Prompt Cache 亲和绑定、更新实时 EWMA 评分指标、记账 TPM 用量 */
    protected void recordSuccessFeedback(UnifiedRequest request, RequestStatsContext context,
                                         UnifiedUsage usage, long latencyMs) {
        if (context == null) {
            return;
        }
        String providerCode = context.getFinalProviderCode();
        String targetModel = context.getFinalTargetModel();
        if (promptCacheAffinityRouter != null && providerCode != null && request != null) {
            Object rawKey = request.getInternalContext() != null
                    ? request.getInternalContext().get(GatewayMetadataKeys.PROMPT_CACHE_AFFINITY_KEY)
                    : null;
            String affinityKey = rawKey instanceof String s ? s : promptCacheAffinityRouter.resolveAffinityKey(request);
            if (affinityKey != null) {
                promptCacheAffinityRouter.recordBinding(affinityKey, providerCode, context.getProviderKeyId());
            }
        }
        if (runtimeMetricsTracker != null && providerCode != null && targetModel != null) {
            runtimeMetricsTracker.recordSuccess(providerCode, targetModel, latencyMs);
        }
        recordTpmIfEnabled(context, usage);
    }

    /** 失败回调：仅将上游健康故障计入实时 EWMA 可靠性，排除客户端参数/鉴权/限流错误 */
    protected void recordFailureFeedback(RequestStatsContext context, Throwable ex) {
        if (runtimeMetricsTracker == null || context == null) {
            return;
        }
        if (ex instanceof GatewayException gex) {
            ErrorCode code = gex.getErrorCode();
            if (code == ErrorCode.INVALID_REQUEST
                    || code == ErrorCode.AUTH_FAILED
                    || code == ErrorCode.MODEL_NOT_FOUND
                    || code == ErrorCode.CAPABILITY_NOT_SUPPORTED
                    || code == ErrorCode.RATE_LIMITED
                    || code == ErrorCode.CONTEXT_LENGTH_EXCEEDED
                    || code == ErrorCode.PROVIDER_BAD_REQUEST
                    || code == ErrorCode.PROVIDER_RESOURCE_NOT_FOUND) {
                return;
            }
        }
        if (context.getFinalProviderCode() != null && context.getFinalTargetModel() != null) {
            runtimeMetricsTracker.recordFailure(context.getFinalProviderCode(), context.getFinalTargetModel());
        }
    }

    protected void recordTpmIfEnabled(RequestStatsContext context, UnifiedUsage usage) {
        if (rateLimitService == null || context == null || context.getApiKeyHash() == null || usage == null) {
            return;
        }
        long defaultTpm = gatewayProperties != null && gatewayProperties.getRateLimit() != null
                ? gatewayProperties.getRateLimit().getDefaultTpm() : 0L;
        if (defaultTpm <= 0) {
            return;
        }
        long tokens = usage.getTotalTokens() != null && usage.getTotalTokens() > 0
                ? usage.getTotalTokens()
                : (usage.getInputTokens() != null ? usage.getInputTokens() : 0L)
                  + (usage.getOutputTokens() != null ? usage.getOutputTokens() : 0L);
        if (tokens > 0) {
            rateLimitService.recordTpmUsage(context.getApiKeyHash(), tokens);
        }
    }

    protected static UnifiedRequest.ProviderExecutionContext buildExecutionContext(RouteResult routeResult, String correlationId) {
        UnifiedRequest.ProviderExecutionContext ctx = new UnifiedRequest.ProviderExecutionContext();
        ctx.setProviderName(routeResult.getProviderName());
        ctx.setProviderBaseUrl(routeResult.getProviderBaseUrl());
        ctx.setProviderTimeoutSeconds(routeResult.getProviderTimeoutSeconds());
        ctx.setProviderApiKey(routeResult.getProviderApiKey());
        ctx.setCorrelationId(correlationId);
        ctx.setCustomHeaders(routeResult.getCustomHeaders());
        return ctx;
    }
}
