package com.code.aigateway.admin.service;

import com.code.aigateway.admin.mapper.AutoRouteCandidateMapper;
import com.code.aigateway.admin.mapper.AutoRouteConfigMapper;
import com.code.aigateway.admin.mapper.ModelRedirectConfigMapper;
import com.code.aigateway.admin.mapper.ProviderApiKeyMapper;
import com.code.aigateway.admin.mapper.ProviderConfigMapper;
import com.code.aigateway.admin.mapper.SupportedModelMapper;
import com.code.aigateway.admin.mapper.GlobalConfigMapper;
import com.code.aigateway.admin.model.dataobject.AutoRouteCandidateDO;
import com.code.aigateway.admin.model.dataobject.AutoRouteConfigDO;
import com.code.aigateway.admin.model.dataobject.ModelRedirectConfigDO;
import com.code.aigateway.admin.model.dataobject.ProviderConfigDO;
import com.code.aigateway.admin.model.dataobject.ProviderApiKeyDO;
import com.code.aigateway.admin.model.dataobject.SupportedModelDO;
import com.code.aigateway.common.util.CustomHeaderUtils;
import com.code.aigateway.sdk.model.ProtocolType;
import com.code.aigateway.core.resilience.CircuitBreakerManager;
import com.code.aigateway.core.resilience.RuntimeMetricsTracker;
import com.code.aigateway.core.router.GlobPatternUtil;
import com.code.aigateway.core.router.MatchType;
import com.code.aigateway.core.router.RouteCandidate;
import com.code.aigateway.core.router.ProviderKeyEntry;
import com.code.aigateway.core.router.ProviderKeySelector;
import com.code.aigateway.core.router.KeySelectionStrategy;
import com.code.aigateway.core.router.RoutingConfigSnapshot;
import com.code.aigateway.core.runtime.RedisRoutingCacheService;
import com.code.aigateway.core.runtime.RoutingSnapshotHolder;
import com.code.aigateway.infra.crypto.ApiKeyEncryptor;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.code.aigateway.common.util.CustomHeaderUtils.parseHeadersJson;

/**
 * 运行时配置刷新服务
 *
 * <p>负责从数据库加载启用中的提供商配置与模型路由配置，
 * 聚合为运行时快照并原子替换到内存，同时尽力预热到 Redis。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RuntimeConfigRefreshService {

    /** 提供商配置数据访问层 */
    private final ProviderConfigMapper providerConfigMapper;

    /** 提供商 API Key 数据访问层 */
    private final ProviderApiKeyMapper providerApiKeyMapper;

    /** 模型重定向配置数据访问层 */
    private final ModelRedirectConfigMapper modelRedirectConfigMapper;

    /** Auto 智能路由配置数据访问层 */
    private final AutoRouteConfigMapper autoRouteConfigMapper;

    /** Auto 智能路由候选数据访问层 */
    private final AutoRouteCandidateMapper autoRouteCandidateMapper;

    /** 支持模型配置数据访问层 */
    private final SupportedModelMapper supportedModelMapper;

    /** 全局配置数据访问层 */
    private final GlobalConfigMapper globalConfigMapper;

    /** API Key 加解密组件，用于把密文转换为运行时明文 */
    private final ApiKeyEncryptor apiKeyEncryptor;

    /** Key 选择策略组件，刷新快照时清理过期的轮询计数器 */
    private final ProviderKeySelector providerKeySelector;

    /** 本地快照持有器，负责原子替换当前生效快照 */
    private final RoutingSnapshotHolder routingSnapshotHolder;

    /** Redis 路由缓存服务，负责快照远程预热和兜底 */
    private final RedisRoutingCacheService redisRoutingCacheService;

    /** JSON 序列化组件，用于将快照写入 Redis */
    private final ObjectMapper objectMapper;

    /** 熔断器管理器，用于在快照替换后清理已下线 Provider/模型的诊断状态 */
    private final CircuitBreakerManager circuitBreakerManager;

    /** 运行时动态评分追踪器（可选注入，兼容既有单测构造器） */
    @Autowired(required = false)
    private RuntimeMetricsTracker runtimeMetricsTracker;

    /**
     * 本地版本号生成器。
     *
     * <p>当前实现基于时间戳生成快照版本，
     * 该计数器用于极端情况下避免同毫秒内版本碰撞。</p>
     */
    private final AtomicLong versionSequence = new AtomicLong(0L);

    /** 串行化 DB 重载与 Redis 预热，避免并发刷新导致本地与远端版本乱序覆盖 */
    private final ReentrantLock reloadLock = new ReentrantLock();

    /**
     * 从数据库重新加载配置并刷新运行时快照。
     *
     * @param source 刷新来源，例如 startup、admin-manual、scheduled
     * @return true 表示刷新成功；false 表示刷新失败且已打脏标记
     */
    public boolean reloadFromDb(String source) {
        reloadLock.lock();
        try {
            // 1. 查询所有启用中的提供商配置，作为路由候选的基础数据。
            List<ProviderConfigDO> providerConfigs = providerConfigMapper.selectAllEnabled();

            // 2. 解密每个 provider 的 API Key，并构建 providerCode -> ProviderEntry 的只读视图。
            //    无可用 Key 的 Provider 会被跳过（buildProviderEntry 返回 null）
            Map<String, RoutingConfigSnapshot.ProviderEntry> providerMap = providerConfigs.stream()
                    .map(this::buildProviderEntry)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toMap(
                            RoutingConfigSnapshot.ProviderEntry::providerCode,
                            entry -> entry,
                            (left, right) -> left,
                            LinkedHashMap::new
                    ));

            // 3. 查询所有启用中的模型重定向配置。
            List<ModelRedirectConfigDO> redirectConfigs = modelRedirectConfigMapper.selectAllEnabled();

            // 4. 先过滤掉引用了不存在或不可用 provider 的规则，避免生成脏候选项。
            List<ModelRedirectConfigDO> validConfigs = redirectConfigs.stream()
                    .filter(Objects::nonNull)
                    .filter(config -> {
                        boolean exists = providerMap.containsKey(config.getProviderCode());
                        if (!exists) {
                            log.warn("[运行时配置刷新] 忽略无效路由规则，aliasName: {}，providerCode: {}",
                                    config.getAliasName(), config.getProviderCode());
                        }
                        return exists;
                    })
                    .toList();

            // 5. 加载全局自定义请求头（在构建路由候选前加载，以便合并到候选中）
            Map<String, String> globalCustomHeaders = loadGlobalCustomHeaders();

            // 6. 按匹配类型分组：EXACT 走 HashMap，GLOB/REGEX 走预编译模式列表
            Map<String, List<RouteCandidate>> aliasRouteMap = new LinkedHashMap<>();
            List<RoutingConfigSnapshot.PatternRoute> patternRoutes = new ArrayList<>();

            // 按匹配类型 + aliasName 分组
            Map<String, List<ModelRedirectConfigDO>> groupedByMatchAndAlias = validConfigs.stream()
                    .collect(Collectors.groupingBy(
                            config -> resolveGroupKey(config),
                            LinkedHashMap::new,
                            Collectors.toList()
                    ));

            for (Map.Entry<String, List<ModelRedirectConfigDO>> entry : groupedByMatchAndAlias.entrySet()) {
                List<ModelRedirectConfigDO> configs = entry.getValue();
                ModelRedirectConfigDO first = configs.get(0);
                String matchTypeStr = resolveMatchType(first);
                MatchType matchType = MatchType.valueOf(matchTypeStr);

                // 构建候选路由列表
                List<RouteCandidate> candidates = configs.stream()
                        .map(config -> buildRouteCandidate(config, providerMap.get(config.getProviderCode()), globalCustomHeaders))
                        .sorted(Comparator.comparing(
                                (RouteCandidate c) -> c.getProviderPriority() == null ? 0 : c.getProviderPriority(),
                                Comparator.reverseOrder()))
                        .toList();

                if (matchType == MatchType.EXACT) {
                    // EXACT 精确匹配：按 aliasName 存入 HashMap
                    aliasRouteMap.put(first.getAliasName(), candidates);
                } else {
                    // GLOB / REGEX：编译为正则字符串存入模式列表，Pattern 在运行时惰性编译
                    String regex = compileRegex(matchType, first.getAliasName());
                    if (regex != null) {
                        patternRoutes.add(new RoutingConfigSnapshot.PatternRoute(
                                matchType, regex, first.getAliasName(),
                                List.copyOf(candidates)));
                    }
                }
            }

            // 7. 对 patternRoutes 按特异性排序：同类型内按 originalPattern 长度降序，
            //    更具体的规则（如 gpt-4o*）优先于更宽泛的规则（如 gpt-*）。
            //    GLOB 整体排在 REGEX 前面，保证 matchPatternRoutes 遍历时 GLOB 优先短路。
            patternRoutes.sort(Comparator
                    .comparing((RoutingConfigSnapshot.PatternRoute pr) -> pr.matchType() == MatchType.GLOB ? 0 : 1)
                    .thenComparing(pr -> pr.originalPattern().length(), Comparator.reverseOrder()));

            Map<String, RoutingConfigSnapshot.AutoRouteEntry> autoRouteMap = buildAutoRouteMap(providerMap, globalCustomHeaders);

            // 8. 查询启用中的支持模型，构建 /v1/models 接口数据。
            List<RoutingConfigSnapshot.SupportedModelEntry> supportedModels = buildSupportedModels();

            // 9. 生成新的快照版本号，并构建不可变快照对象。
            long version = nextVersion();
            RoutingConfigSnapshot snapshot = new RoutingConfigSnapshot(
                    aliasRouteMap, patternRoutes, providerMap, globalCustomHeaders, autoRouteMap, supportedModels, version, source);

            // 10. 原子替换本地快照，保证热路径读取始终一致。
            routingSnapshotHolder.update(snapshot);
            // 清理已不在快照中的 Provider/模型残留的熔断诊断状态（仅内存，失败不影响刷新）
            try {
                circuitBreakerManager.retainDiagnostics(providerMap.keySet());
            } catch (Exception e) {
                log.warn("[运行时配置] 清理熔断诊断状态失败，忽略: {}", e.getMessage());
            }

            // 11. 将快照序列化后预热到 Redis，便于其他节点快速同步。
            String snapshotJson = objectMapper.writeValueAsString(snapshot);
            redisRoutingCacheService.warmupSnapshot(snapshotJson, version);
            redisRoutingCacheService.clearDirty();

            log.info("[运行时配置刷新] 刷新成功，来源: {}，版本: {}，provider数: {}，精确alias数: {}，模式规则数: {}，auto规则数: {}，支持模型数: {}，全局自定义头数: {}",
                    source, version, providerMap.size(), aliasRouteMap.size(), patternRoutes.size(), autoRouteMap.size(), supportedModels.size(), globalCustomHeaders.size());

            // 清理已删除 Provider 的轮询计数器与运行时指标，避免内存泄漏
            providerKeySelector.cleanupStaleCounters(providerMap.keySet());
            if (runtimeMetricsTracker != null) {
                runtimeMetricsTracker.cleanupStaleProviders(providerMap.keySet());
            }
            return true;
        } catch (Exception ex) {
            // 12. 任意环节异常都不能影响主流程，需要打脏标记并记录错误日志。
            log.error("[运行时配置刷新] 从数据库刷新运行时快照失败，来源: {}", source, ex);
            routingSnapshotHolder.setDirty(true);
            redisRoutingCacheService.markDirty();
            return false;
        } finally {
            reloadLock.unlock();
        }
    }

    /**
     * 将提供商数据库对象转换为运行时 ProviderEntry。
     * 无可用 Key 时返回 null，调用方应跳过该 Provider。
     */
    private RoutingConfigSnapshot.ProviderEntry buildProviderEntry(ProviderConfigDO providerConfig) {
        // 从子表查询该 Provider 所有启用的 Key，逐个解密构建运行时条目
        List<ProviderApiKeyDO> apiKeyDOs = providerApiKeyMapper.selectEnabledByProviderCode(providerConfig.getProviderCode());
        // 无需 Key 的 Provider 即使没有 Key 也参与路由（如本地 Ollama），已配置的 Key 不参与调用
        String authMode = ProviderConfigDO.normalizeAuthMode(providerConfig.getAuthMode());
        boolean noAuth = ProviderConfigDO.AUTH_MODE_NONE.equals(authMode);
        if (apiKeyDOs.isEmpty() && !noAuth) {
            log.warn("[运行时配置刷新] Provider {} 无可用 API Key，跳过", providerConfig.getProviderCode());
            return null;
        }
        if (noAuth && !apiKeyDOs.isEmpty()) {
            log.info("[运行时配置刷新] Provider {} 认证方式为无需 Key，忽略其 {} 个已配置 Key",
                    providerConfig.getProviderCode(), apiKeyDOs.size());
        }
        List<ProviderKeyEntry> apiKeys = noAuth ? List.of() : apiKeyDOs.stream()
                .map(keyDO -> {
                    String apiKey = apiKeyEncryptor.decrypt(keyDO.getApiKeyIv(), keyDO.getApiKeyCiphertext());
                    // 懒修复：检测 prefix 是否为 V22 迁移时基于密文生成的临时值。
                    // 临时格式：LEFT(base64_ciphertext, 8) + "****"，前缀部分含 Base64 特有字符。
                    // 合法格式：sk-abc1234**** 等，前缀仅含字母数字和连字符。
                    String prefix = keyDO.getApiKeyPrefix();
                    if (prefix != null && isMigratedTempPrefix(prefix)) {
                        String correctPrefix = apiKeyEncryptor.mask(apiKey);
                        if (!correctPrefix.equals(prefix)) {
                            try {
                                providerApiKeyMapper.updatePrefix(keyDO.getId(), correctPrefix);
                                log.info("[懒修复] Provider {} Key id={} prefix 修正为 {}", providerConfig.getProviderCode(), keyDO.getId(), correctPrefix);
                                prefix = correctPrefix;
                            } catch (Exception ex) {
                                log.warn("[懒修复] Provider {} Key id={} prefix 回写失败，使用已有值", providerConfig.getProviderCode(), keyDO.getId());
                            }
                        }
                    }
                    return new ProviderKeyEntry(
                            keyDO.getId(),
                            apiKey,
                            prefix,
                            keyDO.getRemark(),
                            keyDO.getWeight() == null ? 100 : keyDO.getWeight(),
                            keyDO.getSortOrder() == null ? 0 : keyDO.getSortOrder()
                    );
                })
                .toList();

        KeySelectionStrategy strategy = KeySelectionStrategy.from(providerConfig.getKeySelectionStrategy());

        return new RoutingConfigSnapshot.ProviderEntry(
                providerConfig.getProviderType(),
                providerConfig.getProviderCode(),
                Boolean.TRUE.equals(providerConfig.getEnabled()),
                providerConfig.getBaseUrl(),
                apiKeys,
                strategy,
                providerConfig.getTimeoutSeconds() == null ? 60 : providerConfig.getTimeoutSeconds(),
                providerConfig.getPriority() == null ? 0 : providerConfig.getPriority(),
                parseProtocols(providerConfig.getSupportedProtocols()),
                parseHeadersJson(providerConfig.getCustomHeaders()),
                ProviderConfigDO.normalizeThinkingCompatMode(providerConfig.getThinkingCompatMode()),
                authMode
        );
    }

    /**
     * 检测 prefix 是否为 V22 迁移时基于密文生成的临时值。
     * 临时格式：前缀的 **** 之前部分包含 Base64 特有字符（+、/、=），
     * 合法的 API Key 前缀仅包含字母、数字和连字符。
     */
    private boolean isMigratedTempPrefix(String prefix) {
        int maskIdx = prefix.indexOf("****");
        if (maskIdx <= 0) {
            return false;
        }
        String beforeMask = prefix.substring(0, maskIdx);
        for (int i = 0; i < beforeMask.length(); i++) {
            char c = beforeMask.charAt(i);
            if (c == '+' || c == '/' || c == '=') {
                return true;
            }
        }
        return false;
    }

    /**
     * 将模型重定向规则与提供商运行时配置聚合为一个候选路由项。
     */
    private RouteCandidate buildRouteCandidate(ModelRedirectConfigDO redirectConfig,
                                               RoutingConfigSnapshot.ProviderEntry providerEntry,
                                               Map<String, String> globalCustomHeaders) {
        // 合并全局和提供商级别的自定义请求头（提供商级别覆盖全局同名头）
        Map<String, String> mergedHeaders = CustomHeaderUtils.mergeCustomHeaders(globalCustomHeaders, providerEntry.customHeaders(), "运行时配置刷新");

        return RouteCandidate.builder()
                .providerType(providerEntry.providerType())
                .providerCode(providerEntry.providerCode())
                .targetModel(redirectConfig.getTargetModel())
                .providerBaseUrl(providerEntry.baseUrl())
                .providerApiKey(null)  // Key 由路由层 KeySelector 选择后填入
                .providerTimeoutSeconds(providerEntry.timeoutSeconds())
                .providerPriority(providerEntry.priority())
                .supportedProtocols(providerEntry.supportedProtocols())
                .customHeaders(mergedHeaders)
                .thinkingCompatMode(providerEntry.thinkingCompatMode())
                .build();
    }

    /**
     * 将 Auto 智能路由配置聚合为运行时快照条目。
     */
    private Map<String, RoutingConfigSnapshot.AutoRouteEntry> buildAutoRouteMap(
            Map<String, RoutingConfigSnapshot.ProviderEntry> providerMap,
            Map<String, String> globalCustomHeaders) {
        List<AutoRouteConfigDO> autoConfigs = autoRouteConfigMapper.selectAllEnabled();
        if (autoConfigs.isEmpty()) {
            return Map.of();
        }

        List<AutoRouteCandidateDO> candidates = autoRouteCandidateMapper.selectAllEnabled();
        Map<Long, List<AutoRouteCandidateDO>> candidatesByConfigId = candidates.stream()
                .filter(Objects::nonNull)
                .collect(Collectors.groupingBy(
                        AutoRouteCandidateDO::getConfigId,
                        LinkedHashMap::new,
                        Collectors.toList()
                ));

        Map<String, RoutingConfigSnapshot.AutoRouteEntry> autoRouteMap = new LinkedHashMap<>();
        for (AutoRouteConfigDO config : autoConfigs) {
            List<RouteCandidate> routeCandidates = candidatesByConfigId
                    .getOrDefault(config.getId(), List.of())
                    .stream()
                    .map(candidate -> buildAutoRouteCandidate(candidate, providerMap.get(candidate.getProviderCode()), globalCustomHeaders))
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparing(
                            (RouteCandidate c) -> c.getProviderPriority() == null ? 0 : c.getProviderPriority(),
                            Comparator.reverseOrder()))
                    .toList();

            if (routeCandidates.isEmpty()) {
                log.warn("[运行时配置刷新] Auto 路由无可用候选，routeKey: {}", config.getRouteKey());
                continue;
            }
            autoRouteMap.put(config.getRouteKey(), new RoutingConfigSnapshot.AutoRouteEntry(
                    config.getRouteKey(), config.getSelectionStrategy(), routeCandidates));
        }
        return autoRouteMap;
    }

    /**
     * 将 Auto 候选与 Provider 运行时配置聚合为路由候选项。
     *
     * <p>注意：Auto 候选的 providerPriority 字段来自候选自身的 priority 配置
     * （而非 Provider 的优先级），以便在评分排序时使用候选级别的优先级权重。</p>
     */
    private RouteCandidate buildAutoRouteCandidate(AutoRouteCandidateDO candidate,
                                                   RoutingConfigSnapshot.ProviderEntry providerEntry,
                                                   Map<String, String> globalCustomHeaders) {
        if (providerEntry == null) {
            log.warn("[运行时配置刷新] 忽略无效 Auto 候选，configId: {}，providerCode: {}，targetModel: {}",
                    candidate.getConfigId(), candidate.getProviderCode(), candidate.getTargetModel());
            return null;
        }
        // 合并全局和提供商级别的自定义请求头（提供商级别覆盖全局同名头）
        Map<String, String> mergedHeaders = CustomHeaderUtils.mergeCustomHeaders(globalCustomHeaders, providerEntry.customHeaders(), "运行时配置刷新");
        return RouteCandidate.builder()
                .providerType(providerEntry.providerType())
                .providerCode(providerEntry.providerCode())
                .targetModel(candidate.getTargetModel())
                .providerBaseUrl(providerEntry.baseUrl())
                .providerApiKey(null)  // Key 由路由层 KeySelector 选择后填入
                .providerTimeoutSeconds(providerEntry.timeoutSeconds())
                .providerPriority(candidate.getPriority() == null ? 0 : candidate.getPriority())
                .supportedProtocols(providerEntry.supportedProtocols())
                .customHeaders(mergedHeaders)
                .thinkingCompatMode(providerEntry.thinkingCompatMode())
                .supportsVision(candidate.getSupportsVision())
                .supportsTools(candidate.getSupportsTools())
                .supportsToolChoiceRequired(candidate.getSupportsToolChoiceRequired())
                .supportsReasoning(candidate.getSupportsReasoning())
                .supportsJson(candidate.getSupportsJson())
                .supportsStream(candidate.getSupportsStream())
                .maxInputTokens(candidate.getMaxInputTokens())
                .maxOutputTokens(candidate.getMaxOutputTokens())
                .qualityScore(candidate.getQualityScore())
                .latencyScore(candidate.getLatencyScore())
                .costScore(candidate.getCostScore())
                .toolScore(candidate.getToolScore())
                .visionScore(candidate.getVisionScore())
                .reasoningScore(candidate.getReasoningScore())
                .reliabilityScore(candidate.getReliabilityScore())
                .scoreBias(candidate.getScoreBias())
                .weight(candidate.getWeight())
                .build();
    }

    /**
     * 生成快照版本号。
     *
     * <p>优先使用当前时间毫秒值；
     * 若同毫秒内存在并发调用，则追加单调递增序列保证版本单调递增。</p>
     */
    private long nextVersion() {
        long now = System.currentTimeMillis();
        // updateAndGet 保证返回值 >= now：若 previous < now 则取 now，否则 previous + 1 >= now
        return versionSequence.updateAndGet(previous -> previous >= now ? previous + 1 : now);
    }

    /**
     * 解析逗号分隔的协议字符串为列表。
     * <p>null 或空白 → 空列表（语义为支持所有协议）</p>
     */
    private List<String> parseProtocols(String commaSeparated) {
        return ProtocolType.parseCommaSeparated(commaSeparated);
    }

    /**
     * 解析匹配类型，兼容 matchType 为 null 或空白的存量数据（默认 EXACT）。
     */
    private String resolveMatchType(ModelRedirectConfigDO config) {
        String mt = config.getMatchType();
        return (mt != null && !mt.isBlank()) ? mt : "EXACT";
    }

    /**
     * 按匹配类型 + aliasName 组合分组键，确保不同匹配类型同名规则独立分组。
     */
    private String resolveGroupKey(ModelRedirectConfigDO config) {
        return resolveMatchType(config) + ":" + config.getAliasName();
    }

    /**
     * 根据匹配类型生成正则表达式字符串，并校验语法合法性。
     *
     * <p>GLOB 模式通过 {@link GlobPatternUtil#globToRegex} 转换，REGEX 直接返回原始表达式。</p>
     * <p>编译失败时打印警告日志并返回 null（该规则将被跳过）。</p>
     */
    private String compileRegex(MatchType matchType, String aliasName) {
        try {
            String regex = (matchType == MatchType.GLOB)
                    ? GlobPatternUtil.globToRegex(aliasName)
                    : aliasName;
            // 预编译一次验证语法合法性
            Pattern.compile(regex);
            return regex;
        } catch (Exception ex) {
            log.warn("[运行时配置刷新] 编译模式失败，matchType: {}，aliasName: {}",
                    matchType, aliasName, ex);
            return null;
        }
    }

    /**
     * 从数据库加载启用中的支持模型，构建 /v1/models 接口运行时数据。
     */
    private List<RoutingConfigSnapshot.SupportedModelEntry> buildSupportedModels() {
        List<SupportedModelDO> models = supportedModelMapper.selectAllEnabled();
        return models.stream()
                .map(model -> new RoutingConfigSnapshot.SupportedModelEntry(
                        model.getModelId(),
                        model.getDisplayName(),
                        model.getOwnedBy(),
                        model.getCreateTime() != null
                                ? model.getCreateTime().toEpochSecond(ZoneOffset.UTC)
                                : 0L
                ))
                .toList();
    }

    /**
     * 从全局配置表加载自定义请求头。
     */
    private Map<String, String> loadGlobalCustomHeaders() {
        try {
            com.code.aigateway.admin.model.dataobject.GlobalConfigDO record =
                    globalConfigMapper.selectByConfigKey("custom_headers");
            if (record == null) {
                return Map.of();
            }
            return parseHeadersJson(record.getConfigValue());
        } catch (Exception e) {
            log.warn("[运行时配置刷新] 加载全局自定义请求头失败: {}", e.getMessage());
            return Map.of();
        }
    }
}
