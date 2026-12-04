package com.code.aigateway.admin.service;

import com.code.aigateway.admin.mapper.AutoRouteCandidateMapper;
import com.code.aigateway.admin.mapper.ModelRedirectConfigMapper;
import com.code.aigateway.admin.mapper.ProviderApiKeyMapper;
import com.code.aigateway.admin.mapper.ProviderConfigMapper;
import com.code.aigateway.admin.model.dataobject.ProviderApiKeyDO;
import com.code.aigateway.admin.model.dataobject.ProviderConfigDO;
import com.code.aigateway.admin.model.dto.ProviderApiKeyCountDTO;
import com.code.aigateway.admin.model.req.ProviderApiKeyAddReq;
import com.code.aigateway.admin.model.req.ProviderApiKeyItemReq;
import com.code.aigateway.admin.model.req.ProviderConfigAddReq;
import com.code.aigateway.admin.model.req.ProviderConfigQueryReq;
import com.code.aigateway.admin.model.req.ProviderConfigUpdateReq;
import com.code.aigateway.admin.model.rsp.ProviderConfigRsp;
import com.code.aigateway.common.exception.BizException;
import com.code.aigateway.common.result.PageResult;
import com.code.aigateway.common.util.CustomHeaderUtils;
import com.code.aigateway.infra.crypto.ApiKeyEncryptor;
import com.code.aigateway.sdk.model.ProtocolType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 提供商配置管理服务实现
 *
 * <p>封装提供商 CRUD 操作，负责 API Key 加密存储与脱敏展示，
 * 并在写入成功后触发运行时配置刷新。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProviderConfigServiceImpl implements IProviderConfigService {

    private final ProviderConfigMapper providerConfigMapper;
    private final ModelRedirectConfigMapper modelRedirectConfigMapper;
    private final ProviderApiKeyMapper providerApiKeyMapper;
    private final AutoRouteCandidateMapper autoRouteCandidateMapper;
    private final RuntimeConfigRefreshService runtimeConfigRefreshService;
    private final TransactionTemplate transactionTemplate;
    private final ApiKeyEncryptor apiKeyEncryptor;

    @Override
    public Long add(ProviderConfigAddReq req) {
        // 校验业务编码唯一性
        if (providerConfigMapper.existsByProviderCode(req.getProviderCode()) > 0) {
            throw new BizException("CONFIG_CONFLICT", "提供商编码已存在: " + req.getProviderCode());
        }

        ProviderConfigDO record = buildInsertRecord(req);
        // 无需 Key 的 Provider 不携带认证头，随创建提交的 Key 不会生效
        if (record.isNoAuth() && req.getApiKeys() != null && !req.getApiKeys().isEmpty()) {
            throw new BizException("BAD_REQUEST", "认证方式为「无需 Key」的提供商不能同时添加 API Key");
        }
        record.setVersionNo(0L);

        transactionTemplate.executeWithoutResult(status -> {
            int rows = providerConfigMapper.insert(record);
            if (rows <= 0) {
                throw new BizException("DB_ERROR", "新增提供商配置失败");
            }

            // 新增时一并插入 API Key（在同一事务内保证原子性）
            if (req.getApiKeys() != null && !req.getApiKeys().isEmpty()) {
                for (ProviderApiKeyAddReq keyReq : req.getApiKeys()) {
                    insertApiKey(req.getProviderCode(), keyReq);
                }
            }

            log.info("[提供商配置] 新增成功，id: {}，providerCode: {}", record.getId(), req.getProviderCode());
        });

        // 数据库写入成功后必须刷新运行时配置
        ensureRuntimeConfigReloaded("admin-add-provider");

        // 提醒用户尽快添加 Key，否则路由无可用 Key 将跳过该 Provider（无需 Key 的 Provider 不适用）
        if (!record.isNoAuth() && providerApiKeyMapper.countEnabledByProviderCode(req.getProviderCode()) == 0) {
            log.warn("[提供商配置] Provider {} 创建成功但尚未添加 API Key，路由将跳过该 Provider，请尽快添加",
                    req.getProviderCode());
        }

        return record.getId();
    }

    @Override
    public void update(ProviderConfigUpdateReq req) {
        // 先查出当前记录
        ProviderConfigDO existing = providerConfigMapper.selectById(req.getId());
        if (existing == null) {
            throw new BizException("CONFIG_NOT_FOUND", "提供商配置不存在，id: " + req.getId());
        }

        ProviderConfigDO record = buildUpdateRecord(req, existing);

        // 编码变更时检查目标编码是否已被占用
        if (!existing.getProviderCode().equals(req.getProviderCode())) {
            if (providerConfigMapper.existsByProviderCode(req.getProviderCode()) > 0) {
                throw new BizException("CONFIG_CONFLICT", "提供商编码已存在: " + req.getProviderCode());
            }
            validateNoEnabledAutoRouteCandidateReference(existing.getProviderCode());
        }
        if (Boolean.TRUE.equals(existing.getEnabled()) && !Boolean.TRUE.equals(req.getEnabled())) {
            validateNoEnabledAutoRouteCandidateReference(existing.getProviderCode());
        }

        transactionTemplate.executeWithoutResult(status -> {
            int rows = providerConfigMapper.updateById(record);
            if (rows <= 0) {
                throw new BizException("CONFIG_CONCURRENT_MODIFIED",
                        "数据已被其他请求修改，请刷新后重试，id: " + req.getId());
            }
            // Key 与提供商在同一事务内保存：认证方式从「无需 Key」切回 API Key 后，可在本次保存中一并加 Key
            syncApiKeysOnUpdate(req.getApiKeys(), record, existing.getProviderCode());
            log.info("[提供商配置] 更新成功，id: {}，providerCode: {}", req.getId(), req.getProviderCode());
        });

        ensureRuntimeConfigReloaded("admin-update-provider");
    }

    @Override
    public ProviderDeleteResult delete(Long id, boolean cascadeRoutes) {
        ProviderConfigDO existing = providerConfigMapper.selectById(id);
        if (existing == null) {
            throw new BizException("CONFIG_NOT_FOUND", "提供商配置不存在，id: " + id);
        }
        String providerCode = existing.getProviderCode();

        if (!cascadeRoutes) {
            // 未选择级联时保留原有保护：存在引用则拒绝删除
            int redirectCount = providerConfigMapper.existsEnabledRedirectByProviderCode(providerCode);
            if (redirectCount > 0) {
                throw new BizException("CONFIG_CONFLICT",
                        "当前提供商仍被 " + redirectCount + " 条启用中的重定向规则引用，请先停用或删除关联规则，或选择级联删除");
            }
            validateNoEnabledAutoRouteCandidateReference(providerCode);
        }

        // 物理删除：提供商、其全部 API Key，以及（级联时）引用它的路由规则与 Auto 路由候选，在同一事务内完成
        int[] deleted = new int[3];
        transactionTemplate.executeWithoutResult(status -> {
            int providers = providerConfigMapper.hardDeleteById(id);
            if (providers <= 0) {
                throw new BizException("DB_ERROR", "删除提供商配置失败，id: " + id);
            }
            deleted[0] = providerApiKeyMapper.deleteByProviderCode(providerCode);
            if (cascadeRoutes) {
                deleted[1] = modelRedirectConfigMapper.deleteByProviderCode(providerCode);
                deleted[2] = autoRouteCandidateMapper.deleteByProviderCode(providerCode);
            }
            log.info("[提供商配置] 物理删除成功，id: {}，providerCode: {}，级联路由: {}，apiKeys: {}，redirectRules: {}，autoRouteCandidates: {}",
                    id, providerCode, cascadeRoutes, deleted[0], deleted[1], deleted[2]);
        });

        ProviderDeleteResult result = new ProviderDeleteResult(providerCode, deleted[0], deleted[1], deleted[2]);

        // 删除成功后必须刷新运行时快照，避免已删除配置继续参与路由。
        ensureRuntimeConfigReloaded("admin-delete-provider");
        return result;
    }

    @Override
    public void toggle(Long id, Long versionNo) {
        // 先查询当前记录，获取当前启用状态
        ProviderConfigDO existing = providerConfigMapper.selectById(id);
        if (existing == null) {
            throw new BizException("CONFIG_NOT_FOUND", "提供商配置不存在，id: " + id);
        }

        // 构建仅更新 enabled 字段的记录，使用乐观锁保证并发安全
        ProviderConfigDO record = new ProviderConfigDO();
        record.setId(id);
        record.setVersionNo(versionNo);
        record.setEnabled(!existing.getEnabled());
        record.setUpdater("");
        record.setUpdateTime(LocalDateTime.now());

        if (Boolean.TRUE.equals(existing.getEnabled())) {
            validateNoEnabledAutoRouteCandidateReference(existing.getProviderCode());
        }

        int rows = providerConfigMapper.updateEnabled(record);
        if (rows <= 0) {
            throw new BizException("CONFIG_CONCURRENT_MODIFIED",
                    "数据已被其他请求修改，请刷新后重试，id: " + id);
        }
        log.info("[提供商配置] 状态切换成功，id: {}，enabled: {} -> {}",
                id, existing.getEnabled(), !existing.getEnabled());

        // 状态变更后必须刷新运行时快照，使变更立即生效
        ensureRuntimeConfigReloaded("admin-toggle-provider");
    }

    @Override
    public ProviderConfigRsp getById(Long id) {
        ProviderConfigDO record = providerConfigMapper.selectById(id);
        if (record == null) {
            throw new BizException("CONFIG_NOT_FOUND", "提供商配置不存在，id: " + id);
        }
        return toRsp(record);
    }

    @Override
    public PageResult<ProviderConfigRsp> list(ProviderConfigQueryReq req) {
        int offset = (req.getPage() - 1) * req.getPageSize();
        List<ProviderConfigDO> records = providerConfigMapper.selectList(
                req.getProviderCode(), req.getProviderType(), req.getEnabled(), offset, req.getPageSize());
        long total = providerConfigMapper.countList(
                req.getProviderCode(), req.getProviderType(), req.getEnabled());

        // 批量查询 Key 数量，避免 N+1
        Map<String, Integer> keyCountMap = batchCountEnabledKeys(records);

        List<ProviderConfigRsp> rspList = records.stream()
                .map(record -> toRsp(record, keyCountMap.getOrDefault(record.getProviderCode(), 0)))
                .toList();
        return PageResult.of(rspList, total, req.getPage(), req.getPageSize());
    }

    @Override
    public void batchUpdatePriority(List<ProviderPriorityItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }

        LocalDateTime now = LocalDateTime.now();
        transactionTemplate.executeWithoutResult(status -> {
            for (ProviderPriorityItem item : items) {
                ProviderConfigDO record = new ProviderConfigDO();
                record.setId(item.id());
                record.setVersionNo(item.versionNo());
                record.setPriority(item.priority());
                record.setUpdater("");
                record.setUpdateTime(now);

                int rows = providerConfigMapper.updatePriority(record);
                if (rows <= 0) {
                    throw new BizException("CONFIG_CONCURRENT_MODIFIED",
                            "数据已被其他请求修改，请刷新后重试，id: " + item.id());
                }
            }
            log.info("[提供商配置] 批量更新优先级成功，共 {} 条", items.size());
        });

        ensureRuntimeConfigReloaded("admin-batch-update-priority");
    }

    // ==================== 内部方法 ====================

    /**
     * 校验运行时配置是否刷新成功。
     *
     * <p>数据库写入成功但运行时快照刷新失败时，
     * 需要显式返回错误，提醒调用方当前配置尚未真正生效。</p>
     */
    private void ensureRuntimeConfigReloaded(String source) {
        if (runtimeConfigRefreshService.reloadFromDb(source)) {
            return;
        }
        throw new BizException("CONFIG_REFRESH_FAILED", "运行时配置刷新失败，请稍后重试");
    }

    private void validateNoEnabledAutoRouteCandidateReference(String providerCode) {
        int autoCandidateCount = autoRouteCandidateMapper.existsEnabledByProviderCode(providerCode);
        if (autoCandidateCount <= 0) {
            return;
        }
        throw new BizException("CONFIG_CONFLICT",
                "当前提供商仍被 " + autoCandidateCount + " 条启用中的 Auto 路由候选引用，请先停用或删除关联候选");
    }

    /** display_name 已不再是独立输入项：未提供时与 provider_code 保持一致（兼容旧客户端） */
    private static String displayNameOrCode(String displayName, String providerCode) {
        return displayName == null || displayName.isBlank() ? providerCode : displayName.trim();
    }

    private ProviderConfigDO buildInsertRecord(ProviderConfigAddReq req) {
        ProviderConfigDO record = new ProviderConfigDO();
        record.setProviderCode(req.getProviderCode());
        record.setProviderType(req.getProviderType());
        record.setDisplayName(displayNameOrCode(req.getDisplayName(), req.getProviderCode()));
        record.setEnabled(req.getEnabled());
        record.setBaseUrl(req.getBaseUrl());
        record.setKeySelectionStrategy(req.getKeySelectionStrategy() != null ? req.getKeySelectionStrategy() : "ROUND_ROBIN");
        record.setAuthMode(ProviderConfigDO.normalizeAuthMode(req.getAuthMode()));
        record.setTimeoutSeconds(req.getTimeoutSeconds());
        record.setPriority(req.getPriority());
        record.setSupportedProtocols(toCommaSeparated(req.getSupportedProtocols()));
        record.setCustomHeaders(serializeCustomHeaders(req.getCustomHeaders()));
        record.setThinkingCompatMode(ProviderConfigDO.normalizeThinkingCompatMode(req.getThinkingCompatMode()));
        record.setDeleted(false);
        record.setCreateTime(LocalDateTime.now());
        record.setUpdateTime(LocalDateTime.now());
        return record;
    }

    private ProviderConfigDO buildUpdateRecord(ProviderConfigUpdateReq req, ProviderConfigDO existing) {
        ProviderConfigDO record = new ProviderConfigDO();
        record.setId(req.getId());
        record.setVersionNo(req.getVersionNo());
        record.setProviderCode(req.getProviderCode());
        record.setProviderType(req.getProviderType());
        record.setDisplayName(displayNameOrCode(req.getDisplayName(), req.getProviderCode()));
        record.setEnabled(req.getEnabled());
        record.setBaseUrl(req.getBaseUrl());
        // keySelectionStrategy 为 null 时沿用已有值，避免覆盖
        record.setKeySelectionStrategy(req.getKeySelectionStrategy() != null
                ? req.getKeySelectionStrategy() : existing.getKeySelectionStrategy());
        // authMode 为 null 时沿用已有值，避免覆盖
        record.setAuthMode(ProviderConfigDO.normalizeAuthMode(
                req.getAuthMode() != null ? req.getAuthMode() : existing.getAuthMode()));
        record.setTimeoutSeconds(req.getTimeoutSeconds());
        record.setPriority(req.getPriority());
        record.setSupportedProtocols(toCommaSeparated(req.getSupportedProtocols()));
        record.setCustomHeaders(serializeCustomHeaders(req.getCustomHeaders()));
        // thinkingCompatMode 为 null 时沿用已有值，避免覆盖
        record.setThinkingCompatMode(ProviderConfigDO.normalizeThinkingCompatMode(
                req.getThinkingCompatMode() != null ? req.getThinkingCompatMode() : existing.getThinkingCompatMode()));
        record.setUpdateTime(LocalDateTime.now());
        return record;
    }

    /**
     * 将数据库记录转换为响应对象（单条查询场景）。
     */
    private ProviderConfigRsp toRsp(ProviderConfigDO record) {
        int count = providerApiKeyMapper.countEnabledByProviderCode(record.getProviderCode());
        return toRsp(record, count);
    }

    /**
     * 将数据库记录转换为响应对象，使用预查询的 Key 计数。
     */
    private ProviderConfigRsp toRsp(ProviderConfigDO record, int apiKeyCount) {
        ProviderConfigRsp rsp = new ProviderConfigRsp();
        rsp.setId(record.getId());
        rsp.setProviderCode(record.getProviderCode());
        rsp.setProviderType(record.getProviderType());
        rsp.setDisplayName(record.getDisplayName());
        rsp.setEnabled(record.getEnabled());
        rsp.setBaseUrl(record.getBaseUrl());
        rsp.setKeySelectionStrategy(record.getKeySelectionStrategy());
        rsp.setAuthMode(ProviderConfigDO.normalizeAuthMode(record.getAuthMode()));
        rsp.setTimeoutSeconds(record.getTimeoutSeconds());
        rsp.setPriority(record.getPriority());
        rsp.setSupportedProtocols(toProtocolList(record.getSupportedProtocols()));
        rsp.setCustomHeaders(deserializeCustomHeaders(record.getCustomHeaders()));
        rsp.setThinkingCompatMode(record.getThinkingCompatMode());
        rsp.setVersionNo(record.getVersionNo());
        rsp.setCreateTime(record.getCreateTime());
        rsp.setUpdateTime(record.getUpdateTime());
        rsp.setApiKeyCount(apiKeyCount);
        return rsp;
    }

    /**
     * 批量查询 Provider 列表中每个 Provider 启用的 Key 数量
     */
    private Map<String, Integer> batchCountEnabledKeys(List<ProviderConfigDO> records) {
        if (records == null || records.isEmpty()) {
            return Collections.emptyMap();
        }
        List<String> providerCodes = records.stream()
                .map(ProviderConfigDO::getProviderCode)
                .toList();
        return providerApiKeyMapper.countEnabledGroupedByProviderCodes(providerCodes)
                .stream()
                .collect(Collectors.toMap(
                        ProviderApiKeyCountDTO::getProviderCode,
                        ProviderApiKeyCountDTO::getCnt
                ));
    }

    /**
     * 将协议列表转换为逗号分隔字符串，同时校验每个协议值是否合法。
     * <p>空列表或 null → null（表示支持所有协议）</p>
     *
     * @throws BizException 如果包含非法的协议名称
     */
    private String toCommaSeparated(List<String> protocols) {
        if (protocols == null || protocols.isEmpty()) {
            return null;
        }
        // 校验协议值是否为 ProtocolType 枚举成员
        List<String> invalid = protocols.stream()
                .filter(p -> !ProtocolType.isValid(p))
                .toList();
        if (!invalid.isEmpty()) {
            String validNames = Arrays.stream(ProtocolType.values())
                    .map(Enum::name)
                    .collect(Collectors.joining(", "));
            throw new BizException("INVALID_PROTOCOL",
                    "不支持的协议类型: " + invalid + "，合法值: " + validNames);
        }
        return String.join(",", protocols);
    }

    /**
     * 将逗号分隔的协议字符串转换为列表。
     * <p>null 或空串 → 空列表（表示支持所有协议）</p>
     */
    private List<String> toProtocolList(String commaSeparated) {
        return ProtocolType.parseCommaSeparated(commaSeparated);
    }

    /**
     * 将自定义请求头 Map 序列化为 JSON 字符串（存储到数据库）。
     * <p>写入前先校验不包含受保护头且值无 CRLF。</p>
     */
    private String serializeCustomHeaders(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        CustomHeaderUtils.validateCustomHeaders(headers);
        return CustomHeaderUtils.serializeHeadersToJson(headers);
    }

    /**
     * 将 JSON 字符串反序列化为自定义请求头 Map（从数据库读取）。
     * <p>空或解析失败时返回空 Map，与 GlobalConfigService 保持一致。</p>
     */
    private Map<String, String> deserializeCustomHeaders(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        return CustomHeaderUtils.parseHeadersJson(json);
    }

    /**
     * 随提供商更新全量同步 API Key（在 Provider 更新事务内调用，任一步失败整体回滚）。
     *
     * <p>{@code items} 为 null 时不改动 Key；非 null 表示该提供商 Key 的期望全量状态：</p>
     * <ul>
     *   <li>带 id：更新备注/启用/权重/排序，乐观锁失败抛 CONFIG_CONCURRENT_MODIFIED</li>
     *   <li>不带 id：新增，目标认证方式为「无需 Key」时拒绝</li>
     *   <li>库中存在但未出现在列表中的 Key：物理删除</li>
     * </ul>
     * 与 ProviderApiKeyServiceImpl 的单 Key 接口保持相同保护：API Key 模式下不能把启用 Key 清空。
     */
    private void syncApiKeysOnUpdate(List<ProviderApiKeyItemReq> items, ProviderConfigDO record, String existingCode) {
        if (items == null) {
            return;
        }

        List<ProviderApiKeyDO> existingKeys = providerApiKeyMapper.selectByProviderCode(existingCode);
        Map<Long, ProviderApiKeyDO> existingById = existingKeys.stream()
                .collect(Collectors.toMap(ProviderApiKeyDO::getId, k -> k));
        Set<Long> retainedIds = new HashSet<>();
        LocalDateTime now = LocalDateTime.now();
        int enabledAfter = 0;

        for (ProviderApiKeyItemReq item : items) {
            if (!item.isNew()) {
                ProviderApiKeyDO current = existingById.get(item.getId());
                if (current == null) {
                    throw new BizException("BAD_REQUEST", "API Key 不存在或已被删除，请刷新后重试，id: " + item.getId());
                }
                ProviderApiKeyDO update = new ProviderApiKeyDO();
                update.setId(item.getId());
                update.setVersionNo(item.getVersionNo());
                update.setRemark(item.getRemark() != null ? item.getRemark() : current.getRemark());
                update.setEnabled(item.getEnabled() != null ? item.getEnabled() : current.getEnabled());
                update.setWeight(item.getWeight() != null ? item.getWeight() : current.getWeight());
                update.setSortOrder(item.getSortOrder() != null ? item.getSortOrder() : current.getSortOrder());
                update.setUpdater("system");
                update.setUpdateTime(now);
                if (providerApiKeyMapper.updateById(update) <= 0) {
                    throw new BizException("CONFIG_CONCURRENT_MODIFIED",
                            "API Key 已被其他请求修改，请刷新后重试，id: " + item.getId());
                }
                retainedIds.add(item.getId());
                if (Boolean.TRUE.equals(update.getEnabled())) {
                    enabledAfter++;
                }
                continue;
            }

            // 无需 Key 的 Provider 不携带认证头，新增 Key 不会生效，只会造成"已配 Key"的误解
            if (record.isNoAuth()) {
                throw new BizException("BAD_REQUEST", "认证方式为「无需 Key」的提供商不能同时添加 API Key");
            }
            if (item.getApiKey() == null || item.getApiKey().isBlank()) {
                throw new BizException("BAD_REQUEST", "新增的 API Key 不能为空");
            }
            ProviderApiKeyAddReq addReq = new ProviderApiKeyAddReq();
            addReq.setApiKey(item.getApiKey());
            addReq.setRemark(item.getRemark());
            addReq.setEnabled(item.getEnabled());
            addReq.setWeight(item.getWeight());
            addReq.setSortOrder(item.getSortOrder());
            insertApiKey(record.getProviderCode(), addReq);
            if (!Boolean.FALSE.equals(item.getEnabled())) {
                enabledAfter++;
            }
        }

        for (ProviderApiKeyDO current : existingKeys) {
            if (!retainedIds.contains(current.getId())) {
                providerApiKeyMapper.deleteById(current.getId());
            }
        }

        boolean hadEnabledKey = existingKeys.stream().anyMatch(k -> Boolean.TRUE.equals(k.getEnabled()));
        if (!record.isNoAuth() && hadEnabledKey && enabledAfter == 0) {
            throw new BizException("BAD_REQUEST", "不能删除或禁用最后一个启用的 API Key，至少保留一个可用 Key");
        }
        log.info("[提供商配置] 同步 API Key 完成，providerCode: {}，保留 {}，新增 {}，同步后启用 {}",
                record.getProviderCode(), retainedIds.size(), items.size() - retainedIds.size(), enabledAfter);
    }

    /**
     * 插入单个 API Key（在 Provider 新增事务内调用）。
     *
     * <p>逻辑与 {@link com.code.aigateway.admin.service.impl.ProviderApiKeyServiceImpl#add(ProviderApiKeyAddReq)} 保持一致，
     * 但省略 provider 存在性检查（外层正在创建）和独立事务/运行时刷新（由外层 add 统一处理）。
     * 如需修改加密、查重或字段默认值，务必同步两处。</p>
     */
    private void insertApiKey(String providerCode, ProviderApiKeyAddReq req) {
        ApiKeyEncryptor.EncryptResult encryptResult = apiKeyEncryptor.encrypt(req.getApiKey());
        String apiKeyPrefix = apiKeyEncryptor.mask(req.getApiKey());

        // 通过脱敏前缀检测重复 Key（AES-GCM 随机 IV 导致相同明文密文不同，故无法按密文查重）
        int duplicateCount = providerApiKeyMapper.countByProviderCodeAndPrefix(providerCode, apiKeyPrefix);
        if (duplicateCount > 0) {
            throw new BizException("BAD_REQUEST",
                    "该 Provider 下已存在相同前缀的 API Key（" + apiKeyPrefix + "），请确认是否重复添加");
        }

        ProviderApiKeyDO record = new ProviderApiKeyDO();
        record.setProviderCode(providerCode);
        record.setApiKeyCiphertext(encryptResult.ciphertext());
        record.setApiKeyIv(encryptResult.iv());
        record.setApiKeyPrefix(apiKeyPrefix);
        record.setRemark(req.getRemark());
        record.setEnabled(req.getEnabled() != null ? req.getEnabled() : true);
        record.setWeight(req.getWeight() != null ? req.getWeight() : 100);
        record.setSortOrder(req.getSortOrder() != null ? req.getSortOrder() : 0);
        record.setVersionNo(0L);
        record.setCreator("system");
        record.setCreateTime(LocalDateTime.now());
        record.setUpdater("system");
        record.setUpdateTime(LocalDateTime.now());
        record.setDeleted(false);

        providerApiKeyMapper.insert(record);
        log.info("[API Key管理] 新增成功（随 Provider 创建）, providerCode: {}, keyPrefix: {}", providerCode, apiKeyPrefix);
    }
}
