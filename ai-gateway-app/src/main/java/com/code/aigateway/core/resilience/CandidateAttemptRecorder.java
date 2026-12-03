package com.code.aigateway.core.resilience;

import com.code.aigateway.core.router.RouteResult;
import com.code.aigateway.core.stats.RequestStatsContext;
import com.code.aigateway.core.trace.TraceDetails;
import com.code.aigateway.core.trace.TraceDetailsCodec;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/**
 * 候选尝试记录器
 * <p>
 * 从 FailoverStrategy 中提取，专门管理故障转移过程中的链路追踪详情
 * （TraceDetails）的创建、记录、更新和序列化。
 * </p>
 */
@Slf4j
class CandidateAttemptRecorder {

    private final RequestStatsContext context;
    private final TraceDetails traceDetails;

    CandidateAttemptRecorder(RequestStatsContext context) {
        this.context = context;
        this.traceDetails = createOrGet();
    }

    TraceDetails traceDetails() {
        return traceDetails;
    }

    /** 开始尝试某个候选前清空单候选事件缓冲区 */
    void beginAttempt() {
        if (context != null) {
            context.resetCurrentAttemptEvents();
        }
    }

    /** 记录候选尝试 */
    void record(int index, RouteResult candidate, String status,
                String errorMessage, Integer httpStatus, String errorType,
                int retryCount, Long attemptStart,
                TraceDetails.CircuitBreakerInfo circuitBreaker,
                TraceDetails.FailoverDecision failoverDecision) {
        if (traceDetails == null) return;
        TraceDetails.CandidateAttempt attempt = buildAttempt(
                index, candidate, status, errorMessage, httpStatus, errorType,
                retryCount, attemptStart, circuitBreaker, failoverDecision);
        traceDetails.addCandidateAttempt(attempt);
    }

    /** 更新或新增候选尝试记录 */
    void upsert(int index, RouteResult candidate, String status,
                String errorMessage, Integer httpStatus, String errorType,
                int retryCount, Long attemptStart,
                TraceDetails.CircuitBreakerInfo circuitBreaker,
                TraceDetails.FailoverDecision failoverDecision) {
        if (traceDetails == null) return;
        TraceDetails.CandidateAttempt existing = traceDetails.findCandidateAttempt(index);
        if (existing == null) {
            record(index, candidate, status, errorMessage, httpStatus, errorType,
                    retryCount, attemptStart, circuitBreaker, failoverDecision);
            return;
        }
        existing.setStatus(status);
        existing.setErrorMessage(errorMessage);
        existing.setHttpStatus(httpStatus);
        existing.setErrorType(errorType);
        existing.setRetryCount(retryCount);
        if (attemptStart != null) {
            existing.setAttemptStartTime(attemptStart);
            existing.setDurationMs(Math.max(0L, System.currentTimeMillis() - attemptStart));
        }
        if (circuitBreaker != null) {
            existing.setCircuitBreaker(circuitBreaker);
        }
        if (failoverDecision != null) {
            existing.setFailoverDecision(failoverDecision);
        }
        attachRuntimeEvents(existing);
    }

    /** 完成追踪详情汇总并刷新 JSON */
    void finalize(RouteResult successCandidate) {
        if (traceDetails == null || context == null) return;
        if (successCandidate != null) {
            traceDetails.setFinalProviderCode(successCandidate.getProviderName());
            traceDetails.setFinalTargetModel(successCandidate.getTargetModel());
        }
        traceDetails.setTotalAttempts(context.getAttemptCount());
        traceDetails.setTotalFailovers(context.getFailoverCount());
        traceDetails.setTotalRetries(context.getRetryCount());
        traceDetails.setCircuitOpenSkippedCount(context.getCircuitOpenSkippedCount());
        try {
            context.setTraceDetailsJson(TraceDetailsCodec.toJson(traceDetails.toLogSnapshot()));
        } catch (Exception e) {
            log.warn("[故障转移] 序列化链路追踪详情失败, correlationId={}", context.getCorrelationId(), e);
        }
    }

    int retryCount() {
        return context == null ? 0 : context.getRetryCount();
    }

    int retryDelta(int retryStart) {
        return Math.max(0, retryCount() - retryStart);
    }

    // ===================== 私有方法 =====================

    private TraceDetails createOrGet() {
        if (context == null) return new TraceDetails();
        return context.getOrCreateTraceDetails();
    }

    private TraceDetails.CandidateAttempt buildAttempt(int index, RouteResult candidate,
                                                       String status, String errorMessage, Integer httpStatus,
                                                       String errorType, int retryCount, Long attemptStart,
                                                       TraceDetails.CircuitBreakerInfo circuitBreaker,
                                                       TraceDetails.FailoverDecision failoverDecision) {
        TraceDetails.CandidateAttempt attempt = new TraceDetails.CandidateAttempt(
                index, candidate.getProviderName(), candidate.getTargetModel());
        attempt.setProviderType(candidate.getProviderType() != null ? candidate.getProviderType().name() : null);
        attempt.setStatus(status);
        attempt.setErrorMessage(errorMessage);
        attempt.setHttpStatus(httpStatus);
        attempt.setErrorType(errorType);
        attempt.setRetryCount(retryCount);
        attempt.setSelectedKeyMasked(candidate.getUsedApiKeyPrefix());
        attempt.setSelectedKeyRemark(candidate.getUsedApiKeyRemark());
        attempt.setKeySelectionStrategy(candidate.getKeySelectionStrategy() != null
                ? candidate.getKeySelectionStrategy().name() : null);
        attempt.setKeySelectionReason(candidate.getKeySelectionReason());
        attempt.setProtocolTransform(findPlannedTransform(index));
        attempt.setCircuitBreaker(circuitBreaker);
        attempt.setFailoverDecision(failoverDecision);
        if (attemptStart != null) {
            attempt.setAttemptStartTime(attemptStart);
            attempt.setDurationMs(Math.max(0L, System.currentTimeMillis() - attemptStart));
        }
        if (!"CIRCUIT_OPEN".equals(status) && !"SKIPPED".equals(status)) {
            attachRuntimeEvents(attempt);
        }
        return attempt;
    }

    private void attachRuntimeEvents(TraceDetails.CandidateAttempt attempt) {
        if (context == null) {
            return;
        }
        List<TraceDetails.KeyDegradationEvent> degradations = context.snapshotCurrentKeyDegradations();
        if (degradations != null && !degradations.isEmpty()) {
            attempt.setKeyDegradations(degradations);
        }
        List<TraceDetails.RetryEvent> retries = context.snapshotCurrentRetryEvents();
        if (retries != null && !retries.isEmpty()) {
            attempt.setRetryEvents(retries);
        }
    }

    private TraceDetails.ProtocolTransformInfo findPlannedTransform(int index) {
        if (traceDetails == null || traceDetails.getRouteDecision() == null) {
            return null;
        }
        List<TraceDetails.PlannedCandidate> planned = traceDetails.getRouteDecision().getSelectedCandidates();
        if (planned == null || index < 0 || index >= planned.size()) {
            return null;
        }
        return planned.get(index).getProtocolTransform();
    }
}
