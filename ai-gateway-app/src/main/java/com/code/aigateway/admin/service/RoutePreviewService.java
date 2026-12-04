package com.code.aigateway.admin.service;

import com.code.aigateway.admin.mapper.ApiKeyConfigMapper;
import com.code.aigateway.admin.mapper.ApiKeyDailyUsageMapper;
import com.code.aigateway.admin.model.dataobject.ApiKeyConfigDO;
import com.code.aigateway.admin.model.dataobject.ApiKeyDailyUsageDO;
import com.code.aigateway.admin.model.dataobject.ProviderConfigDO;
import com.code.aigateway.admin.model.req.RoutePreviewReq;
import com.code.aigateway.admin.model.rsp.RoutePreviewOptionsRsp;
import com.code.aigateway.admin.model.rsp.RoutePreviewRsp;
import com.code.aigateway.common.exception.BizException;
import com.code.aigateway.config.GatewayProperties;
import com.code.aigateway.core.capability.CapabilityChecker;
import com.code.aigateway.core.capability.ProtocolTransformAnalyzer;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.core.ratelimit.RateLimitService;
import com.code.aigateway.core.resilience.CircuitBreakerManager;
import com.code.aigateway.core.resilience.FailoverStrategy;
import com.code.aigateway.core.router.KeySelectionStrategy;
import com.code.aigateway.core.router.PersistentModelRouter;
import com.code.aigateway.core.router.ProviderKeyEntry;
import com.code.aigateway.core.router.ProviderKeySelector;
import com.code.aigateway.core.router.RoutePlan;
import com.code.aigateway.core.router.RouteResult;
import com.code.aigateway.core.router.RoutingConfigSnapshot;
import com.code.aigateway.core.router.auto.AutoRequestProfile;
import com.code.aigateway.core.router.auto.AutoRouteRequestClassifier;
import com.code.aigateway.core.runtime.RoutingSnapshotHolder;
import com.code.aigateway.core.trace.TraceDetails;
import com.code.aigateway.sdk.AiGatewaySdk;
import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.model.ProtocolType;
import com.code.aigateway.sdk.model.UnifiedGenerationConfig;
import com.code.aigateway.sdk.model.UnifiedMessage;
import com.code.aigateway.sdk.model.UnifiedPart;
import com.code.aigateway.sdk.model.UnifiedReasoningConfig;
import com.code.aigateway.sdk.model.UnifiedRequest;
import com.code.aigateway.sdk.model.UnifiedResponseFormat;
import com.code.aigateway.sdk.model.UnifiedTool;
import com.code.aigateway.sdk.model.UnifiedToolChoice;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 全链路路由预览与假设故障推演服务（严格只读，不发上游请求、不消耗额度、不递增限流或轮询指针）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RoutePreviewService {

    private final RoutingSnapshotHolder routingSnapshotHolder;
    private final PersistentModelRouter persistentModelRouter;
    private final CapabilityChecker capabilityChecker;
    private final CircuitBreakerManager circuitBreakerManager;
    private final ProviderKeySelector providerKeySelector;
    private final AutoRouteRequestClassifier autoRouteRequestClassifier;
    private final GatewayProperties gatewayProperties;
    private final ApiKeyConfigMapper apiKeyConfigMapper;
    private final ApiKeyDailyUsageMapper apiKeyDailyUsageMapper;
    private final RateLimitService rateLimitService;
    private final AiGatewaySdk aiGatewaySdk;

    /**
     * 获取预览页面所需的选项数据（模型列表、提供商列表、API Key 列表及当前熔断状态）。
     */
    public Mono<RoutePreviewOptionsRsp> loadOptions() {
        return Mono.fromCallable(() -> {
            RoutingConfigSnapshot snapshot = routingSnapshotHolder.get();
            List<RoutePreviewOptionsRsp.ModelOption> models = new ArrayList<>();
            List<RoutePreviewOptionsRsp.ProviderOption> providers = new ArrayList<>();
            Set<String> seenModels = new LinkedHashSet<>();

            if (snapshot != null) {
                // Auto 路由
                snapshot.getAutoRouteMap().forEach((routeKey, entry) -> {
                    String value = "default".equals(routeKey) ? "auto" : "auto:" + routeKey;
                    if (seenModels.add(value)) {
                        models.add(RoutePreviewOptionsRsp.ModelOption.builder()
                                .value(value)
                                .category("AUTO")
                                .hint(String.format("智能路由 (%d 候选)", entry.candidates().size()))
                                .build());
                    }
                });
                // 精确别名
                snapshot.getAliasRouteMap().forEach((alias, candidates) -> {
                    if (seenModels.add(alias)) {
                        models.add(RoutePreviewOptionsRsp.ModelOption.builder()
                                .value(alias)
                                .category("EXACT")
                                .hint(String.format("精确映射 (%d 候选)", candidates.size()))
                                .build());
                    }
                });
                // 模式规则
                for (RoutingConfigSnapshot.PatternRoute pr : snapshot.getPatternRoutes()) {
                    String pattern = pr.originalPattern();
                    if (seenModels.add(pattern)) {
                        models.add(RoutePreviewOptionsRsp.ModelOption.builder()
                                .value(pattern)
                                .category(pr.matchType().name())
                                .hint(String.format("%s 模式 (%d 候选)", pr.matchType().name(), pr.candidates().size()))
                                .build());
                    }
                }
                // 对外支持模型
                for (RoutingConfigSnapshot.SupportedModelEntry sm : snapshot.getSupportedModels()) {
                    if (seenModels.add(sm.modelId())) {
                        models.add(RoutePreviewOptionsRsp.ModelOption.builder()
                                .value(sm.modelId())
                                .category("SUPPORTED")
                                .hint("模型支持表")
                                .build());
                    }
                }
                // 通道列表
                for (RoutingConfigSnapshot.ProviderEntry entry : snapshot.getAllProvidersByPriority()) {
                    providers.add(RoutePreviewOptionsRsp.ProviderOption.builder()
                            .providerCode(entry.providerCode())
                            .providerType(entry.providerType())
                            .priority(entry.priority())
                            .keySelectionStrategy(entry.keySelectionStrategy() != null
                                    ? entry.keySelectionStrategy().name() : KeySelectionStrategy.ROUND_ROBIN.name())
                            .keyCount(entry.apiKeys() != null ? entry.apiKeys().size() : 0)
                            .noAuth(entry.noAuth())
                            .supportedProtocols(entry.supportedProtocols())
                            .build());
                }
            }

            List<RoutePreviewOptionsRsp.ApiKeyOption> apiKeys = apiKeyConfigMapper.selectList(null, null, 0, 100)
                    .stream()
                    .map(k -> RoutePreviewOptionsRsp.ApiKeyOption.builder()
                            .id(k.getId())
                            .name(k.getName())
                            .keyPrefix(k.getKeyPrefix())
                            .status(k.getStatus())
                            .build())
                    .toList();

            List<RoutePreviewOptionsRsp.OpenCircuitItem> openCircuits = circuitBreakerManager.listAbnormalCircuits()
                    .stream()
                    .map(e -> RoutePreviewOptionsRsp.OpenCircuitItem.builder()
                            .providerCode(e.providerCode())
                            .targetModel(e.targetModel())
                            .diagnostics(e.diagnostics())
                            .build())
                    .toList();

            boolean authEnabled = gatewayProperties.getAuth() != null && gatewayProperties.getAuth().isEnabled();
            boolean rateLimitEnabled = gatewayProperties.getRateLimit() != null && gatewayProperties.getRateLimit().isEnabled();
            boolean cbEnabled = gatewayProperties.getCircuitBreaker() != null && gatewayProperties.getCircuitBreaker().isEnabled();
            int defaultMaxRetries = gatewayProperties.getRetry() != null ? gatewayProperties.getRetry().getMaxRetries() : 0;

            return RoutePreviewOptionsRsp.builder()
                    .snapshotLoaded(snapshot != null)
                    .snapshotVersion(snapshot != null ? snapshot.getVersion() : null)
                    .snapshotSource(snapshot != null ? snapshot.getSource() : null)
                    .authEnabled(authEnabled)
                    .rateLimitEnabled(rateLimitEnabled)
                    .circuitBreakerEnabled(cbEnabled)
                    .defaultMaxRetries(defaultMaxRetries)
                    .models(models)
                    .providers(providers)
                    .apiKeys(apiKeys)
                    .openCircuits(openCircuits)
                    .build();
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 执行全链路只读预览与 What-If 假设故障推演。
     */
    public Mono<RoutePreviewRsp> simulate(RoutePreviewReq req) {
        if (req == null) {
            return Mono.error(new BizException("INVALID_PARAM", "请求参数不能为空"));
        }

        UnifiedRequest unifiedRequest;
        try {
            unifiedRequest = buildUnifiedRequest(req);
        } catch (BizException ex) {
            return Mono.error(ex);
        } catch (Exception ex) {
            return Mono.error(new BizException("INVALID_PARAM", "请求解析失败: " + ex.getMessage()));
        }

        List<RoutePreviewReq.FaultInjection> faults = sanitizeFaults(req.getFaultInjections());
        String previewMode = faults.isEmpty() ? "READ_ONLY" : "WHAT_IF";

        return evaluateAdmission(req.getApiKeyConfigId())
                .map(admissionResult -> runSimulation(unifiedRequest, admissionResult, faults, previewMode));
    }

    // ==================== 1. 请求构建（结构化 / 原始 JSON） ====================

    private UnifiedRequest buildUnifiedRequest(RoutePreviewReq req) {
        String normalized = ProtocolType.normalize(
                req.getProtocol() != null && !req.getProtocol().isBlank() ? req.getProtocol() : "openai-chat");
        ProtocolType protocolType = resolveProtocolType(normalized);
        String protocolWire = toWireProtocol(protocolType);

        if ("RAW_JSON".equalsIgnoreCase(req.getMode())) {
            if (req.getRawJson() == null || req.getRawJson().isBlank()) {
                throw new BizException("INVALID_PARAM", "原始 JSON 模式下必须填写请求体 JSON");
            }
            UnifiedRequest parsed = aiGatewaySdk.parse(protocolType, req.getRawJson());
            if ((parsed.getModel() == null || parsed.getModel().isBlank())
                    && req.getModel() != null && !req.getModel().isBlank()) {
                parsed.setModel(req.getModel().trim());
            }
            if (parsed.getModel() == null || parsed.getModel().isBlank()) {
                throw new BizException("INVALID_PARAM", "未解析到模型名：请在 JSON 中提供 model 字段或在上方模型输入框指定");
            }
            if (parsed.getRequestProtocol() == null || parsed.getRequestProtocol().isBlank()) {
                parsed.setRequestProtocol(protocolWire);
            }
            if (parsed.getStream() == null && req.getStream() != null) {
                parsed.setStream(req.getStream());
            }
            return parsed;
        }

        // STRUCTURED 模式
        if (req.getModel() == null || req.getModel().isBlank()) {
            throw new BizException("INVALID_PARAM", "请填写或选择要预览的模型名");
        }
        UnifiedRequest unified = new UnifiedRequest();
        unified.setRequestProtocol(protocolWire);
        unified.setResponseProtocol(protocolWire);
        unified.setModel(req.getModel().trim());
        unified.setStream(Boolean.TRUE.equals(req.getStream()));

        // 构建示例消息（支持估算 Token 与视觉特征）
        UnifiedMessage userMsg = new UnifiedMessage();
        userMsg.setRole("user");
        List<UnifiedPart> parts = new ArrayList<>();
        UnifiedPart textPart = new UnifiedPart();
        textPart.setType(UnifiedPart.TYPE_TEXT);
        textPart.setText(buildSampleTextForTokens(req.getEstimatedInputTokens()));
        parts.add(textPart);

        if (Boolean.TRUE.equals(req.getVision())) {
            UnifiedPart imgPart = new UnifiedPart();
            imgPart.setType(UnifiedPart.TYPE_IMAGE);
            if (Boolean.TRUE.equals(req.getRemoteHttpImage())) {
                imgPart.setUrl("https://example.com/sample-preview.png");
            } else {
                imgPart.setBase64Data("iVBORw0KGgo=");
                imgPart.setMimeType("image/png");
            }
            parts.add(imgPart);
        }
        userMsg.setParts(parts);
        unified.setMessages(List.of(userMsg));

        if (Boolean.TRUE.equals(req.getTools()) || Boolean.TRUE.equals(req.getToolChoiceRequired())) {
            UnifiedTool tool = new UnifiedTool();
            tool.setType("function");
            tool.setName("preview_tool");
            tool.setDescription("Synthetic preview tool for routing simulation");
            tool.setInputSchema(Map.of("type", "object", "properties", Map.of("q", Map.of("type", "string"))));
            unified.setTools(List.of(tool));
        }
        if (Boolean.TRUE.equals(req.getToolChoiceRequired())) {
            UnifiedToolChoice tc = new UnifiedToolChoice();
            tc.setType("required");
            unified.setToolChoice(tc);
        }

        UnifiedGenerationConfig gen = new UnifiedGenerationConfig();
        if (req.getN() != null && req.getN() > 0) {
            gen.setN(req.getN());
        }
        if (req.getRequestedOutputTokens() != null && req.getRequestedOutputTokens() > 0) {
            gen.setMaxOutputTokens(req.getRequestedOutputTokens());
        }
        if (Boolean.TRUE.equals(req.getReasoning())) {
            UnifiedReasoningConfig reasoning = new UnifiedReasoningConfig();
            reasoning.setEnabled(true);
            if (req.getReasoningEffort() != null && !req.getReasoningEffort().isBlank()) {
                reasoning.setEffort(req.getReasoningEffort().trim());
            }
            if (req.getReasoningBudgetTokens() != null && req.getReasoningBudgetTokens() > 0) {
                reasoning.setBudgetTokens(req.getReasoningBudgetTokens());
            }
            gen.setReasoning(reasoning);
        }
        unified.setGenerationConfig(gen);

        if (Boolean.TRUE.equals(req.getJsonOutput())) {
            UnifiedResponseFormat fmt = new UnifiedResponseFormat();
            fmt.setType("json_object");
            unified.setResponseFormat(fmt);
        }
        if (req.getIntent() != null && !req.getIntent().isBlank()) {
            Map<String, Object> meta = new HashMap<>();
            meta.put("intent", req.getIntent().trim().toUpperCase());
            unified.setMetadata(meta);
        }
        if ("openai-embedding".equals(protocolWire)) {
            unified.setEmbeddingInput("preview embedding text");
        } else if ("rerank".equals(protocolWire)) {
            unified.setRerankQuery("preview query");
            unified.setRerankDocuments(List.of("doc-1", "doc-2"));
        }
        return unified;
    }

    private ProtocolType resolveProtocolType(String normalizedProtocol) {
        return switch (normalizedProtocol) {
            case "openai_chat", "openai" -> ProtocolType.OPENAI_CHAT;
            case "openai_responses", "responses" -> ProtocolType.OPENAI_RESPONSES;
            case "anthropic" -> ProtocolType.ANTHROPIC;
            case "gemini" -> ProtocolType.GEMINI;
            case "openai_embedding", "embedding" -> ProtocolType.OPENAI_EMBEDDING;
            case "rerank" -> ProtocolType.RERANK;
            default -> throw new BizException("INVALID_PARAM", "不支持的入站协议: " + normalizedProtocol);
        };
    }

    private String toWireProtocol(ProtocolType protocolType) {
        return switch (protocolType) {
            case OPENAI_CHAT -> "openai-chat";
            case OPENAI_RESPONSES -> "openai-responses";
            case ANTHROPIC -> "anthropic";
            case GEMINI -> "gemini";
            case OPENAI_EMBEDDING -> "openai-embedding";
            case RERANK -> "rerank";
        };
    }

    private String buildSampleTextForTokens(Integer estimatedTokens) {
        if (estimatedTokens == null || estimatedTokens <= 0) {
            return "Preview prompt for AI Gateway routing simulation.";
        }
        // TokenEstimator 按 ASCII 约 4 chars/token 估算，反向构造近似长度字符串（封顶 200k 字符避免大内存分配）
        int targetChars = Math.min(Math.max(16, estimatedTokens * 4), 200_000);
        return "a ".repeat(Math.max(1, targetChars / 2));
    }

    // ==================== 2. 只读准入预检（鉴权 / 额度 / 限流） ====================

    private Mono<AdmissionCheckResult> evaluateAdmission(Long apiKeyConfigId) {
        boolean authEnabled = gatewayProperties.getAuth() != null && gatewayProperties.getAuth().isEnabled();
        boolean rlEnabled = gatewayProperties.getRateLimit() != null && gatewayProperties.getRateLimit().isEnabled();

        if (!authEnabled) {
            TraceDetails.AdmissionTrace trace = TraceDetails.AdmissionTrace.builder()
                    .authEnabled(false)
                    .authStatus("DISABLED")
                    .quotaStatus("SKIPPED")
                    .rateLimitEnabled(rlEnabled)
                    .rateLimitStatus("SKIPPED")
                    .build();
            return Mono.just(AdmissionCheckResult.passed(trace));
        }

        if (apiKeyConfigId == null) {
            TraceDetails.AdmissionTrace trace = TraceDetails.AdmissionTrace.builder()
                    .authEnabled(true)
                    .authStatus("SKIPPED")
                    .authRejectReason("未选择模拟 API Key，预演跳过鉴权/额度/限流拦截，直接推演后续路由与容错")
                    .quotaStatus("SKIPPED")
                    .rateLimitEnabled(rlEnabled)
                    .rateLimitStatus("SKIPPED")
                    .build();
            return Mono.just(AdmissionCheckResult.passed(trace));
        }

        return Mono.fromCallable(() -> {
            ApiKeyConfigDO config = apiKeyConfigMapper.selectById(apiKeyConfigId);
            if (config == null) {
                return new ApiKeyLoadResult(null, null);
            }
            ApiKeyDailyUsageDO dailyUsage = null;
            if (config.getDailyTokenLimit() != null || config.getDailyCostLimit() != null) {
                try {
                    dailyUsage = apiKeyDailyUsageMapper.selectByConfigIdAndDate(config.getId(), LocalDate.now());
                } catch (Exception ignored) {
                    // fail-open
                }
            }
            return new ApiKeyLoadResult(config, dailyUsage);
        }).subscribeOn(Schedulers.boundedElastic())
                .flatMap(loaded -> {
                    ApiKeyConfigDO config = loaded.config();
                    if (config == null) {
                        TraceDetails.AdmissionTrace trace = TraceDetails.AdmissionTrace.builder()
                                .authEnabled(true)
                                .authStatus("FAILED")
                                .authRejectReason("指定的 API Key 配置不存在或已删除")
                                .quotaStatus("SKIPPED")
                                .rateLimitEnabled(rlEnabled)
                                .rateLimitStatus("SKIPPED")
                                .build();
                        return Mono.just(AdmissionCheckResult.rejected(trace, "AUTH", "AUTH_FAILED", "Invalid API key"));
                    }

                    TraceDetails.AdmissionTrace trace = TraceDetails.AdmissionTrace.builder()
                            .authEnabled(true)
                            .apiKeyPrefix(config.getKeyPrefix())
                            .apiKeyName(config.getName())
                            .rateLimitEnabled(rlEnabled)
                            .build();

                    // 状态 / 过期 / 总次数校验
                    String authError = validateKeyConfig(config);
                    if (authError != null) {
                        trace.setAuthStatus("FAILED");
                        trace.setAuthRejectReason(authError);
                        trace.setQuotaStatus("SKIPPED");
                        trace.setRateLimitStatus("SKIPPED");
                        return Mono.just(AdmissionCheckResult.rejected(trace, "AUTH", "AUTH_FAILED", authError));
                    }
                    trace.setAuthStatus("PASSED");

                    // 额度校验（只读）
                    String quotaError = validateQuota(config, loaded.dailyUsage());
                    boolean hasQuota = config.getTotalTokenLimit() != null || config.getDailyTokenLimit() != null
                            || config.getTotalCostLimit() != null || config.getDailyCostLimit() != null;
                    if (quotaError != null) {
                        trace.setQuotaStatus("EXCEEDED");
                        trace.setQuotaDetail(quotaError);
                        trace.setRateLimitStatus("SKIPPED");
                        return Mono.just(AdmissionCheckResult.rejected(trace, "QUOTA", "QUOTA_EXCEEDED", quotaError));
                    }
                    trace.setQuotaStatus(hasQuota ? "PASSED" : "NOT_CONFIGURED");
                    if (hasQuota) {
                        trace.setQuotaDetail(buildQuotaSummary(config, loaded.dailyUsage()));
                    }

                    // 限流只读预览
                    if (!rlEnabled) {
                        trace.setRateLimitStatus("DISABLED");
                        return Mono.just(AdmissionCheckResult.passed(trace));
                    }
                    GatewayProperties.RateLimitProperties rlProps = gatewayProperties.getRateLimit();
                    int rpmLimit = config.getRpmLimit() != null ? config.getRpmLimit() : rlProps.getDefaultRpm();
                    int hourlyLimit = config.getHourlyLimit() != null ? config.getHourlyLimit() : rlProps.getDefaultHourlyRpm();
                    return rateLimitService.peekRateLimit(config.getKeyHash(), rpmLimit, hourlyLimit)
                            .map(peek -> {
                                trace.setRpmLimit(peek.rpmLimit());
                                trace.setRpmRemaining(peek.rpmRemaining());
                                trace.setHourlyLimit(peek.hourlyLimit());
                                trace.setHourlyRemaining(peek.hourlyRemaining());
                                if (!peek.redisAvailable()) {
                                    trace.setRateLimitStatus("PASSED");
                                    trace.setRateLimitDetail("Redis 不可用，按 fail-open 策略放行");
                                    return AdmissionCheckResult.passed(trace);
                                }
                                if (!peek.allowed()) {
                                    trace.setRateLimitStatus("EXCEEDED");
                                    String msg = String.format("触发限流：分钟已用 %d/%d，小时已用 %d/%d",
                                            peek.rpmUsed(), peek.rpmLimit(), peek.hourlyUsed(), peek.hourlyLimit());
                                    trace.setRateLimitDetail(msg);
                                    return AdmissionCheckResult.rejected(trace, "RATE_LIMIT", "RATE_LIMITED", msg);
                                }
                                trace.setRateLimitStatus("PASSED");
                                trace.setRateLimitDetail(String.format("通过（分钟剩余 %d/%d，小时剩余 %d/%d）",
                                        peek.rpmRemaining(), peek.rpmLimit(), peek.hourlyRemaining(), peek.hourlyLimit()));
                                return AdmissionCheckResult.passed(trace);
                            });
                });
    }

    private String validateKeyConfig(ApiKeyConfigDO config) {
        if (!"ACTIVE".equals(config.getStatus())) {
            return "API Key 已被禁用（status=" + config.getStatus() + "）";
        }
        if (config.getExpireTime() != null && config.getExpireTime().isBefore(LocalDateTime.now())) {
            return "API Key 已过期（expireTime=" + config.getExpireTime() + "）";
        }
        if (config.getTotalLimit() != null && config.getUsedCount() != null
                && config.getUsedCount() >= config.getTotalLimit()) {
            return String.format("API Key 总调用次数已达上限（%d/%d）", config.getUsedCount(), config.getTotalLimit());
        }
        return null;
    }

    private String validateQuota(ApiKeyConfigDO config, ApiKeyDailyUsageDO dailyUsage) {
        if (config.getTotalTokenLimit() != null && config.getUsedTokenCount() != null
                && config.getUsedTokenCount() >= config.getTotalTokenLimit()) {
            return String.format("累计 Token 额度耗尽（%d/%d）", config.getUsedTokenCount(), config.getTotalTokenLimit());
        }
        if (config.getTotalCostLimit() != null && config.getUsedCost() != null
                && config.getUsedCost().compareTo(config.getTotalCostLimit()) >= 0) {
            return String.format("累计成本额度耗尽（$%s/$%s）", config.getUsedCost(), config.getTotalCostLimit());
        }
        long dailyTokens = dailyUsage != null && dailyUsage.getUsedTokenCount() != null ? dailyUsage.getUsedTokenCount() : 0L;
        BigDecimal dailyCost = dailyUsage != null && dailyUsage.getUsedCost() != null ? dailyUsage.getUsedCost() : BigDecimal.ZERO;
        if (config.getDailyTokenLimit() != null && dailyTokens >= config.getDailyTokenLimit()) {
            return String.format("当日 Token 额度耗尽（%d/%d）", dailyTokens, config.getDailyTokenLimit());
        }
        if (config.getDailyCostLimit() != null && dailyCost.compareTo(config.getDailyCostLimit()) >= 0) {
            return String.format("当日成本额度耗尽（$%s/$%s）", dailyCost, config.getDailyCostLimit());
        }
        return null;
    }

    private String buildQuotaSummary(ApiKeyConfigDO config, ApiKeyDailyUsageDO dailyUsage) {
        List<String> items = new ArrayList<>();
        if (config.getTotalTokenLimit() != null) {
            items.add(String.format("总 Token %d/%d",
                    config.getUsedTokenCount() != null ? config.getUsedTokenCount() : 0L, config.getTotalTokenLimit()));
        }
        if (config.getDailyTokenLimit() != null) {
            long dt = dailyUsage != null && dailyUsage.getUsedTokenCount() != null ? dailyUsage.getUsedTokenCount() : 0L;
            items.add(String.format("日 Token %d/%d", dt, config.getDailyTokenLimit()));
        }
        if (config.getTotalCostLimit() != null) {
            items.add(String.format("总成本 $%s/$%s",
                    config.getUsedCost() != null ? config.getUsedCost() : BigDecimal.ZERO, config.getTotalCostLimit()));
        }
        if (config.getDailyCostLimit() != null) {
            BigDecimal dc = dailyUsage != null && dailyUsage.getUsedCost() != null ? dailyUsage.getUsedCost() : BigDecimal.ZERO;
            items.add(String.format("日成本 $%s/$%s", dc, config.getDailyCostLimit()));
        }
        return String.join(" · ", items);
    }

    // ==================== 3. 路由 + 能力校验 + 容错与 What-If 推演 ====================

    private RoutePreviewRsp runSimulation(UnifiedRequest request,
                                          AdmissionCheckResult admission,
                                          List<RoutePreviewReq.FaultInjection> faults,
                                          String previewMode) {
        RoutingConfigSnapshot snapshot = routingSnapshotHolder.get();
        AutoRequestProfile profile = autoRouteRequestClassifier.classify(request);
        RoutePreviewRsp.ParsedRequestSummary parsedSummary = RoutePreviewRsp.ParsedRequestSummary.builder()
                .model(request.getModel())
                .protocol(request.getRequestProtocol())
                .stream(Boolean.TRUE.equals(request.getStream()))
                .messageCount(request.getMessages() != null ? request.getMessages().size() : 0)
                .toolCount(request.getTools() != null ? request.getTools().size() : 0)
                .hasVision(profile.visionRequired())
                .hasReasoning(profile.reasoningRequired())
                .jsonOutput(profile.jsonRequired())
                .n(request.getGenerationConfig() != null ? request.getGenerationConfig().getN() : null)
                .estimatedInputTokens(profile.estimatedInputTokens())
                .requestedOutputTokens(profile.requestedOutputTokens())
                .build();

        Boolean thinkingEnabled = request.getGenerationConfig() != null && request.getGenerationConfig().getReasoning() != null
                ? request.getGenerationConfig().getReasoning().getEnabled() : null;
        String thinkingDepth = extractThinkingDepth(request);

        TraceDetails traceDetails = new TraceDetails();
        traceDetails.setAdmission(admission.trace());

        // 若准入已拒绝，依然继续推演路由供管理员参考，但最终状态标为 REJECTED
        RoutePlan routePlan = null;
        GatewayException routingError = null;
        try {
            routePlan = persistentModelRouter.previewRoutePlan(request);
        } catch (GatewayException ex) {
            routingError = ex;
        }

        if (routingError != null) {
            traceDetails.setRouteDecision(TraceDetails.RouteDecisionTrace.builder()
                    .requestedModel(request.getModel())
                    .requestProtocol(request.getRequestProtocol())
                    .snapshotVersion(snapshot != null ? snapshot.getVersion() : null)
                    .branch("FAILED")
                    .selectionBasis(routingError.getMessage())
                    .selectedCandidates(List.of())
                    .filteredCandidates(List.of())
                    .build());
            return buildResponse(previewMode, snapshot, request, thinkingEnabled, thinkingDepth, parsedSummary,
                    traceDetails, List.of(), faults.size(),
                    admission.rejected() ? "REJECTED" : "ERROR",
                    admission.rejected() ? admission.terminalStage() : "ROUTING",
                    admission.rejected() ? admission.errorCode() : routingError.getErrorCode().name(),
                    admission.rejected() ? admission.errorMessage() : routingError.getMessage(),
                    null, null, null);
        }

        TraceDetails.RouteDecisionTrace decision = routePlan.decision();
        List<TraceDetails.FilteredCandidate> filtered = new ArrayList<>();
        if (decision != null && decision.getFilteredCandidates() != null) {
            filtered.addAll(decision.getFilteredCandidates());
        }

        // 执行 DefaultCapabilityChecker 过滤
        List<RouteResult> compatible = new ArrayList<>();
        GatewayException firstCapRejection = null;
        for (RouteResult candidate : routePlan.candidates()) {
            try {
                capabilityChecker.validate(request, candidate);
                compatible.add(candidate);
            } catch (GatewayException ex) {
                if (ex.getErrorCode() != ErrorCode.CAPABILITY_NOT_SUPPORTED) {
                    firstCapRejection = ex;
                } else if (firstCapRejection == null) {
                    firstCapRejection = ex;
                }
                filtered.add(TraceDetails.FilteredCandidate.builder()
                        .providerCode(candidate.getProviderName())
                        .providerType(candidate.getProviderType() != null ? candidate.getProviderType().name() : null)
                        .targetModel(candidate.getTargetModel())
                        .stage("CAPABILITY_CHECK")
                        .reason(ex.getMessage())
                        .param(ex.getParam())
                        .build());
            }
        }

        List<TraceDetails.PlannedCandidate> planned = new ArrayList<>(compatible.size());
        List<RoutePreviewRsp.CandidateKeyPoolPreview> keyPoolPreviews = new ArrayList<>(compatible.size());
        for (int i = 0; i < compatible.size(); i++) {
            RouteResult c = compatible.get(i);
            TraceDetails.ProtocolTransformInfo transform = ProtocolTransformAnalyzer.analyze(request, c);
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
                    .keySelectionReason(c.getKeySelectionReason())
                    .protocolTransform(transform)
                    .build());
            keyPoolPreviews.add(buildKeyPoolPreview(i, c));
        }

        if (decision == null) {
            decision = TraceDetails.RouteDecisionTrace.builder()
                    .requestedModel(request.getModel())
                    .requestProtocol(request.getRequestProtocol())
                    .snapshotVersion(snapshot != null ? snapshot.getVersion() : null)
                    .build();
        }
        decision.setSelectedCandidates(planned);
        decision.setFilteredCandidates(filtered);
        traceDetails.setRouteDecision(decision);

        if (compatible.isEmpty()) {
            String errCode = firstCapRejection != null ? firstCapRejection.getErrorCode().name() : ErrorCode.PROVIDER_NOT_FOUND.name();
            String errMsg = firstCapRejection != null ? firstCapRejection.getMessage()
                    : (decision.getSelectionBasis() != null ? decision.getSelectionBasis()
                    : "无可用候选提供商可承接该请求");
            return buildResponse(previewMode, snapshot, request, thinkingEnabled, thinkingDepth, parsedSummary,
                    traceDetails, keyPoolPreviews, faults.size(),
                    admission.rejected() ? "REJECTED" : "ERROR",
                    admission.rejected() ? admission.terminalStage() : "ROUTING",
                    admission.rejected() ? admission.errorCode() : errCode,
                    admission.rejected() ? admission.errorMessage() : errMsg,
                    null, null, null);
        }

        // 准入被拒绝时，不再模拟上游调用，但把候选全标为 SKIPPED/STANDBY 供查看
        if (admission.rejected()) {
            for (int i = 0; i < compatible.size(); i++) {
                RouteResult c = compatible.get(i);
                TraceDetails.CandidateAttempt attempt = buildBaseAttempt(i, c, planned.get(i).getProtocolTransform());
                attempt.setStatus("SKIPPED");
                attempt.setCircuitBreaker(circuitBreakerManager.getDiagnostics(c.getProviderName(), c.getTargetModel()));
                attempt.setFailoverDecision(TraceDetails.FailoverDecision.builder()
                        .action("NONE")
                        .reason("请求已在准入阶段（" + admission.terminalStage() + "）被拦截，不会进入上游调用")
                        .build());
                traceDetails.addCandidateAttempt(attempt);
            }
            return buildResponse(previewMode, snapshot, request, thinkingEnabled, thinkingDepth, parsedSummary,
                    traceDetails, keyPoolPreviews, faults.size(),
                    "REJECTED", admission.terminalStage(), admission.errorCode(), admission.errorMessage(),
                    null, null, null);
        }

        // 模拟执行链：真实熔断状态 + What-If 故障注入
        ExecutionSimOutcome sim = simulateExecutionChain(compatible, planned, request, faults, traceDetails);

        return buildResponse(previewMode, snapshot, request, thinkingEnabled, thinkingDepth, parsedSummary,
                traceDetails, keyPoolPreviews, faults.size(),
                sim.overallStatus(), sim.terminalStage(), sim.errorCode(), sim.errorMessage(),
                sim.finalProviderCode(), sim.finalProviderType(), sim.finalTargetModel());
    }

    private ExecutionSimOutcome simulateExecutionChain(List<RouteResult> candidates,
                                                       List<TraceDetails.PlannedCandidate> planned,
                                                       UnifiedRequest request,
                                                       List<RoutePreviewReq.FaultInjection> faults,
                                                       TraceDetails traceDetails) {
        int maxRetries = gatewayProperties.getRetry() != null ? Math.max(0, gatewayProperties.getRetry().getMaxRetries()) : 0;
        long initialBackoff = gatewayProperties.getRetry() != null ? gatewayProperties.getRetry().getInitialIntervalMs() : 1000L;
        long maxBackoff = gatewayProperties.getRetry() != null ? gatewayProperties.getRetry().getMaxIntervalMs() : 30000L;
        boolean isStream = Boolean.TRUE.equals(request.getStream());

        int attemptsCount = 0;
        int failoversCount = 0;
        int retriesCount = 0;
        int circuitSkippedCount = 0;
        boolean terminated = false;
        // 与 FailoverStrategy.buildAllFailedException 对齐：仅 CONTEXT_LENGTH_EXCEEDED 视为可透传的 actionable 失败
        int failedCandidates = 0;
        List<ErrorCode> actionableFailures = new ArrayList<>();

        String overallStatus = "ERROR";
        String terminalStage = "FAILOVER";
        String errorCode = ErrorCode.PROVIDER_CIRCUIT_OPEN.name();
        String errorMessage = "所有候选通道均不可用或已失败";
        String finalProviderCode = null;
        String finalProviderType = null;
        String finalTargetModel = null;

        for (int i = 0; i < candidates.size(); i++) {
            RouteResult c = candidates.get(i);
            RouteResult next = (i + 1 < candidates.size()) ? candidates.get(i + 1) : null;
            TraceDetails.CandidateAttempt attempt = buildBaseAttempt(i, c, planned.get(i).getProtocolTransform());
            TraceDetails.CircuitBreakerInfo realCb = circuitBreakerManager.getDiagnostics(c.getProviderName(), c.getTargetModel());
            RoutePreviewReq.FaultInjection fault = findMatchingFault(faults, c);

            if (terminated) {
                attempt.setStatus("STANDBY");
                attempt.setCircuitBreaker(realCb);
                attempt.setFailoverDecision(TraceDetails.FailoverDecision.builder()
                        .action("NONE")
                        .reason("前置候选已终结流程，作为备用候选未触发调用")
                        .build());
                traceDetails.addCandidateAttempt(attempt);
                continue;
            }

            attemptsCount++;

            // 1. 熔断判定（先看真实熔断状态，再看 What-If 注入的 CIRCUIT_OPEN）
            boolean realOpen = realCb != null && "OPEN".equals(realCb.getState());
            boolean simOpen = fault != null && "CIRCUIT_OPEN".equalsIgnoreCase(fault.getFaultType());
            if (realOpen || simOpen) {
                // 熔断跳过在真实链路中也会进入 candidateErrors（非 actionable），必须计入失败候选数
                circuitSkippedCount++;
                failedCandidates++;
                TraceDetails.CircuitBreakerInfo cbToShow = realOpen ? realCb : TraceDetails.CircuitBreakerInfo.builder()
                        .state("OPEN")
                        .failureRate(100f)
                        .failureRateThreshold(gatewayProperties.getCircuitBreaker() != null
                                ? gatewayProperties.getCircuitBreaker().getFailureRateThreshold() : 50f)
                        .waitDurationInOpenStateMs(gatewayProperties.getCircuitBreaker() != null
                                ? (long) gatewayProperties.getCircuitBreaker().getWaitDurationInOpenStateMs() : 60000L)
                        .remainingOpenMs(gatewayProperties.getCircuitBreaker() != null
                                ? (long) gatewayProperties.getCircuitBreaker().getWaitDurationInOpenStateMs() : 60000L)
                        .triggerReason(fault.getCustomMessage() != null && !fault.getCustomMessage().isBlank()
                                ? fault.getCustomMessage() : "【假设推演】模拟该通道熔断器处于 OPEN 状态")
                        .simulated(true)
                        .build();
                attempt.setStatus("CIRCUIT_OPEN");
                attempt.setCircuitBreaker(cbToShow);
                attempt.setErrorType("CIRCUIT_OPEN");
                attempt.setErrorMessage(cbToShow.getTriggerReason());
                attempt.setSimulated(simOpen && !realOpen);
                if (next != null) {
                    attempt.setFailoverDecision(TraceDetails.FailoverDecision.builder()
                            .action("SWITCH_NEXT")
                            .reason("当前候选熔断已打开，直接跳过并切换至下一候选")
                            .nextProviderCode(next.getProviderName())
                            .nextTargetModel(next.getTargetModel())
                            .build());
                } else {
                    attempt.setFailoverDecision(TraceDetails.FailoverDecision.builder()
                            .action("ALL_FAILED")
                            .reason("当前候选熔断已打开，且已无更多备用候选")
                            .build());
                    overallStatus = "ERROR";
                    terminalStage = "FAILOVER";
                    errorCode = resolveAllFailedCode(actionableFailures, failedCandidates);
                    errorMessage = "所有候选通道均处于熔断打开状态";
                }
                traceDetails.addCandidateAttempt(attempt);
                continue;
            }

            attempt.setCircuitBreaker(realCb);

            // 2. 无故障注入 -> 预期调用成功
            if (fault == null) {
                attempt.setStatus("SUCCESS");
                attempt.setFailoverDecision(TraceDetails.FailoverDecision.builder()
                        .action("NONE")
                        .reason(i > 0 ? "经前置跳过/Failover 后由本候选承接并预期成功" : "首选候选熔断闭合、能力匹配，预期直接承接成功")
                        .build());
                traceDetails.addCandidateAttempt(attempt);
                traceDetails.setFinalProviderCode(c.getProviderName());
                traceDetails.setFinalTargetModel(c.getTargetModel());
                traceDetails.setKeySelectionStrategy(attempt.getKeySelectionStrategy());
                traceDetails.setKeySelectionReason(attempt.getKeySelectionReason());
                overallStatus = "SUCCESS";
                terminalStage = null;
                errorCode = null;
                errorMessage = null;
                finalProviderCode = c.getProviderName();
                finalProviderType = c.getProviderType() != null ? c.getProviderType().name() : null;
                finalTargetModel = c.getTargetModel();
                terminated = true;
                continue;
            }

            // 3. What-If 故障模拟
            attempt.setSimulated(true);
            String fType = fault.getFaultType().trim().toUpperCase();
            if ("STREAM_MID_ERROR".equals(fType) && !isStream) {
                // 首 Token 后中断只会发生在流式响应，非流式请求下该注入不适用
                attempt.setSimulated(false);
                attempt.setStatus("SUCCESS");
                attempt.setFailoverDecision(TraceDetails.FailoverDecision.builder()
                        .action("NONE")
                        .reason("非流式请求不适用 STREAM_MID_ERROR（首 Token 后中断仅发生在流式响应），按正常成功演示")
                        .build());
                traceDetails.addCandidateAttempt(attempt);
                traceDetails.setFinalProviderCode(c.getProviderName());
                traceDetails.setFinalTargetModel(c.getTargetModel());
                traceDetails.setKeySelectionStrategy(attempt.getKeySelectionStrategy());
                traceDetails.setKeySelectionReason(attempt.getKeySelectionReason());
                overallStatus = "SUCCESS";
                terminalStage = null;
                errorCode = null;
                errorMessage = null;
                finalProviderCode = c.getProviderName();
                finalProviderType = c.getProviderType() != null ? c.getProviderType().name() : null;
                finalTargetModel = c.getTargetModel();
                terminated = true;
                continue;
            }
            switch (fType) {
                case "RATE_LIMIT_429" -> {
                    List<ProviderKeyEntry> allKeys = c.getProviderKeyEntries() != null ? c.getProviderKeyEntries() : List.of();
                    ProviderKeyEntry initialKey = findKeyById(allKeys, c.getProviderKeyId());
                    List<ProviderKeyEntry> backupKeys = providerKeySelector.buildDegradationOrder(
                            allKeys, initialKey, c.getKeySelectionStrategy());
                    int maxAvailableDegradations = backupKeys.size();
                    int requestedFailKeys = fault.getRateLimitFailKeys() != null && fault.getRateLimitFailKeys() > 0
                            ? fault.getRateLimitFailKeys() : (maxAvailableDegradations + 1);

                    List<TraceDetails.KeyDegradationEvent> degEvents = new ArrayList<>();
                    ProviderKeyEntry prevKey = initialKey;
                    int hops = Math.min(requestedFailKeys, maxAvailableDegradations);
                    for (int h = 0; h < hops; h++) {
                        ProviderKeyEntry nextKey = backupKeys.get(h);
                        degEvents.add(TraceDetails.KeyDegradationEvent.builder()
                                .step(h + 1)
                                .fromKeyMasked(prevKey != null ? prevKey.apiKeyPrefix() : c.getUsedApiKeyPrefix())
                                .fromKeyRemark(prevKey != null ? prevKey.remark() : c.getUsedApiKeyRemark())
                                .toKeyMasked(nextKey.apiKeyPrefix())
                                .toKeyRemark(nextKey.remark())
                                .httpStatus(429)
                                .reason("【假设推演】上游返回 HTTP 429 限流，自动切换同通道备用 Key")
                                .build());
                        prevKey = nextKey;
                    }
                    if (!degEvents.isEmpty()) {
                        attempt.setKeyDegradations(degEvents);
                    }

                    if (requestedFailKeys <= maxAvailableDegradations) {
                        // 降级到备用 Key 后恢复成功
                        attempt.setStatus("SUCCESS");
                        attempt.setFailoverDecision(TraceDetails.FailoverDecision.builder()
                                .action("NONE")
                                .reason(String.format("【假设推演】前 %d 个 Key 触发 429，同通道降级切换至备用 Key（%s）后成功恢复，无需跨通道 Failover",
                                        requestedFailKeys, prevKey != null ? displayKey(prevKey) : "-"))
                                .build());
                        traceDetails.addCandidateAttempt(attempt);
                        traceDetails.setFinalProviderCode(c.getProviderName());
                        traceDetails.setFinalTargetModel(c.getTargetModel());
                        traceDetails.setKeySelectionStrategy(attempt.getKeySelectionStrategy());
                        traceDetails.setKeySelectionReason(attempt.getKeySelectionReason());
                        overallStatus = "SUCCESS";
                        terminalStage = null;
                        errorCode = null;
                        errorMessage = null;
                        finalProviderCode = c.getProviderName();
                        finalProviderType = c.getProviderType() != null ? c.getProviderType().name() : null;
                        finalTargetModel = c.getTargetModel();
                        terminated = true;
                    } else {
                        // Key 池耗尽，触发跨 Provider Failover
                        attempt.setStatus("FAILED");
                        attempt.setHttpStatus(429);
                        attempt.setErrorType("rate_limit_error");
                        attempt.setErrorMessage(customOrDefault(fault,
                                maxAvailableDegradations > 0
                                        ? String.format("【假设推演】HTTP 429 限流，尝试 %d 次同通道 Key 降级仍全部受限", maxAvailableDegradations)
                                        : "【假设推演】HTTP 429 限流，该通道仅 1 个 Key 无法内部降级"));
                        if (next != null) {
                            failoversCount++;
                            attempt.setFailoverDecision(TraceDetails.FailoverDecision.builder()
                                    .action("SWITCH_NEXT")
                                    .reason("同通道 Key 降级已耗尽，触发跨通道 Failover 切换下一候选")
                                    .nextProviderCode(next.getProviderName())
                                    .nextTargetModel(next.getTargetModel())
                                    .build());
                        } else {
                            failedCandidates++;
                            attempt.setFailoverDecision(TraceDetails.FailoverDecision.builder()
                                    .action("ALL_FAILED")
                                    .reason("同通道 Key 降级已耗尽，且已无更多备用通道")
                                    .build());
                            overallStatus = "ERROR";
                            terminalStage = candidates.size() == 1 ? "UPSTREAM" : "FAILOVER";
                            errorCode = candidates.size() == 1
                                    ? ErrorCode.PROVIDER_RATE_LIMIT.name()
                                    : resolveAllFailedCode(actionableFailures, failedCandidates);
                            errorMessage = attempt.getErrorMessage();
                        }
                        traceDetails.addCandidateAttempt(attempt);
                    }
                }
                case "SERVER_ERROR_500", "TIMEOUT" -> {
                    boolean isTimeout = "TIMEOUT".equals(fType);
                    Integer status = isTimeout ? 504 : 500;
                    String code = isTimeout ? ErrorCode.PROVIDER_TIMEOUT.name() : ErrorCode.PROVIDER_SERVER_ERROR.name();
                    String errText = customOrDefault(fault, isTimeout
                            ? "【假设推演】上游连接/读取超时"
                            : "【假设推演】上游返回 HTTP 500 服务端错误");

                    List<TraceDetails.RetryEvent> retryEvents = new ArrayList<>();
                    for (int r = 1; r <= maxRetries; r++) {
                        long backoff = initialBackoff > 0
                                ? Math.min(initialBackoff << Math.min(r - 1, 20), maxBackoff) : 0L;
                        retryEvents.add(TraceDetails.RetryEvent.builder()
                                .attempt(r)
                                .maxRetries(maxRetries)
                                .errorCode(code)
                                .httpStatus(status)
                                .reason(errText)
                                .baseBackoffMs(backoff)
                                .build());
                    }
                    retriesCount += maxRetries;
                    attempt.setRetryCount(maxRetries);
                    if (!retryEvents.isEmpty()) {
                        attempt.setRetryEvents(retryEvents);
                    }
                    attempt.setStatus("FAILED");
                    attempt.setHttpStatus(status);
                    attempt.setErrorType(isTimeout ? "timeout" : "server_error");
                    attempt.setErrorMessage(errText);
                    if (next != null) {
                        failoversCount++;
                        attempt.setFailoverDecision(TraceDetails.FailoverDecision.builder()
                                .action("SWITCH_NEXT")
                                .reason(maxRetries > 0
                                        ? String.format("经历 %d 次指数退避重试仍失败，触发跨通道 Failover 切换下一候选", maxRetries)
                                        : "当前未开启退避重试（maxRetries=0），直接触发跨通道 Failover 切换下一候选")
                                .nextProviderCode(next.getProviderName())
                                .nextTargetModel(next.getTargetModel())
                                .build());
                    } else {
                        failedCandidates++;
                        attempt.setFailoverDecision(TraceDetails.FailoverDecision.builder()
                                .action("ALL_FAILED")
                                .reason("重试耗尽且已无更多备用候选")
                                .build());
                        overallStatus = "ERROR";
                        terminalStage = candidates.size() == 1 ? "UPSTREAM" : "FAILOVER";
                        errorCode = candidates.size() == 1
                                ? code : resolveAllFailedCode(actionableFailures, failedCandidates);
                        errorMessage = errText;
                    }
                    traceDetails.addCandidateAttempt(attempt);
                }
                case "AUTH_ERROR_401", "BAD_REQUEST_400", "NOT_FOUND_404" -> {
                    int status = switch (fType) {
                        case "AUTH_ERROR_401" -> 401;
                        case "NOT_FOUND_404" -> 404;
                        default -> 400;
                    };
                    ErrorCode ec = switch (fType) {
                        case "AUTH_ERROR_401" -> ErrorCode.PROVIDER_AUTH_ERROR;
                        case "NOT_FOUND_404" -> ErrorCode.PROVIDER_RESOURCE_NOT_FOUND;
                        default -> ErrorCode.PROVIDER_BAD_REQUEST;
                    };
                    String errText = customOrDefault(fault, switch (fType) {
                        case "AUTH_ERROR_401" -> "【假设推演】上游返回 HTTP 401 认证失败";
                        case "NOT_FOUND_404" -> "【假设推演】上游返回 HTTP 404 模型/资源不存在";
                        default -> "【假设推演】上游返回 HTTP 400 参数错误";
                    });
                    String fastFailReason = switch (ec) {
                        case PROVIDER_AUTH_ERROR -> "上游认证失败（401/403）属于配置类错误，按策略快速失败，不重试且不触发 Failover";
                        case PROVIDER_RESOURCE_NOT_FOUND -> "上游资源不存在（404），按策略快速失败，不重试且不触发 Failover";
                        default -> "请求参数错误（400/422），按策略快速失败，不重试且不触发 Failover";
                    };
                    attempt.setStatus("FAILED");
                    attempt.setHttpStatus(status);
                    attempt.setErrorType(ec.wireCode());
                    attempt.setErrorMessage(errText);
                    attempt.setFailoverDecision(TraceDetails.FailoverDecision.builder()
                            .action("FAST_FAIL")
                            .reason(fastFailReason)
                            .build());
                    traceDetails.addCandidateAttempt(attempt);
                    overallStatus = "ERROR";
                    terminalStage = "UPSTREAM";
                    errorCode = ec.name();
                    errorMessage = errText;
                    finalProviderCode = c.getProviderName();
                    finalProviderType = c.getProviderType() != null ? c.getProviderType().name() : null;
                    finalTargetModel = c.getTargetModel();
                    terminated = true;
                }
                case "CONTEXT_LENGTH_EXCEEDED" -> {
                    String errText = customOrDefault(fault, "【假设推演】输入超出当前模型上下文长度上限（不计入熔断失败率）");
                    attempt.setStatus("FAILED");
                    attempt.setHttpStatus(400);
                    attempt.setErrorType(ErrorCode.CONTEXT_LENGTH_EXCEEDED.wireCode());
                    attempt.setErrorMessage(errText);
                    failedCandidates++;
                    actionableFailures.add(ErrorCode.CONTEXT_LENGTH_EXCEEDED);
                    if (next != null) {
                        failoversCount++;
                        attempt.setFailoverDecision(TraceDetails.FailoverDecision.builder()
                                .action("SWITCH_NEXT")
                                .reason("上下文超限允许跨通道 Failover 到更大上下文窗口的备用候选，且不触发熔断器计数")
                                .nextProviderCode(next.getProviderName())
                                .nextTargetModel(next.getTargetModel())
                                .build());
                    } else {
                        attempt.setFailoverDecision(TraceDetails.FailoverDecision.builder()
                                .action("ALL_FAILED")
                                .reason("上下文超限且已无更多备用候选，按真实 all-failed 逻辑决定最终错误码")
                                .build());
                        overallStatus = "ERROR";
                        terminalStage = "FAILOVER";
                        errorCode = candidates.size() == 1
                                ? ErrorCode.CONTEXT_LENGTH_EXCEEDED.name()
                                : resolveAllFailedCode(actionableFailures, failedCandidates);
                        errorMessage = errText;
                    }
                    traceDetails.addCandidateAttempt(attempt);
                }
                case "STREAM_MID_ERROR" -> {
                    String errText = customOrDefault(fault, "【假设推演】流式输出首个 Token 后上游连接中断");
                    attempt.setStatus("STREAMING");
                    attempt.setHttpStatus(502);
                    attempt.setErrorType("stream_interrupted");
                    attempt.setErrorMessage(errText);
                    attempt.setFailoverDecision(TraceDetails.FailoverDecision.builder()
                            .action("STREAM_ABORT")
                            .reason("流式响应已发出首个 Token，禁止重试与跨通道 Failover，防止向客户端输出重复或断裂内容")
                            .build());
                    traceDetails.addCandidateAttempt(attempt);
                    overallStatus = "ERROR";
                    terminalStage = "STREAMING";
                    errorCode = ErrorCode.PROVIDER_ERROR.name();
                    errorMessage = errText;
                    finalProviderCode = c.getProviderName();
                    finalProviderType = c.getProviderType() != null ? c.getProviderType().name() : null;
                    finalTargetModel = c.getTargetModel();
                    terminated = true;
                }
                default -> {
                    // 未识别的故障类型按正常处理
                    attempt.setStatus("SUCCESS");
                    attempt.setSimulated(false);
                    traceDetails.addCandidateAttempt(attempt);
                    overallStatus = "SUCCESS";
                    terminalStage = null;
                    errorCode = null;
                    errorMessage = null;
                    finalProviderCode = c.getProviderName();
                    finalProviderType = c.getProviderType() != null ? c.getProviderType().name() : null;
                    finalTargetModel = c.getTargetModel();
                    terminated = true;
                }
            }
        }

        traceDetails.setTotalAttempts(attemptsCount);
        traceDetails.setTotalFailovers(failoversCount);
        traceDetails.setTotalRetries(retriesCount);
        traceDetails.setCircuitOpenSkippedCount(circuitSkippedCount);

        return new ExecutionSimOutcome(overallStatus, terminalStage, errorCode, errorMessage,
                finalProviderCode, finalProviderType, finalTargetModel);
    }

    private RoutePreviewRsp.CandidateKeyPoolPreview buildKeyPoolPreview(int index, RouteResult routeResult) {
        List<ProviderKeyEntry> allKeys = routeResult.getProviderKeyEntries() != null
                ? routeResult.getProviderKeyEntries() : List.of();
        KeySelectionStrategy strategy = routeResult.getKeySelectionStrategy() != null
                ? routeResult.getKeySelectionStrategy() : KeySelectionStrategy.ROUND_ROBIN;
        ProviderKeyEntry initial = findKeyById(allKeys, routeResult.getProviderKeyId());
        List<ProviderKeyEntry> degradationOrder = providerKeySelector.buildDegradationOrder(allKeys, initial, strategy);
        boolean deterministicOrder = ProviderKeySelector.isDegradationOrderDeterministic(strategy);
        Map<Long, Integer> degOrderMap = new LinkedHashMap<>();
        if (deterministicOrder) {
            for (int i = 0; i < degradationOrder.size(); i++) {
                degOrderMap.put(degradationOrder.get(i).id(), i + 1);
            }
        }
        int totalWeight = allKeys.stream().mapToInt(ProviderKeyEntry::weight).sum();

        List<RoutePreviewRsp.KeyItem> items = allKeys.stream().map(k -> {
            boolean isInitial = initial != null && k.id() == initial.id();
            Double pct = strategy == KeySelectionStrategy.RANDOM && totalWeight > 0
                    ? Math.round(k.weight() * 1000.0 / totalWeight) / 10.0 : null;
            return RoutePreviewRsp.KeyItem.builder()
                    .id(k.id())
                    .masked(k.apiKeyPrefix())
                    .remark(k.remark())
                    .weight(k.weight())
                    .sortOrder(k.sortOrder())
                    .weightPercent(pct)
                    .initialSelected(isInitial)
                    .degradationOrder(degOrderMap.get(k.id()))
                    .build();
        }).toList();

        return RoutePreviewRsp.CandidateKeyPoolPreview.builder()
                .index(index)
                .providerCode(routeResult.getProviderName())
                .targetModel(routeResult.getTargetModel())
                .strategy(strategy.name())
                .selectionReason(routeResult.getKeySelectionReason())
                .totalKeys(allKeys.size())
                .initialKeyMasked(routeResult.getUsedApiKeyPrefix())
                .initialKeyRemark(routeResult.getUsedApiKeyRemark())
                .keys(items)
                .degradationOrderNote(isNoAuth(routeResult)
                        ? "该通道无需 API Key，请求不携带认证头，不涉及 Key 选择与降级"
                        : buildDegradationOrderNote(allKeys.size(), deterministicOrder, degradationOrder.size()))
                .build();
    }

    private boolean isNoAuth(RouteResult routeResult) {
        return ProviderConfigDO.AUTH_MODE_NONE.equals(routeResult.getProviderAuthMode());
    }

    private String buildDegradationOrderNote(int totalKeys, boolean deterministicOrder, int maxDegradations) {
        if (totalKeys <= 1) {
            return "该通道仅 1 个 Key，429 时无法内部降级，直接触发跨通道 Failover 或返回限流错误";
        }
        if (maxDegradations == 0) {
            return null;
        }
        if (deterministicOrder) {
            return String.format("429 时按 sortOrder 升序切换备用 Key（最多 %d 次），超出后触发跨通道 Failover", maxDegradations);
        }
        return String.format("加权随机策略：429 时在剩余 Key 中随机选择（最多 %d 次），不保证固定顺序", maxDegradations);
    }

    private TraceDetails.CandidateAttempt buildBaseAttempt(int index, RouteResult c,
                                                           TraceDetails.ProtocolTransformInfo transform) {
        TraceDetails.CandidateAttempt attempt = new TraceDetails.CandidateAttempt(index, c.getProviderName(), c.getTargetModel());
        attempt.setProviderType(c.getProviderType() != null ? c.getProviderType().name() : null);
        attempt.setSelectedKeyMasked(c.getUsedApiKeyPrefix());
        attempt.setSelectedKeyRemark(c.getUsedApiKeyRemark());
        attempt.setKeySelectionStrategy(c.getKeySelectionStrategy() != null ? c.getKeySelectionStrategy().name() : null);
        attempt.setKeySelectionReason(c.getKeySelectionReason());
        attempt.setProtocolTransform(transform);
        return attempt;
    }

    /**
     * 与 FailoverStrategy.buildAllFailedException 保持一致：
     * 所有候选失败且 actionable 失败码唯一（目前仅 CONTEXT_LENGTH_EXCEEDED）时透传该码，否则返回 PROVIDER_CIRCUIT_OPEN。
     */
    private String resolveAllFailedCode(List<ErrorCode> actionableFailures, int failedCandidates) {
        if (failedCandidates > 0
                && actionableFailures.size() == failedCandidates
                && actionableFailures.stream().distinct().count() == 1) {
            return actionableFailures.get(0).name();
        }
        return ErrorCode.PROVIDER_CIRCUIT_OPEN.name();
    }

    private RoutePreviewReq.FaultInjection findMatchingFault(List<RoutePreviewReq.FaultInjection> faults, RouteResult candidate) {
        if (faults == null || faults.isEmpty()) {
            return null;
        }
        // 优先匹配同时指定 providerCode + targetModel 的规则，其次匹配仅指定 providerCode 的规则
        RoutePreviewReq.FaultInjection providerOnly = null;
        for (RoutePreviewReq.FaultInjection f : faults) {
            if (!candidate.getProviderName().equals(f.getProviderCode())) {
                continue;
            }
            if (f.getTargetModel() != null && !f.getTargetModel().isBlank()) {
                if (f.getTargetModel().equals(candidate.getTargetModel())) {
                    return f;
                }
            } else if (providerOnly == null) {
                providerOnly = f;
            }
        }
        return providerOnly;
    }

    private List<RoutePreviewReq.FaultInjection> sanitizeFaults(List<RoutePreviewReq.FaultInjection> faults) {
        if (faults == null || faults.isEmpty()) {
            return List.of();
        }
        return faults.stream()
                .filter(f -> f != null
                        && f.getProviderCode() != null && !f.getProviderCode().isBlank()
                        && f.getFaultType() != null && !f.getFaultType().isBlank())
                .toList();
    }

    private ProviderKeyEntry findKeyById(List<ProviderKeyEntry> keys, Long id) {
        if (keys == null || keys.isEmpty()) return null;
        if (id != null) {
            for (ProviderKeyEntry k : keys) {
                if (k.id() == id) return k;
            }
        }
        return keys.get(0);
    }

    private String displayKey(ProviderKeyEntry entry) {
        if (entry.remark() != null && !entry.remark().isBlank()) {
            return entry.remark() + " (" + entry.apiKeyPrefix() + ")";
        }
        return entry.apiKeyPrefix();
    }

    private String customOrDefault(RoutePreviewReq.FaultInjection fault, String fallback) {
        return fault.getCustomMessage() != null && !fault.getCustomMessage().isBlank()
                ? fault.getCustomMessage() : fallback;
    }

    private String extractThinkingDepth(UnifiedRequest request) {
        if (request == null || request.getGenerationConfig() == null || request.getGenerationConfig().getReasoning() == null) {
            return null;
        }
        UnifiedReasoningConfig r = request.getGenerationConfig().getReasoning();
        if (r.getEffort() != null && !r.getEffort().isBlank()) {
            return r.getEffort();
        }
        if (r.getBudgetTokens() != null) {
            return String.valueOf(r.getBudgetTokens());
        }
        return null;
    }

    private RoutePreviewRsp buildResponse(String previewMode,
                                          RoutingConfigSnapshot snapshot,
                                          UnifiedRequest request,
                                          Boolean thinkingEnabled,
                                          String thinkingDepth,
                                          RoutePreviewRsp.ParsedRequestSummary parsedSummary,
                                          TraceDetails traceDetails,
                                          List<RoutePreviewRsp.CandidateKeyPoolPreview> keyPoolPreviews,
                                          int activeFaultCount,
                                          String overallStatus,
                                          String terminalStage,
                                          String errorCode,
                                          String errorMessage,
                                          String finalProviderCode,
                                          String finalProviderType,
                                          String finalTargetModel) {
        return RoutePreviewRsp.builder()
                .previewMode(previewMode)
                .snapshotLoaded(snapshot != null)
                .snapshotVersion(snapshot != null ? snapshot.getVersion() : null)
                .snapshotSource(snapshot != null ? snapshot.getSource() : null)
                .requestProtocol(request.getRequestProtocol())
                .requestedModel(request.getModel())
                .stream(Boolean.TRUE.equals(request.getStream()))
                .thinkingEnabled(thinkingEnabled)
                .thinkingDepth(thinkingDepth)
                .overallStatus(overallStatus)
                .terminalStage(terminalStage)
                .errorCode(errorCode)
                .errorMessage(errorMessage)
                .finalProviderCode(finalProviderCode)
                .finalProviderType(finalProviderType)
                .finalTargetModel(finalTargetModel)
                .parsedRequest(parsedSummary)
                .traceDetails(traceDetails)
                .keyPoolPreviews(keyPoolPreviews)
                .activeFaultCount(activeFaultCount)
                .build();
    }

    private record ApiKeyLoadResult(ApiKeyConfigDO config, ApiKeyDailyUsageDO dailyUsage) {}

    private record AdmissionCheckResult(
            boolean rejected,
            TraceDetails.AdmissionTrace trace,
            String terminalStage,
            String errorCode,
            String errorMessage
    ) {
        static AdmissionCheckResult passed(TraceDetails.AdmissionTrace trace) {
            return new AdmissionCheckResult(false, trace, null, null, null);
        }

        static AdmissionCheckResult rejected(TraceDetails.AdmissionTrace trace,
                                             String terminalStage, String errorCode, String errorMessage) {
            return new AdmissionCheckResult(true, trace, terminalStage, errorCode, errorMessage);
        }
    }

    private record ExecutionSimOutcome(
            String overallStatus,
            String terminalStage,
            String errorCode,
            String errorMessage,
            String finalProviderCode,
            String finalProviderType,
            String finalTargetModel
    ) {}
}
