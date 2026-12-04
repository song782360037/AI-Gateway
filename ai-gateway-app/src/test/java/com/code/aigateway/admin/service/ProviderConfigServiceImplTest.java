package com.code.aigateway.admin.service;

import com.code.aigateway.admin.mapper.AutoRouteCandidateMapper;
import com.code.aigateway.admin.mapper.ModelRedirectConfigMapper;
import com.code.aigateway.admin.mapper.ProviderApiKeyMapper;
import com.code.aigateway.admin.mapper.ProviderConfigMapper;
import com.code.aigateway.admin.model.dataobject.ProviderApiKeyDO;
import com.code.aigateway.admin.model.dataobject.ProviderConfigDO;
import com.code.aigateway.admin.model.req.ProviderApiKeyAddReq;
import com.code.aigateway.admin.model.req.ProviderApiKeyItemReq;
import com.code.aigateway.admin.model.req.ProviderConfigAddReq;
import com.code.aigateway.admin.model.req.ProviderConfigUpdateReq;
import com.code.aigateway.common.exception.BizException;
import com.code.aigateway.infra.crypto.ApiKeyEncryptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ProviderConfigServiceImpl 单元测试
 *
 * <p>覆盖：新增 Provider 字段写入、自定义请求头校验（受保护头、trim 绕过、空键、非法键、null 值）。</p>
 */
class ProviderConfigServiceImplTest {

    private ProviderConfigMapper providerConfigMapper;
    private AutoRouteCandidateMapper autoRouteCandidateMapper;
    private ModelRedirectConfigMapper modelRedirectConfigMapper;
    private ProviderApiKeyMapper providerApiKeyMapper;
    private RuntimeConfigRefreshService runtimeConfigRefreshService;
    private ApiKeyEncryptor apiKeyEncryptor;
    private TransactionTemplate transactionTemplate;
    private ProviderConfigServiceImpl service;

    @BeforeEach
    void setUp() {
        providerConfigMapper = Mockito.mock(ProviderConfigMapper.class);
        autoRouteCandidateMapper = Mockito.mock(AutoRouteCandidateMapper.class);
        providerApiKeyMapper = Mockito.mock(ProviderApiKeyMapper.class);
        modelRedirectConfigMapper = Mockito.mock(ModelRedirectConfigMapper.class);
        runtimeConfigRefreshService = Mockito.mock(RuntimeConfigRefreshService.class);

        // 构造真实 TransactionTemplate，让 callback 直接执行（不走真实事务）
        PlatformTransactionManager txManager = Mockito.mock(PlatformTransactionManager.class);
        TransactionStatus txStatus = Mockito.mock(TransactionStatus.class);
        Mockito.when(txManager.getTransaction(any(TransactionDefinition.class))).thenReturn(txStatus);
        transactionTemplate = new TransactionTemplate(txManager);

        apiKeyEncryptor = Mockito.mock(ApiKeyEncryptor.class);
        service = new ProviderConfigServiceImpl(
                providerConfigMapper, modelRedirectConfigMapper, providerApiKeyMapper, autoRouteCandidateMapper,
                runtimeConfigRefreshService, transactionTemplate, apiKeyEncryptor);
    }

    // ==================== 新增 Provider 成功场景 ====================

    @Nested
    @DisplayName("add - 成功场景")
    class AddSuccess {

        @Test
        @DisplayName("新增成功：各字段正确写入数据库")
        void add_success_shouldStoreAllFields() {
            ProviderConfigAddReq req = new ProviderConfigAddReq();
            req.setProviderCode("openai-test1");
            req.setProviderType("OPENAI");
            req.setDisplayName("测试通道");
            req.setEnabled(true);
            req.setBaseUrl("http://localhost:11434");
            req.setTimeoutSeconds(30);
            req.setPriority(10);

            when(providerConfigMapper.existsByProviderCode("openai-test1")).thenReturn(0);
            when(providerConfigMapper.insert(any())).thenReturn(1);
            when(runtimeConfigRefreshService.reloadFromDb(any())).thenReturn(true);

            service.add(req);

            // 捕获写入数据库的 DO 对象，验证关键字段正确写入
            ArgumentCaptor<ProviderConfigDO> captor = ArgumentCaptor.forClass(ProviderConfigDO.class);
            verify(providerConfigMapper).insert(captor.capture());
            ProviderConfigDO inserted = captor.getValue();
            assertEquals("openai-test1", inserted.getProviderCode());
            assertEquals("OPENAI", inserted.getProviderType());
            assertEquals("http://localhost:11434", inserted.getBaseUrl());
            assertEquals(10, inserted.getPriority());
        }

        @Test
        @DisplayName("新增成功：未填显示名称时与 providerCode 一致，显式填写时保留")
        void add_success_displayNameDefaultsToProviderCode() {
            ProviderConfigAddReq req = buildBaseAddReq();
            req.setDisplayName("  ");
            when(providerConfigMapper.insert(any())).thenReturn(1);
            when(runtimeConfigRefreshService.reloadFromDb(any())).thenReturn(true);

            service.add(req);

            ArgumentCaptor<ProviderConfigDO> captor = ArgumentCaptor.forClass(ProviderConfigDO.class);
            verify(providerConfigMapper).insert(captor.capture());
            assertEquals(req.getProviderCode(), captor.getValue().getDisplayName());
        }

        @Test
        @DisplayName("新增成功：显式填写的显示名称保留")
        void add_success_keepsExplicitDisplayName() {
            ProviderConfigAddReq req = buildBaseAddReq();
            req.setDisplayName(" 自定义名称 ");
            when(providerConfigMapper.insert(any())).thenReturn(1);
            when(runtimeConfigRefreshService.reloadFromDb(any())).thenReturn(true);

            service.add(req);

            ArgumentCaptor<ProviderConfigDO> captor = ArgumentCaptor.forClass(ProviderConfigDO.class);
            verify(providerConfigMapper).insert(captor.capture());
            assertEquals("自定义名称", captor.getValue().getDisplayName());
        }

        @Test
        @DisplayName("新增成功：自定义请求头正确序列化为 JSON")
        void add_success_shouldSerializeCustomHeaders() {
            ProviderConfigAddReq req = buildBaseAddReq();
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("X-Custom", "value1");
            headers.put("X-Trace-Id", "abc123");
            req.setCustomHeaders(headers);

            when(providerConfigMapper.existsByProviderCode(any())).thenReturn(0);
            when(providerConfigMapper.insert(any())).thenReturn(1);
            when(runtimeConfigRefreshService.reloadFromDb(any())).thenReturn(true);

            service.add(req);

            ArgumentCaptor<ProviderConfigDO> captor = ArgumentCaptor.forClass(ProviderConfigDO.class);
            verify(providerConfigMapper).insert(captor.capture());
            assertNotNull(captor.getValue().getCustomHeaders(), "自定义请求头不应为 null");
        }
    }

    // ==================== 自定义请求头校验 ====================

    @Nested
    @DisplayName("自定义请求头校验 - 受保护头拒绝")
    class ProtectedHeaderValidation {

        @Test
        @DisplayName("拒绝 Authorization 头")
        void add_shouldRejectAuthorizationHeader() {
            ProviderConfigAddReq req = buildBaseAddReqWithMocks();
            req.setCustomHeaders(Map.of("Authorization", "Bearer xxx"));

            assertThrows(BizException.class, () -> service.add(req));
        }

        @Test
        @DisplayName("拒绝 x-api-key 头")
        void add_shouldRejectXApiKeyHeader() {
            ProviderConfigAddReq req = buildBaseAddReqWithMocks();
            req.setCustomHeaders(Map.of("x-api-key", "secret"));

            assertThrows(BizException.class, () -> service.add(req));
        }

        @Test
        @DisplayName("拒绝 x-goog-api-key 头")
        void add_shouldRejectXGoogApiKeyHeader() {
            ProviderConfigAddReq req = buildBaseAddReqWithMocks();
            req.setCustomHeaders(Map.of("x-goog-api-key", "secret"));

            assertThrows(BizException.class, () -> service.add(req));
        }

        @Test
        @DisplayName("拒绝 anthropic-version 头")
        void add_shouldRejectAnthropicVersionHeader() {
            ProviderConfigAddReq req = buildBaseAddReqWithMocks();
            req.setCustomHeaders(Map.of("anthropic-version", "2023-06-01"));

            assertThrows(BizException.class, () -> service.add(req));
        }

        @Test
        @DisplayName("trim 绕过：前后空格的 Authorization 仍被拒绝")
        void add_shouldRejectTrimmedAuthorizationHeader() {
            ProviderConfigAddReq req = buildBaseAddReqWithMocks();
            req.setCustomHeaders(Map.of(" Authorization ", "Bearer xxx"));

            assertThrows(BizException.class, () -> service.add(req));
        }

        @Test
        @DisplayName("大小写混合 + 空格绕过：\" X-Api-Key \" 仍被拒绝")
        void add_shouldRejectMixedCaseWithSpaces() {
            ProviderConfigAddReq req = buildBaseAddReqWithMocks();
            req.setCustomHeaders(Map.of(" X-Api-Key ", "secret"));

            assertThrows(BizException.class, () -> service.add(req));
        }
    }

    @Nested
    @DisplayName("自定义请求头校验 - 空键与非法键")
    class HeaderKeyValidation {

        @Test
        @DisplayName("空白键被拒绝")
        void add_shouldRejectBlankKey() {
            ProviderConfigAddReq req = buildBaseAddReqWithMocks();
            req.setCustomHeaders(Map.of("  ", "value"));

            assertThrows(BizException.class, () -> service.add(req));
        }

        @Test
        @DisplayName("包含非法字符的键被拒绝")
        void add_shouldRejectInvalidHeaderName() {
            ProviderConfigAddReq req = buildBaseAddReqWithMocks();
            // 包含换行符的 header name（HTTP header injection）
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("X-Custom\nX-Evil", "value");
            req.setCustomHeaders(headers);

            assertThrows(BizException.class, () -> service.add(req));
        }

        @Test
        @DisplayName("包含回车符的键被拒绝")
        void add_shouldRejectHeaderNameWithCr() {
            ProviderConfigAddReq req = buildBaseAddReqWithMocks();
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("X-Custom\rX-Evil", "value");
            req.setCustomHeaders(headers);

            assertThrows(BizException.class, () -> service.add(req));
        }
    }

    @Nested
    @DisplayName("自定义请求头校验 - 更新场景")
    class UpdateHeaderValidation {

        @Test
        @DisplayName("更新时拒绝 trim 后的受保护头")
        void update_shouldRejectTrimmedProtectedHeader() {
            ProviderConfigUpdateReq req = new ProviderConfigUpdateReq();
            req.setId(1L);
            req.setVersionNo(0L);
            req.setProviderCode("test");
            req.setProviderType("OPENAI");
            req.setDisplayName("test");
            req.setEnabled(true);
            req.setBaseUrl("http://localhost");
            req.setTimeoutSeconds(60);
            req.setPriority(0);
            req.setCustomHeaders(Map.of(" Authorization ", "Bearer xxx"));

            ProviderConfigDO existing = buildExistingDO();
            when(providerConfigMapper.selectById(1L)).thenReturn(existing);

            assertThrows(BizException.class, () -> service.update(req));
        }
    }

    // ==================== delete ====================

    @Nested
    @DisplayName("delete - 物理删除")
    class Delete {

        @Test
        @DisplayName("级联删除：提供商、API Key、路由规则、Auto 候选一并物理删除，并刷新运行时快照")
        void delete_cascade_removesProviderKeysRulesAndCandidatesThenReloads() {
            ProviderConfigDO existing = buildExistingDO();
            when(providerConfigMapper.selectById(1L)).thenReturn(existing);
            when(providerConfigMapper.hardDeleteById(1L)).thenReturn(1);
            when(providerApiKeyMapper.deleteByProviderCode("test-provider")).thenReturn(2);
            when(modelRedirectConfigMapper.deleteByProviderCode("test-provider")).thenReturn(3);
            when(autoRouteCandidateMapper.deleteByProviderCode("test-provider")).thenReturn(1);
            when(runtimeConfigRefreshService.reloadFromDb(any())).thenReturn(true);

            service.delete(1L, true);

            verify(providerConfigMapper).hardDeleteById(1L);
            verify(providerApiKeyMapper).deleteByProviderCode("test-provider");
            verify(modelRedirectConfigMapper).deleteByProviderCode("test-provider");
            verify(autoRouteCandidateMapper).deleteByProviderCode("test-provider");
            verify(runtimeConfigRefreshService).reloadFromDb(any());
        }

        @Test
        @DisplayName("非级联：存在启用中的路由规则时拒绝删除")
        void delete_withoutCascade_rejectsWhenRedirectRulesExist() {
            ProviderConfigDO existing = buildExistingDO();
            when(providerConfigMapper.selectById(1L)).thenReturn(existing);
            when(providerConfigMapper.existsEnabledRedirectByProviderCode("test-provider")).thenReturn(2);

            assertThrows(BizException.class, () -> service.delete(1L, false));

            verify(providerConfigMapper, Mockito.never()).hardDeleteById(Mockito.anyLong());
        }

        @Test
        @DisplayName("非级联且无引用：只删除提供商与其 Key，不触碰路由规则")
        void delete_withoutCascade_deletesOnlyProviderAndKeys() {
            ProviderConfigDO existing = buildExistingDO();
            when(providerConfigMapper.selectById(1L)).thenReturn(existing);
            when(providerConfigMapper.hardDeleteById(1L)).thenReturn(1);
            when(providerApiKeyMapper.deleteByProviderCode("test-provider")).thenReturn(1);
            when(runtimeConfigRefreshService.reloadFromDb(any())).thenReturn(true);

            service.delete(1L, false);

            verify(providerApiKeyMapper).deleteByProviderCode("test-provider");
            verify(modelRedirectConfigMapper, Mockito.never()).deleteByProviderCode(Mockito.anyString());
        }

        @Test
        @DisplayName("提供商不存在：抛出 CONFIG_NOT_FOUND")
        void delete_notFound() {
            when(providerConfigMapper.selectById(404L)).thenReturn(null);

            assertThrows(BizException.class, () -> service.delete(404L, true));
        }
    }

    // ==================== 辅助方法 ====================

    /**
     * 构建基础 add 请求，并预设必要的 mock：
     * - providerCode 不重复
     * 这样受保护头校验在 buildInsertRecord 阶段才能被触发。
     */
    private ProviderConfigAddReq buildBaseAddReqWithMocks() {
        when(providerConfigMapper.existsByProviderCode(any())).thenReturn(0);
        return buildBaseAddReq();
    }

    private ProviderConfigAddReq buildBaseAddReq() {
        ProviderConfigAddReq req = new ProviderConfigAddReq();
        req.setProviderCode("test-provider");
        req.setProviderType("OPENAI");
        req.setDisplayName("测试");
        req.setEnabled(true);
        req.setBaseUrl("http://localhost:11434");
        req.setTimeoutSeconds(60);
        req.setPriority(0);
        return req;
    }

    private ProviderConfigDO buildExistingDO() {
        ProviderConfigDO doObj = new ProviderConfigDO();
        doObj.setId(1L);
        doObj.setProviderCode("test-provider");
        doObj.setProviderType("OPENAI");
        doObj.setDisplayName("测试");
        doObj.setEnabled(true);
        doObj.setBaseUrl("http://localhost:11434");
        doObj.setTimeoutSeconds(60);
        doObj.setPriority(0);
        doObj.setVersionNo(0L);
        return doObj;
    }

    // ==================== 认证方式（authMode） ====================

    @Nested
    @DisplayName("认证方式 authMode")
    class AuthMode {

        @Test
        @DisplayName("新增：无需 Key 的 Provider 可以不带 Key 创建，authMode 写入 NONE")
        void add_noAuthProviderWithoutKeys() {
            ProviderConfigAddReq req = buildBaseAddReq();
            req.setAuthMode("NONE");
            when(providerConfigMapper.insert(any())).thenReturn(1);
            when(runtimeConfigRefreshService.reloadFromDb(any())).thenReturn(true);

            service.add(req);

            ArgumentCaptor<ProviderConfigDO> captor = ArgumentCaptor.forClass(ProviderConfigDO.class);
            verify(providerConfigMapper).insert(captor.capture());
            assertEquals("NONE", captor.getValue().getAuthMode());
            // 无需 Key 时不做"未添加 Key"的告警检查
            verify(providerApiKeyMapper, Mockito.never()).countEnabledByProviderCode(any());
        }

        @Test
        @DisplayName("新增：无需 Key 的 Provider 同时携带 API Key 时拒绝")
        void add_noAuthProviderRejectsApiKeys() {
            ProviderConfigAddReq req = buildBaseAddReq();
            req.setAuthMode("NONE");
            ProviderApiKeyAddReq keyReq = new ProviderApiKeyAddReq();
            keyReq.setApiKey("sk-should-not-be-added");
            keyReq.setRemark("多余的 Key");
            req.setApiKeys(java.util.List.of(keyReq));

            BizException ex = assertThrows(BizException.class, () -> service.add(req));
            assertEquals("BAD_REQUEST", ex.getCode());
            verify(providerConfigMapper, Mockito.never()).insert(any());
        }

        @Test
        @DisplayName("新增：非法 authMode 归一为 API_KEY，不会退化成匿名调用")
        void add_invalidAuthModeFallsBackToApiKey() {
            ProviderConfigAddReq req = buildBaseAddReq();
            req.setAuthMode("SOMETHING_ELSE");
            when(providerConfigMapper.insert(any())).thenReturn(1);
            when(runtimeConfigRefreshService.reloadFromDb(any())).thenReturn(true);
            when(providerApiKeyMapper.countEnabledByProviderCode(any())).thenReturn(1);

            service.add(req);

            ArgumentCaptor<ProviderConfigDO> captor = ArgumentCaptor.forClass(ProviderConfigDO.class);
            verify(providerConfigMapper).insert(captor.capture());
            assertEquals("API_KEY", captor.getValue().getAuthMode());
        }

        @Test
        @DisplayName("新增：默认 authMode 为 API_KEY，未添加 Key 时保留原有告警检查")
        void add_defaultAuthModeChecksApiKeyCount() {
            ProviderConfigAddReq req = buildBaseAddReq();
            when(providerConfigMapper.insert(any())).thenReturn(1);
            when(runtimeConfigRefreshService.reloadFromDb(any())).thenReturn(true);
            when(providerApiKeyMapper.countEnabledByProviderCode(any())).thenReturn(0);

            service.add(req);

            ArgumentCaptor<ProviderConfigDO> captor = ArgumentCaptor.forClass(ProviderConfigDO.class);
            verify(providerConfigMapper).insert(captor.capture());
            assertEquals("API_KEY", captor.getValue().getAuthMode());
            verify(providerApiKeyMapper).countEnabledByProviderCode(any());
        }

        @Test
        @DisplayName("更新：authMode 可从 API_KEY 切换为 NONE")
        void update_switchesToNoAuth() {
            ProviderConfigUpdateReq req = buildNoAuthUpdateReq();
            req.setAuthMode("NONE");
            stubExistingProvider("API_KEY");

            service.update(req);

            ArgumentCaptor<ProviderConfigDO> captor = ArgumentCaptor.forClass(ProviderConfigDO.class);
            verify(providerConfigMapper).updateById(captor.capture());
            assertEquals("NONE", captor.getValue().getAuthMode());
        }

        @Test
        @DisplayName("更新：authMode 未传时沿用已有值")
        void update_keepsAuthModeWhenNull() {
            ProviderConfigUpdateReq req = buildNoAuthUpdateReq();
            req.setAuthMode(null);
            stubExistingProvider("NONE");

            service.update(req);

            ArgumentCaptor<ProviderConfigDO> captor = ArgumentCaptor.forClass(ProviderConfigDO.class);
            verify(providerConfigMapper).updateById(captor.capture());
            assertEquals("NONE", captor.getValue().getAuthMode());
        }

        private ProviderConfigUpdateReq buildNoAuthUpdateReq() {
            ProviderConfigUpdateReq req = new ProviderConfigUpdateReq();
            req.setId(1L);
            req.setVersionNo(0L);
            req.setProviderCode("openai-test");
            req.setProviderType("OPENAI");
            req.setBaseUrl("http://localhost:11434");
            req.setSupportedProtocols(java.util.List.of());
            req.setCustomHeaders(Map.of());
            return req;
        }

        private void stubExistingProvider(String existingAuthMode) {
            ProviderConfigDO existing = new ProviderConfigDO();
            existing.setId(1L);
            existing.setProviderCode("openai-test");
            existing.setAuthMode(existingAuthMode);
            when(providerConfigMapper.selectById(1L)).thenReturn(existing);
            when(providerConfigMapper.updateById(any())).thenReturn(1);
            when(runtimeConfigRefreshService.reloadFromDb(any())).thenReturn(true);
        }
    }

    // ==================== 更新 Provider 时同步 API Key ====================

    @Nested
    @DisplayName("update - 同步 API Key")
    class UpdateSyncApiKeys {

        @Test
        @DisplayName("apiKeys 为 null：不触碰 Key")
        void update_nullApiKeys_doesNotTouchKeys() {
            ProviderConfigUpdateReq req = buildUpdateReq();
            req.setAuthMode("API_KEY");
            stubExistingProvider("API_KEY");

            service.update(req);

            verify(providerApiKeyMapper, Mockito.never()).selectByProviderCode(any());
        }

        @Test
        @DisplayName("带 id 的更新、不带 id 的新增、未提交的删除")
        void update_syncsUpdatesInsertsAndDeletes() {
            ProviderConfigUpdateReq req = buildUpdateReq();
            req.setAuthMode("API_KEY");
            stubExistingProvider("API_KEY");
            stubEncryptor();
            ProviderApiKeyDO keep = stubKey(11L, 3L, true);
            ProviderApiKeyDO drop = stubKey(12L, 7L, true);
            when(providerApiKeyMapper.selectByProviderCode("openai-test")).thenReturn(List.of(keep, drop));
            when(providerApiKeyMapper.updateById(any())).thenReturn(1);
            when(providerApiKeyMapper.countByProviderCodeAndPrefix(any(), any())).thenReturn(0);

            ProviderApiKeyItemReq update = new ProviderApiKeyItemReq();
            update.setId(11L);
            update.setVersionNo(3L);
            update.setRemark("主 Key");
            update.setEnabled(true);
            update.setWeight(10);
            update.setSortOrder(1);
            ProviderApiKeyItemReq add = new ProviderApiKeyItemReq();
            add.setApiKey("sk-new-key-123456789");
            add.setRemark("备用");
            req.setApiKeys(List.of(update, add));

            service.update(req);

            ArgumentCaptor<ProviderApiKeyDO> updated = ArgumentCaptor.forClass(ProviderApiKeyDO.class);
            verify(providerApiKeyMapper).updateById(updated.capture());
            assertEquals(11L, updated.getValue().getId());
            assertEquals("主 Key", updated.getValue().getRemark());
            assertEquals(10, updated.getValue().getWeight());
            verify(providerApiKeyMapper).deleteById(12L);
            ArgumentCaptor<ProviderApiKeyDO> inserted = ArgumentCaptor.forClass(ProviderApiKeyDO.class);
            verify(providerApiKeyMapper).insert(inserted.capture());
            assertEquals("openai-test", inserted.getValue().getProviderCode());
            assertEquals("ct", inserted.getValue().getApiKeyCiphertext());
            verify(runtimeConfigRefreshService).reloadFromDb("admin-update-provider");
        }

        @Test
        @DisplayName("认证方式从 NONE 切回 API_KEY：同一次保存内新增 Key")
        void update_switchesToApiKeyAndInsertsKeyInSameSave() {
            ProviderConfigUpdateReq req = buildUpdateReq();
            req.setAuthMode("API_KEY");
            stubExistingProvider("NONE");
            stubEncryptor();
            when(providerApiKeyMapper.selectByProviderCode("openai-test")).thenReturn(List.of());
            when(providerApiKeyMapper.countByProviderCodeAndPrefix(any(), any())).thenReturn(0);

            ProviderApiKeyItemReq add = new ProviderApiKeyItemReq();
            add.setApiKey("sk-new-key-123456789");
            req.setApiKeys(List.of(add));

            service.update(req);

            verify(providerApiKeyMapper).insert(any(ProviderApiKeyDO.class));
        }

        @Test
        @DisplayName("认证方式为 NONE 时新增 Key 被拒绝")
        void update_noAuthRejectsNewKeys() {
            ProviderConfigUpdateReq req = buildUpdateReq();
            req.setAuthMode("NONE");
            stubExistingProvider("NONE");
            when(providerApiKeyMapper.selectByProviderCode("openai-test")).thenReturn(List.of());

            ProviderApiKeyItemReq add = new ProviderApiKeyItemReq();
            add.setApiKey("sk-new-key-123456789");
            req.setApiKeys(List.of(add));

            BizException ex = assertThrows(BizException.class, () -> service.update(req));
            assertEquals("BAD_REQUEST", ex.getCode());
        }

        @Test
        @DisplayName("新增项明文为空被拒绝")
        void update_blankNewKeyRejected() {
            ProviderConfigUpdateReq req = buildUpdateReq();
            req.setAuthMode("API_KEY");
            stubExistingProvider("API_KEY");
            when(providerApiKeyMapper.selectByProviderCode("openai-test")).thenReturn(List.of());

            ProviderApiKeyItemReq add = new ProviderApiKeyItemReq();
            add.setApiKey("   ");
            req.setApiKeys(List.of(add));

            BizException ex = assertThrows(BizException.class, () -> service.update(req));
            assertEquals("BAD_REQUEST", ex.getCode());
        }

        @Test
        @DisplayName("禁用最后一个启用 Key 被拒绝")
        void update_disablingLastEnabledKeyRejected() {
            ProviderConfigUpdateReq req = buildUpdateReq();
            req.setAuthMode("API_KEY");
            stubExistingProvider("API_KEY");
            stubKey(11L, 3L, true);
            when(providerApiKeyMapper.selectByProviderCode("openai-test")).thenReturn(List.of(stubKey(11L, 3L, true)));
            when(providerApiKeyMapper.updateById(any())).thenReturn(1);

            ProviderApiKeyItemReq update = new ProviderApiKeyItemReq();
            update.setId(11L);
            update.setVersionNo(3L);
            update.setEnabled(false);
            req.setApiKeys(List.of(update));

            BizException ex = assertThrows(BizException.class, () -> service.update(req));
            assertEquals("BAD_REQUEST", ex.getCode());
            assertTrue(ex.getMessage().contains("最后一个启用的 API Key"));
        }

        @Test
        @DisplayName("已有 Key 的乐观锁冲突时整体失败")
        void update_keyVersionConflictFails() {
            ProviderConfigUpdateReq req = buildUpdateReq();
            req.setAuthMode("API_KEY");
            stubExistingProvider("API_KEY");
            stubKey(11L, 3L, true);
            when(providerApiKeyMapper.selectByProviderCode("openai-test")).thenReturn(List.of(stubKey(11L, 3L, true)));
            when(providerApiKeyMapper.updateById(any())).thenReturn(0);

            ProviderApiKeyItemReq update = new ProviderApiKeyItemReq();
            update.setId(11L);
            update.setVersionNo(3L);
            req.setApiKeys(List.of(update));

            BizException ex = assertThrows(BizException.class, () -> service.update(req));
            assertEquals("CONFIG_CONCURRENT_MODIFIED", ex.getCode());
        }

        @Test
        @DisplayName("NONE → API_KEY 切换且未带 Key：允许保存（路由时跳过该 Provider）")
        void update_switchToApiKeyWithoutKeysAllowed() {
            ProviderConfigUpdateReq req = buildUpdateReq();
            req.setAuthMode("API_KEY");
            stubExistingProvider("NONE");
            when(providerApiKeyMapper.selectByProviderCode("openai-test")).thenReturn(List.of());

            req.setApiKeys(List.of());

            service.update(req);

            verify(providerApiKeyMapper, Mockito.never()).insert(any());
        }

        private ProviderConfigUpdateReq buildUpdateReq() {
            ProviderConfigUpdateReq req = new ProviderConfigUpdateReq();
            req.setId(1L);
            req.setVersionNo(0L);
            req.setProviderCode("openai-test");
            req.setProviderType("OPENAI");
            req.setBaseUrl("http://localhost:11434");
            req.setSupportedProtocols(List.of());
            req.setCustomHeaders(Map.of());
            return req;
        }

        private void stubExistingProvider(String existingAuthMode) {
            ProviderConfigDO existing = new ProviderConfigDO();
            existing.setId(1L);
            existing.setProviderCode("openai-test");
            existing.setAuthMode(existingAuthMode);
            when(providerConfigMapper.selectById(1L)).thenReturn(existing);
            when(providerConfigMapper.updateById(any())).thenReturn(1);
            when(runtimeConfigRefreshService.reloadFromDb(any())).thenReturn(true);
        }

        private void stubEncryptor() {
            when(apiKeyEncryptor.encrypt(anyString())).thenReturn(new ApiKeyEncryptor.EncryptResult("iv", "ct"));
            when(apiKeyEncryptor.mask(anyString())).thenReturn("sk-n****6789");
        }

        private ProviderApiKeyDO stubKey(long id, long versionNo, boolean enabled) {
            ProviderApiKeyDO key = new ProviderApiKeyDO();
            key.setId(id);
            key.setProviderCode("openai-test");
            key.setVersionNo(versionNo);
            key.setEnabled(enabled);
            key.setRemark("old");
            key.setWeight(100);
            key.setSortOrder(0);
            return key;
        }
    }
}
