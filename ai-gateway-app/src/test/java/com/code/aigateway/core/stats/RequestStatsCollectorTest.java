package com.code.aigateway.core.stats;

import com.code.aigateway.admin.mapper.ApiKeyConfigMapper;
import com.code.aigateway.admin.mapper.ApiKeyDailyUsageMapper;
import com.code.aigateway.admin.mapper.RequestLogMapper;
import com.code.aigateway.admin.mapper.RequestStatHourlyMapper;
import com.code.aigateway.admin.model.dataobject.RequestLogDO;
import com.code.aigateway.admin.model.dataobject.RequestStatHourlyDO;
import com.code.aigateway.sdk.model.UnifiedUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;

class RequestStatsCollectorTest {

    private RequestLogMapper requestLogMapper;
    private RequestStatHourlyMapper requestStatHourlyMapper;
    private ApiKeyConfigMapper apiKeyConfigMapper;
    private ApiKeyDailyUsageMapper apiKeyDailyUsageMapper;
    private RequestStatsCollector collector;

    @BeforeEach
    void setUp() {
        requestLogMapper = Mockito.mock(RequestLogMapper.class);
        requestStatHourlyMapper = Mockito.mock(RequestStatHourlyMapper.class);
        apiKeyConfigMapper = Mockito.mock(ApiKeyConfigMapper.class);
        apiKeyDailyUsageMapper = Mockito.mock(ApiKeyDailyUsageMapper.class);
        // 构造无事务行为的 TransactionTemplate，让 callback 直接执行
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        Mockito.when(txManager.getTransaction(Mockito.any())).thenReturn(Mockito.mock(org.springframework.transaction.TransactionStatus.class));
        Mockito.doNothing().when(txManager).commit(Mockito.any());
        Mockito.doNothing().when(txManager).rollback(Mockito.any());
        TransactionTemplate transactionTemplate = new TransactionTemplate(txManager);
        collector = new RequestStatsCollector(requestLogMapper, requestStatHourlyMapper,
                apiKeyConfigMapper, apiKeyDailyUsageMapper, transactionTemplate);
    }

    @Test
    void applyUsage_withCachedInputTokens_recordsCachedTokens() throws Exception {
        RequestLogDO log = new RequestLogDO();
        UnifiedUsage usage = new UnifiedUsage();
        usage.setInputTokens(100);
        usage.setCachedInputTokens(40);
        usage.setOutputTokens(20);
        usage.setTotalTokens(120);

        invokeApplyUsage(log, usage);

        assertEquals(100, log.getPromptTokens());
        assertEquals(40, log.getCachedInputTokens());
        assertEquals(20, log.getCompletionTokens());
        assertEquals(120, log.getTotalTokens());
    }

    @Test
    void upsertHourlyStat_withCachedInputTokens_usesDiscountedCost() throws Exception {
        RequestLogDO log = new RequestLogDO();
        log.setAliasModel("gpt-4o");
        log.setTargetModel("gpt-4o");
        log.setProviderCode("openai");
        log.setStatus("SUCCESS");
        log.setPromptTokens(100_000);
        log.setCachedInputTokens(40_000);
        log.setCompletionTokens(50_000);
        log.setTotalTokens(150_000);
        log.setDurationMs(321);
        log.setCreateTime(java.time.LocalDateTime.now());
        log.setRequestId("req-1");

        invokeUpsertHourlyStat(log);

        ArgumentCaptor<RequestStatHourlyDO> statCaptor = ArgumentCaptor.forClass(RequestStatHourlyDO.class);
        Mockito.verify(requestStatHourlyMapper).upsert(statCaptor.capture());
        RequestStatHourlyDO stat = statCaptor.getValue();
        assertNotNull(stat);
        assertEquals(40_000L, stat.getCachedInputTokens());
        assertEquals(0.66, stat.getEstimatedCost().doubleValue(), 0.000001);
    }

    private void invokeApplyUsage(RequestLogDO log, UnifiedUsage usage) throws Exception {
        Method method = RequestStatsCollector.class.getDeclaredMethod("applyUsage", RequestLogDO.class, UnifiedUsage.class);
        method.setAccessible(true);
        method.invoke(collector, log, usage);
    }

    private void invokeUpsertHourlyStat(RequestLogDO log) throws Exception {
        Method method = RequestStatsCollector.class.getDeclaredMethod("upsertHourlyStat", RequestLogDO.class);
        method.setAccessible(true);
        method.invoke(collector, log);
    }

    @Test
    void accumulateQuota_withApiKeyConfigId_updatesUsage() throws Exception {
        RequestLogDO log = new RequestLogDO();
        log.setRequestId("req-1");
        log.setApiKeyConfigId(1L);
        log.setAliasModel("gpt-4o");
        log.setTargetModel("gpt-4o");
        log.setPromptTokens(1000);
        log.setCachedInputTokens(0);
        log.setCompletionTokens(500);
        log.setTotalTokens(1500);

        invokeAccumulateQuota(log);

        Mockito.verify(apiKeyConfigMapper)
                .incrementQuotaUsage(Mockito.eq(1L), Mockito.eq(1500L), Mockito.any(BigDecimal.class));
        Mockito.verify(apiKeyDailyUsageMapper)
                .upsert(Mockito.eq(1L), Mockito.any(LocalDate.class), Mockito.eq(1500L), Mockito.any(BigDecimal.class));
    }

    @Test
    void accumulateQuota_withoutApiKeyConfigId_skips() throws Exception {
        RequestLogDO log = new RequestLogDO();
        log.setRequestId("req-2");
        log.setTotalTokens(1000);

        invokeAccumulateQuota(log);

        Mockito.verifyNoInteractions(apiKeyConfigMapper, apiKeyDailyUsageMapper);
    }

    private void invokeAccumulateQuota(RequestLogDO log) throws Exception {
        Method method = RequestStatsCollector.class.getDeclaredMethod("accumulateQuota", RequestLogDO.class);
        method.setAccessible(true);
        method.invoke(collector, log);
    }
}
