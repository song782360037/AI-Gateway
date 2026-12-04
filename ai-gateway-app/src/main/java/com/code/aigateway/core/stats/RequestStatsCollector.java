package com.code.aigateway.core.stats;

import com.code.aigateway.admin.mapper.ApiKeyConfigMapper;
import com.code.aigateway.admin.mapper.ApiKeyDailyUsageMapper;
import com.code.aigateway.admin.mapper.RequestLogMapper;
import com.code.aigateway.admin.mapper.RequestStatHourlyMapper;
import com.code.aigateway.admin.model.dataobject.RequestLogDO;
import com.code.aigateway.admin.model.dataobject.RequestStatHourlyDO;
import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.core.trace.TraceDetails;
import com.code.aigateway.core.trace.TraceDetailsCodec;
import com.code.aigateway.sdk.model.UnifiedUsage;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 异步非阻塞请求统计采集器
 * <p>
 * 使用有界线程安全队列 {@link ArrayBlockingQueue} 缓冲统计事件，彻底避免 Reactor unicast Sink
 * 在多线程并发 emit 时的 {@code FAIL_NON_SERIALIZED} 静默丢日志与无界队列 OOM 风险。
 * 后台单消费者按批次（最多 100 条 / 最多等 5 秒）消费，并在批内内存预聚合小时表与 Key 用量，
 * 显著降低数据库连接池压力；优雅停机时阻塞等待剩余批次落盘完成。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RequestStatsCollector {

    private static final int QUEUE_CAPACITY = 16_384;
    private static final int BATCH_SIZE = 100;
    private static final long FLUSH_INTERVAL_MS = 5_000L;
    private static final long SHUTDOWN_WAIT_MS = 10_000L;

    private final RequestLogMapper requestLogMapper;
    private final RequestStatHourlyMapper statHourlyMapper;
    private final ApiKeyConfigMapper apiKeyConfigMapper;
    private final ApiKeyDailyUsageMapper apiKeyDailyUsageMapper;
    private final TransactionTemplate transactionTemplate;

    /** 有界线程安全队列：高并发多线程无竞争丢弃，容量上限防止 DB 抖动时 OOM */
    private final ArrayBlockingQueue<BufferedRecord> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final AtomicBoolean initialized = new AtomicBoolean(false);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong droppedCount = new AtomicLong(0);
    private volatile Thread flushWorker;

    private Counter droppedCounter;

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        if (meterRegistry != null) {
            Gauge.builder("gateway.stats.queue.size", queue, ArrayBlockingQueue::size)
                    .description("Current buffered request log entries waiting to flush")
                    .register(meterRegistry);
            this.droppedCounter = Counter.builder("gateway.stats.queue.dropped")
                    .description("Total request log entries dropped because stats buffer was full")
                    .register(meterRegistry);
        }
    }

    /** 队列元素：携带缓存写入分层明细供精确计费，同时不污染 DB 实体结构 */
    private record BufferedRecord(RequestLogDO logDO, int cacheCreation5m, int cacheCreation1h, boolean countApiKeyUse) {}

    /**
     * 初始化异步消费线程：按批次（最多 100 条 / 最多等 5 秒）刷盘。
     */
    @PostConstruct
    public void init() {
        if (!initialized.compareAndSet(false, true)) {
            log.warn("[请求统计] init() 重复调用，已忽略");
            return;
        }
        running.set(true);
        Thread worker = new Thread(this::consumeLoop, "stats-flush-worker");
        worker.setDaemon(true);
        worker.start();
        this.flushWorker = worker;
    }

    /** 记录非流式请求成功 */
    public void collectSuccess(RequestStatsContext context, UnifiedUsage usage) {
        if (context == null || context.getRequestInfo() == null || !context.tryMarkCollected()) {
            return;
        }
        RequestLogDO logDO = buildLog(context, "SUCCESS", null, null);
        applyUsage(logDO, usage);
        emit(logDO, usage, true);
    }

    /** 记录流式请求成功 */
    public void collectStreamSuccess(RequestStatsContext context, UnifiedUsage usage) {
        if (context == null || context.getRequestInfo() == null || !context.tryMarkCollected()) {
            return;
        }
        RequestLogDO logDO = buildLog(context, "SUCCESS", null, null);
        applyUsage(logDO, usage);
        emit(logDO, usage, true);
    }

    /** 记录流式请求被客户端取消 */
    public void collectStreamCancelled(RequestStatsContext context, UnifiedUsage usage) {
        if (context == null || context.getRequestInfo() == null || !context.tryMarkCollected()) {
            return;
        }
        if (context.getTerminalStage() == null) {
            context.setTerminalStage("STREAMING");
        }
        RequestLogDO logDO = buildLog(context, "CANCELLED", "STREAM_CANCELLED", "Client disconnected");
        applyUsage(logDO, usage);
        log.info("[流式取消] requestId={}, model={}, provider={}, duration={}ms",
                logDO.getRequestId(),
                context.getRequestInfo().getModel(),
                context.getRouteResult() != null ? context.getRouteResult().getProviderName() : "N/A",
                context.elapsedMs());
        emit(logDO, usage, true);
    }

    /** 记录请求失败 */
    public void collectError(RequestStatsContext context, Throwable ex) {
        if (context == null || context.getRequestInfo() == null || !context.tryMarkCollected()) {
            return;
        }
        String errorCode = resolveErrorCode(ex);
        String errorMessage = resolveErrorMessage(ex);
        applyErrorContext(context, ex);
        RequestLogDO logDO = buildLog(context, "ERROR", errorCode, errorMessage);
        log.warn("[请求失败] requestId={}, model={}, provider={}, errorCode={}, error={}",
                logDO.getRequestId(),
                context.getRequestInfo().getModel(),
                context.getRouteResult() != null ? context.getRouteResult().getProviderName() : "N/A",
                errorCode, errorMessage);
        emit(logDO, null, true);
    }

    /** 记录前置拒绝请求（如认证失败、限流拒绝）。 */
    public void collectRejected(RequestStatsContext context, String errorCode, String errorMessage) {
        if (context == null || !context.tryMarkCollected()) {
            return;
        }
        RequestLogDO logDO = buildLog(context, "REJECTED", errorCode, errorMessage);
        emit(logDO, null, false);
    }

    public long getDroppedCount() {
        return droppedCount.get();
    }

    public int getQueueSize() {
        return queue.size();
    }

    // ===================== 异步队列消费与刷盘 =====================

    private void emit(RequestLogDO logDO, UnifiedUsage usage, boolean countApiKeyUse) {
        int write5m = 0;
        int write1h = 0;
        if (usage != null) {
            Integer c5 = usage.getCacheCreation5mInputTokens();
            Integer c1 = usage.getCacheCreation1hInputTokens();
            if (c5 != null || c1 != null) {
                write5m = nullToZero(c5);
                write1h = nullToZero(c1);
            } else if (usage.getCacheCreationInputTokens() != null && usage.getCacheCreationInputTokens() > 0) {
                // 未拆分层级时默认按 5m 写缓存 1.25x 计费
                write5m = usage.getCacheCreationInputTokens();
            }
        }
        if (!queue.offer(new BufferedRecord(logDO, write5m, write1h, countApiKeyUse))) {
            long dropped = droppedCount.incrementAndGet();
            if (droppedCounter != null) {
                droppedCounter.increment();
            }
            if (dropped == 1 || dropped % 100 == 0) {
                log.warn("[请求统计] 有界缓冲队列已满({})，丢弃请求日志: requestId={}, 累计丢弃={}",
                        QUEUE_CAPACITY, logDO.getRequestId(), dropped);
            }
        }
    }

    private void consumeLoop() {
        List<BufferedRecord> batch = new ArrayList<>(BATCH_SIZE);
        while (running.get() || !queue.isEmpty()) {
            try {
                BufferedRecord first = queue.poll(FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS);
                if (first == null) {
                    continue;
                }
                batch.add(first);
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FLUSH_INTERVAL_MS);
                while (batch.size() < BATCH_SIZE) {
                    int drained = queue.drainTo(batch, BATCH_SIZE - batch.size());
                    if (drained > 0 || !running.get()) {
                        if (batch.size() >= BATCH_SIZE || !running.get()) {
                            break;
                        }
                    }
                    long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    if (remainingMs <= 0) {
                        break;
                    }
                    BufferedRecord next = queue.poll(Math.min(remainingMs, 200L), TimeUnit.MILLISECONDS);
                    if (next != null) {
                        batch.add(next);
                    }
                }
                flushBatch(batch);
            } catch (InterruptedException e) {
                if (!running.get()) {
                    // 优雅停机唤醒：继续把剩余元素排空刷盘
                    queue.drainTo(batch, BATCH_SIZE - batch.size());
                    if (!batch.isEmpty()) {
                        flushBatch(batch);
                    }
                }
            } catch (Exception e) {
                log.error("[请求统计] 异步消费循环异常", e);
            } finally {
                batch.clear();
            }
        }
    }

    /**
     * 批量刷盘：
     * 1) 在单个事务中写入 request_log（单条失败隔离容错）；
     * 2) 按 (statTime, aliasModel, providerCode) 内存预聚合后一次性 upsert 小时表；
     * 3) 按 apiKeyConfigId 内存预聚合后一次性累计 Token/成本/调用次数。
     */
    private void flushBatch(List<BufferedRecord> batch) {
        if (batch.isEmpty()) {
            return;
        }
        Map<String, RequestStatHourlyDO> hourlyAgg = new LinkedHashMap<>();
        Map<Long, QuotaDelta> quotaAgg = new LinkedHashMap<>();
        int failCount = 0;

        for (BufferedRecord item : batch) {
            RequestLogDO record = item.logDO();
            try {
                requestLogMapper.insert(record);
                mergeHourlyStat(hourlyAgg, record, item.cacheCreation5m(), item.cacheCreation1h());
                mergeQuotaDelta(quotaAgg, record, item.cacheCreation5m(), item.cacheCreation1h(), item.countApiKeyUse());
            } catch (Exception e) {
                failCount++;
                log.warn("[请求统计] 日志写入失败，requestId={}", record.getRequestId(), e);
            }
        }

        // 批量落库聚合后的小时统计与 API Key 额度，极大减少 DB 往返
        for (RequestStatHourlyDO stat : hourlyAgg.values()) {
            try {
                transactionTemplate.executeWithoutResult(status -> statHourlyMapper.upsert(stat));
            } catch (Exception e) {
                log.warn("[请求统计] 聚合小时统计写入失败, model={}, provider={}",
                        stat.getAliasModel(), stat.getProviderCode(), e);
            }
        }
        LocalDate today = LocalDate.now();
        for (Map.Entry<Long, QuotaDelta> entry : quotaAgg.entrySet()) {
            Long keyId = entry.getKey();
            QuotaDelta delta = entry.getValue();
            if (delta.tokens <= 0) {
                continue;
            }
            try {
                transactionTemplate.executeWithoutResult(status -> {
                    apiKeyConfigMapper.incrementQuotaUsage(keyId, delta.tokens, delta.cost);
                    apiKeyDailyUsageMapper.upsert(keyId, today, delta.tokens, delta.cost);
                });
            } catch (Exception e) {
                log.warn("[请求统计] 聚合 Key 额度写入失败, apiKeyConfigId={}", keyId, e);
            }
        }
        if (failCount > 0) {
            log.warn("[请求统计] 批量写入完成，失败 {}/{} 条", failCount, batch.size());
        }
    }

    private void mergeHourlyStat(Map<String, RequestStatHourlyDO> agg, RequestLogDO record, int write5m, int write1h) {
        LocalDateTime createTime = record.getCreateTime() != null ? record.getCreateTime() : LocalDateTime.now();
        LocalDateTime statTime = createTime.truncatedTo(ChronoUnit.HOURS);
        String providerCode = record.getProviderCode() != null ? record.getProviderCode() : "unknown";
        String aliasModel = record.getAliasModel() != null ? record.getAliasModel() : "unknown";
        String key = statTime + "|" + aliasModel + "|" + providerCode;

        double cost = ModelPriceTable.estimateCost(
                record.getTargetModel() != null ? record.getTargetModel() : record.getAliasModel(),
                nullToZero(record.getPromptTokens()),
                nullToZero(record.getCachedInputTokens()),
                write5m,
                write1h,
                nullToZero(record.getCompletionTokens())
        );

        RequestStatHourlyDO stat = agg.computeIfAbsent(key, ignored -> {
            RequestStatHourlyDO s = new RequestStatHourlyDO();
            s.setStatTime(statTime);
            s.setAliasModel(aliasModel);
            s.setProviderCode(providerCode);
            s.setRequestCount(0);
            s.setSuccessCount(0);
            s.setErrorCount(0);
            s.setCancelCount(0);
            s.setPromptTokens(0L);
            s.setCachedInputTokens(0L);
            s.setCompletionTokens(0L);
            s.setTotalTokens(0L);
            s.setTotalDurationMs(0L);
            s.setEstimatedCost(BigDecimal.ZERO);
            return s;
        });

        stat.setRequestCount(stat.getRequestCount() + 1);
        if ("SUCCESS".equals(record.getStatus())) {
            stat.setSuccessCount(stat.getSuccessCount() + 1);
        } else if ("ERROR".equals(record.getStatus()) || "REJECTED".equals(record.getStatus())) {
            stat.setErrorCount(stat.getErrorCount() + 1);
        } else if ("CANCELLED".equals(record.getStatus())) {
            stat.setCancelCount(stat.getCancelCount() + 1);
        }
        stat.setPromptTokens(stat.getPromptTokens() + nullToZero(record.getPromptTokens()));
        stat.setCachedInputTokens(stat.getCachedInputTokens() + nullToZero(record.getCachedInputTokens()));
        stat.setCompletionTokens(stat.getCompletionTokens() + nullToZero(record.getCompletionTokens()));
        stat.setTotalTokens(stat.getTotalTokens() + nullToZero(record.getTotalTokens()));
        stat.setTotalDurationMs(stat.getTotalDurationMs() + nullToZero(record.getDurationMs()));
        stat.setEstimatedCost(stat.getEstimatedCost().add(BigDecimal.valueOf(cost)));
    }

    private void mergeQuotaDelta(Map<Long, QuotaDelta> agg, RequestLogDO record,
                                 int write5m, int write1h, boolean countApiKeyUse) {
        Long apiKeyConfigId = record.getApiKeyConfigId();
        if (apiKeyConfigId == null) {
            return;
        }
        long totalTokens = nullToZero(record.getTotalTokens());
        if (totalTokens <= 0) {
            return;
        }
        QuotaDelta delta = agg.computeIfAbsent(apiKeyConfigId, ignored -> new QuotaDelta());
        String model = record.getTargetModel() != null ? record.getTargetModel() : record.getAliasModel();
        BigDecimal cost = BigDecimal.valueOf(ModelPriceTable.estimateCost(
                model,
                nullToZero(record.getPromptTokens()),
                nullToZero(record.getCachedInputTokens()),
                write5m,
                write1h,
                nullToZero(record.getCompletionTokens())
        ));
        delta.tokens += totalTokens;
        delta.cost = delta.cost.add(cost);
    }

    private static final class QuotaDelta {
        long tokens;
        BigDecimal cost = BigDecimal.ZERO;
    }

    /**
     * 根据单条 request_log 记录更新小时统计表（保留方法供单测及单条补偿使用）
     */
    private void upsertHourlyStat(RequestLogDO record) {
        try {
            LocalDateTime statTime = record.getCreateTime().truncatedTo(ChronoUnit.HOURS);

            RequestStatHourlyDO stat = new RequestStatHourlyDO();
            stat.setStatTime(statTime);
            stat.setAliasModel(record.getAliasModel());
            stat.setProviderCode(record.getProviderCode() != null ? record.getProviderCode() : "unknown");
            stat.setRequestCount(1);
            stat.setSuccessCount("SUCCESS".equals(record.getStatus()) ? 1 : 0);
            stat.setErrorCount(("ERROR".equals(record.getStatus()) || "REJECTED".equals(record.getStatus())) ? 1 : 0);
            stat.setCancelCount("CANCELLED".equals(record.getStatus()) ? 1 : 0);
            stat.setPromptTokens((long) nullToZero(record.getPromptTokens()));
            stat.setCachedInputTokens((long) nullToZero(record.getCachedInputTokens()));
            stat.setCompletionTokens((long) nullToZero(record.getCompletionTokens()));
            stat.setTotalTokens((long) nullToZero(record.getTotalTokens()));
            stat.setTotalDurationMs((long) nullToZero(record.getDurationMs()));

            double cost = ModelPriceTable.estimateCost(
                    record.getTargetModel() != null ? record.getTargetModel() : record.getAliasModel(),
                    nullToZero(record.getPromptTokens()),
                    nullToZero(record.getCachedInputTokens()),
                    nullToZero(record.getCompletionTokens())
            );
            stat.setEstimatedCost(BigDecimal.valueOf(cost));

            statHourlyMapper.upsert(stat);
        } catch (Exception e) {
            log.warn("[请求统计] 更新小时聚合失败，requestId={}", record.getRequestId(), e);
        }
    }

    /**
     * 累计单条 API Key 的 Token / 成本用量（保留方法供单测及单条补偿使用）
     */
    private void accumulateQuota(RequestLogDO record) {
        Long apiKeyConfigId = record.getApiKeyConfigId();
        if (apiKeyConfigId == null) {
            return;
        }
        long totalTokens = nullToZero(record.getTotalTokens());
        if (totalTokens <= 0) {
            return;
        }
        String model = record.getTargetModel() != null ? record.getTargetModel() : record.getAliasModel();
        BigDecimal cost = BigDecimal.valueOf(ModelPriceTable.estimateCost(
                model,
                nullToZero(record.getPromptTokens()),
                nullToZero(record.getCachedInputTokens()),
                nullToZero(record.getCompletionTokens())
        ));
        try {
            apiKeyConfigMapper.incrementQuotaUsage(apiKeyConfigId, totalTokens, cost);
            apiKeyDailyUsageMapper.upsert(apiKeyConfigId, LocalDate.now(), totalTokens, cost);
        } catch (Exception e) {
            log.warn("[请求统计] 累计 Key 额度失败，apiKeyConfigId={}，requestId={}",
                    apiKeyConfigId, record.getRequestId(), e);
        }
    }

    private RequestLogDO buildLog(RequestStatsContext context, String status, String errorCode, String errorMessage) {
        RequestLogDO logDO = new RequestLogDO();
        logDO.setRequestId(context.getCorrelationId() != null
                ? context.getCorrelationId() : UUID.randomUUID().toString());
        logDO.setAliasModel(context.getRequestInfo() != null ? context.getRequestInfo().getModel() : null);
        logDO.setTargetModel(resolveTargetModel(context));
        logDO.setProviderCode(resolveProviderCode(context));
        logDO.setProviderType(resolveProviderType(context));
        logDO.setResponseProtocol(context.getResponseProtocol() != null ? context.getResponseProtocol().name() : null);
        logDO.setRequestPath(context.getRequestPath());
        logDO.setHttpMethod(context.getHttpMethod());
        logDO.setApiKeyPrefix(context.getApiKeyPrefix());
        logDO.setApiKeyConfigId(context.getApiKeyConfigId());
        logDO.setProviderApiKeyMasked(context.getProviderApiKeyMasked());
        logDO.setProviderKeyId(context.getProviderKeyId());
        logDO.setCandidateCount(context.getCandidateCount());
        logDO.setAttemptCount(context.getAttemptCount());
        logDO.setFailoverCount(context.getFailoverCount());
        logDO.setRetryCount(context.getRetryCount());
        logDO.setCircuitOpenSkippedCount(context.getCircuitOpenSkippedCount());
        logDO.setRateLimitTriggered(context.getRateLimitTriggered());
        logDO.setUpstreamHttpStatus(context.getUpstreamHttpStatus());
        logDO.setUpstreamErrorType(context.getUpstreamErrorType());
        logDO.setTerminalStage(context.getTerminalStage());
        logDO.setIsStream(context.getRequestInfo() != null && Boolean.TRUE.equals(context.getRequestInfo().isStream()));
        logDO.setDurationMs((int) context.elapsedMs());
        logDO.setStatus(status);
        logDO.setErrorCode(errorCode);
        logDO.setErrorMessage(errorMessage);
        logDO.setSourceIp(context.getSourceIp());
        logDO.setCreateTime(LocalDateTime.now());
        logDO.setThinkingEnabled(context.getThinkingEnabled());
        logDO.setThinkingDepth(context.getThinkingDepth());
        logDO.setThinkingMapped(context.getThinkingMapped());
        logDO.setFirstTokenLatencyMs(safeLongToInt(context.getFirstTokenLatencyMs()));
        logDO.setTraceDetailsJson(resolveTraceDetailsJson(context));
        return logDO;
    }

    private String resolveTraceDetailsJson(RequestStatsContext context) {
        if (context.getTraceDetailsJson() != null) {
            return context.getTraceDetailsJson();
        }
        TraceDetails details = context.getTraceDetails();
        if (details == null) {
            return null;
        }
        details.setTotalAttempts(context.getAttemptCount());
        details.setTotalFailovers(context.getFailoverCount());
        details.setTotalRetries(context.getRetryCount());
        details.setCircuitOpenSkippedCount(context.getCircuitOpenSkippedCount());
        try {
            return TraceDetailsCodec.toJson(details.toLogSnapshot());
        } catch (Exception e) {
            log.warn("[请求统计] 兜底序列化 TraceDetails 失败, correlationId={}", context.getCorrelationId(), e);
            return null;
        }
    }

    private void applyUsage(RequestLogDO logDO, UnifiedUsage usage) {
        if (usage == null) {
            return;
        }
        logDO.setPromptTokens(nullToZero(usage.getInputTokens()));
        logDO.setCachedInputTokens(nullToZero(usage.getCachedInputTokens()));
        logDO.setCompletionTokens(nullToZero(usage.getOutputTokens()));
        logDO.setTotalTokens(nullToZero(usage.getTotalTokens()));
    }

    private void applyErrorContext(RequestStatsContext context, Throwable ex) {
        if (context.getTerminalStage() == null) {
            context.setTerminalStage("UPSTREAM");
        }
        if (ex instanceof GatewayException ge) {
            context.setUpstreamHttpStatus(ge.getUpstreamHttpStatus());
            context.setUpstreamErrorType(ge.getUpstreamErrorType());
        }
    }

    private String resolveErrorCode(Throwable ex) {
        if (ex instanceof GatewayException ge) {
            return ge.getErrorCode().name();
        }
        return "INTERNAL_ERROR";
    }

    private String resolveErrorMessage(Throwable ex) {
        if (ex instanceof GatewayException ge) {
            StringBuilder sb = new StringBuilder();
            if (ge.getUpstreamHttpStatus() != null) {
                sb.append("HTTP ").append(ge.getUpstreamHttpStatus());
            }
            if (ge.getUpstreamErrorType() != null && !ge.getUpstreamErrorType().isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append(" | ");
                }
                sb.append(ge.getUpstreamErrorType());
            }
            if (ge.getMessage() != null && !ge.getMessage().isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append(" | ");
                }
                String message = ge.getMessage();
                sb.append(message.length() > 100 ? message.substring(0, 100) + "..." : message);
            }
            if (sb.isEmpty()) {
                sb.append(ge.getErrorCode().name());
            }
            return sb.toString();
        }
        String msg = ex.getMessage();
        if (msg == null || msg.isBlank()) {
            return null;
        }
        return msg.length() > 200 ? msg.substring(0, 200) + "..." : msg;
    }

    private String resolveTargetModel(RequestStatsContext context) {
        if (context.getFinalTargetModel() != null) {
            return context.getFinalTargetModel();
        }
        return context.getRouteResult() != null ? context.getRouteResult().getTargetModel() : null;
    }

    private String resolveProviderCode(RequestStatsContext context) {
        if (context.getFinalProviderCode() != null) {
            return context.getFinalProviderCode();
        }
        return context.getRouteResult() != null ? context.getRouteResult().getProviderName() : null;
    }

    private String resolveProviderType(RequestStatsContext context) {
        if (context.getFinalProviderType() != null) {
            return context.getFinalProviderType();
        }
        return context.getRouteResult() != null ? context.getRouteResult().getProviderType().name() : null;
    }

    private int nullToZero(Integer value) {
        return value != null ? value : 0;
    }

    private Integer safeLongToInt(Long value) {
        if (value == null || value < 0) {
            return null;
        }
        if (value > Integer.MAX_VALUE) {
            log.warn("[请求统计] firstTokenLatencyMs 超出 Integer 范围，截断为 MAX_VALUE: {}ms", value);
            return Integer.MAX_VALUE;
        }
        return value.intValue();
    }

    /**
     * 优雅停机：通知后台线程停止等待并阻塞等待队列剩余数据全部刷盘完成（最多 10 秒）。
     */
    @PreDestroy
    public void shutdown() {
        log.info("[请求统计] 优雅停机，等待剩余 {} 条统计数据刷盘...", queue.size());
        running.set(false);
        Thread worker = this.flushWorker;
        if (worker != null && worker.isAlive()) {
            worker.interrupt();
            try {
                worker.join(SHUTDOWN_WAIT_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (worker.isAlive()) {
                log.warn("[请求统计] 停机等待超时，仍有 {} 条统计数据未完成刷盘", queue.size());
            } else {
                log.info("[请求统计] 统计数据已全部刷盘完成");
            }
        }
    }
}
