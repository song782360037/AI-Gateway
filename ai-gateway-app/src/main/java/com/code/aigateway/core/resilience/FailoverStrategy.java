package com.code.aigateway.core.resilience;

import com.code.aigateway.core.error.GatewayException;
import com.code.aigateway.core.router.RouteResult;
import com.code.aigateway.core.stats.RequestStatsContext;
import com.code.aigateway.core.trace.TraceDetails;
import com.code.aigateway.sdk.error.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Provider 故障转移策略，含链路追踪记录。
 * <p>
 * 链路追踪详情管理委托给 {@link CandidateAttemptRecorder}，本类专注于故障转移编排。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FailoverStrategy {

    private final CircuitBreakerManager circuitBreakerManager;

    public <T> Mono<T> executeWithFailover(List<RouteResult> candidates,
                                           Function<RouteResult, Mono<T>> callFunction,
                                           String correlationId) {
        return executeWithFailover(candidates, callFunction, correlationId, null);
    }

    public <T> Mono<T> executeWithFailover(List<RouteResult> candidates,
                                           Function<RouteResult, Mono<T>> callFunction,
                                           String correlationId,
                                           RequestStatsContext context) {
        if (candidates == null || candidates.isEmpty()) {
            markTerminalStage(context, "ROUTING");
            return Mono.error(new GatewayException(ErrorCode.PROVIDER_NOT_FOUND, "no route candidates available"));
        }

        CandidateAttemptRecorder recorder = new CandidateAttemptRecorder(context);

        if (candidates.size() == 1) {
            if (context != null) context.incrementAttemptCount();
            return wrapSingleCandidateMono(callFunction, candidates.get(0), recorder, context);
        }

        final List<CandidateError> candidateErrors = Collections.synchronizedList(new ArrayList<>());

        Mono<T> chain = Mono.empty();
        for (int i = 0; i < candidates.size(); i++) {
            RouteResult candidate = candidates.get(i);
            RouteResult nextCandidate = (i + 1 < candidates.size()) ? candidates.get(i + 1) : null;
            final int index = i;
            chain = chain.switchIfEmpty(Mono.defer(() -> {
                if (context != null) context.incrementAttemptCount();
                if (circuitBreakerManager.isCircuitOpen(candidate.getProviderName(), candidate.getTargetModel())) {
                    TraceDetails.CircuitBreakerInfo cbInfo = getCircuitDiagnosticsSafe(candidate);
                    String circuitMsg = cbInfo != null && cbInfo.getTriggerReason() != null
                            ? cbInfo.getTriggerReason() : "circuit-open";
                    log.warn("[故障转移] provider={}, model={} 熔断已打开, correlationId={}",
                            candidate.getProviderName(), candidate.getTargetModel(), correlationId);
                    candidateErrors.add(new CandidateError(candidate.getProviderName(), candidate.getTargetModel(), "circuit-open", null));
                    TraceDetails.FailoverDecision decision = buildCircuitOpenDecision(nextCandidate);
                    recorder.record(index, candidate, "CIRCUIT_OPEN", circuitMsg, null, "CIRCUIT_OPEN", 0, null, cbInfo, decision);
                    if (context != null) {
                        context.incrementCircuitOpenSkippedCount();
                        markTerminalStage(context, "FAILOVER");
                    }
                    return Mono.empty();
                }
                log.debug("[故障转移] 尝试候选 #{}: provider={}, model={}, correlationId={}",
                        index, candidate.getProviderName(), candidate.getTargetModel(), correlationId);
                recorder.beginAttempt();
                long attemptStart = System.currentTimeMillis();
                int retryStart = recorder.retryCount();
                // 用 Mono.defer 包裹 callFunction，确保同步异常被转为响应式 error，
                // 否则 onErrorResume 不会被挂上，导致异常穿透 failover 链
                return Mono.defer(() -> callFunction.apply(candidate))
                        .doOnNext(result -> {
                            if (index > 0) {
                                log.info("[故障转移] 候选 #{} 成功, provider={}, correlationId={}",
                                        index, candidate.getProviderName(), correlationId);
                            }
                            recorder.record(index, candidate, "SUCCESS", null, null, null,
                                    recorder.retryDelta(retryStart), attemptStart,
                                    getCircuitDiagnosticsSafe(candidate),
                                    TraceDetails.FailoverDecision.builder()
                                            .action("NONE")
                                            .reason(index > 0 ? "Failover 降级至此候选后调用成功" : "首选候选调用成功")
                                            .build());
                            recorder.finalize(candidate);
                        })
                        .onErrorResume(ex -> {
                            TraceDetails.CircuitBreakerInfo cbInfo = getCircuitDiagnosticsSafe(candidate);
                            if (shouldSkipFailover(ex)) {
                                markTerminalStage(context, "UPSTREAM");
                                recorder.record(index, candidate, "FAILED",
                                        extractErrorMessage(ex), extractHttpStatus(ex), extractErrorType(ex),
                                        recorder.retryDelta(retryStart), attemptStart,
                                        cbInfo, buildFastFailDecision(ex));
                                recorder.finalize(null);
                                return Mono.error(ex);
                            }
                            log.warn("[故障转移] 候选 #{} 失败: provider={}, error={}, correlationId={}",
                                    index, candidate.getProviderName(), ex.getMessage(), correlationId);
                            candidateErrors.add(candidateError(candidate, ex));
                            TraceDetails.FailoverDecision decision = buildFailoverSwitchDecision(ex, nextCandidate, context);
                            recorder.upsert(index, candidate, "FAILED",
                                    extractErrorMessage(ex), extractHttpStatus(ex), extractErrorType(ex),
                                    recorder.retryDelta(retryStart), attemptStart, cbInfo, decision);
                            if (context != null) {
                                context.incrementFailoverCount();
                                markTerminalStage(context, "FAILOVER");
                            }
                            return Mono.empty();
                        });
            }));
        }

        return chain.switchIfEmpty(Mono.error(() -> {
            recorder.finalize(null);
            return buildAllFailedException(candidateErrors, correlationId, context);
        }));
    }

    public <T> Flux<T> executeStreamWithFailover(List<RouteResult> candidates,
                                                 Function<RouteResult, Flux<T>> callFunction,
                                                 String correlationId) {
        return executeStreamWithFailover(candidates, callFunction, correlationId, null);
    }

    public <T> Flux<T> executeStreamWithFailover(List<RouteResult> candidates,
                                                 Function<RouteResult, Flux<T>> callFunction,
                                                 String correlationId,
                                                 RequestStatsContext context) {
        if (candidates == null || candidates.isEmpty()) {
            markTerminalStage(context, "ROUTING");
            return Flux.error(new GatewayException(ErrorCode.PROVIDER_NOT_FOUND, "no route candidates available"));
        }

        CandidateAttemptRecorder recorder = new CandidateAttemptRecorder(context);

        if (candidates.size() == 1) {
            if (context != null) context.incrementAttemptCount();
            return executeStreamCandidate(callFunction, candidates.get(0), null, 0, recorder, context,
                    new ArrayList<>(), correlationId, false);
        }

        final List<CandidateError> candidateErrors = Collections.synchronizedList(new ArrayList<>());

        Flux<T> chain = Flux.empty();
        for (int i = 0; i < candidates.size(); i++) {
            RouteResult candidate = candidates.get(i);
            RouteResult nextCandidate = (i + 1 < candidates.size()) ? candidates.get(i + 1) : null;
            final int index = i;
            chain = chain.switchIfEmpty(Flux.defer(() -> {
                if (context != null) context.incrementAttemptCount();
                return executeStreamCandidate(callFunction, candidate, nextCandidate, index, recorder, context,
                        candidateErrors, correlationId, true);
            }));
        }

        return chain.switchIfEmpty(Flux.error(() -> {
            recorder.finalize(null);
            return buildAllFailedException(candidateErrors, correlationId, context);
        }));
    }

    // ===================== 单候选调用 =====================

    private <T> Flux<T> executeStreamCandidate(Function<RouteResult, Flux<T>> callFunction,
                                               RouteResult candidate,
                                               RouteResult nextCandidate,
                                               int index,
                                               CandidateAttemptRecorder recorder,
                                               RequestStatsContext context,
                                               List<CandidateError> candidateErrors,
                                               String correlationId, boolean allowFailover) {
        if (circuitBreakerManager.isCircuitOpen(candidate.getProviderName(), candidate.getTargetModel())) {
            TraceDetails.CircuitBreakerInfo cbInfo = getCircuitDiagnosticsSafe(candidate);
            String circuitMsg = cbInfo != null && cbInfo.getTriggerReason() != null
                    ? cbInfo.getTriggerReason() : "circuit-open";
            log.warn("[故障转移-流式] provider={}, model={} 熔断已打开, correlationId={}",
                    candidate.getProviderName(), candidate.getTargetModel(), correlationId);
            candidateErrors.add(new CandidateError(candidate.getProviderName(), candidate.getTargetModel(), "circuit-open", null));
            TraceDetails.FailoverDecision decision = allowFailover
                    ? buildCircuitOpenDecision(nextCandidate)
                    : TraceDetails.FailoverDecision.builder()
                            .action("ALL_FAILED")
                            .reason("唯一候选熔断已打开，无其他备用通道可降级")
                            .build();
            recorder.record(index, candidate, "CIRCUIT_OPEN", circuitMsg, null, "CIRCUIT_OPEN", 0, null, cbInfo, decision);
            if (context != null) {
                context.incrementCircuitOpenSkippedCount();
                markTerminalStage(context, "FAILOVER");
            }
            if (!allowFailover) {
                recorder.finalize(null);
            }
            return allowFailover ? Flux.empty() : Flux.error(new GatewayException(ErrorCode.PROVIDER_CIRCUIT_OPEN, "provider circuit is open"));
        }

        recorder.beginAttempt();
        long attemptStart = System.currentTimeMillis();
        int retryStart = recorder.retryCount();
        AtomicBoolean emitted = new AtomicBoolean(false);
        // 用 Flux.defer 包裹 callFunction，确保同步异常被转为响应式 error，
        // 否则 onErrorResume 不会被挂上，导致异常穿透 failover 链
        return Flux.defer(() -> callFunction.apply(candidate))
                .doOnNext(ignored -> {
                    if (emitted.compareAndSet(false, true)) {
                        recorder.record(index, candidate, "STREAMING", null, null, null,
                                recorder.retryDelta(retryStart), attemptStart,
                                getCircuitDiagnosticsSafe(candidate), null);
                        recorder.finalize(candidate);
                    }
                })
                .doOnComplete(() -> {
                    recorder.upsert(index, candidate, "SUCCESS", null, null, null,
                            recorder.retryDelta(retryStart), attemptStart,
                            getCircuitDiagnosticsSafe(candidate),
                            TraceDetails.FailoverDecision.builder()
                                    .action("NONE")
                                    .reason(index > 0 ? "Failover 降级至此候选后流式完成" : "首选候选流式完成")
                                    .build());
                    recorder.finalize(candidate);
                })
                .onErrorResume(ex -> {
                    TraceDetails.CircuitBreakerInfo cbInfo = getCircuitDiagnosticsSafe(candidate);
                    if (emitted.get()) {
                        markTerminalStage(context, "STREAMING");
                        recorder.upsert(index, candidate, "STREAMING",
                                extractErrorMessage(ex), extractHttpStatus(ex), extractErrorType(ex),
                                recorder.retryDelta(retryStart), attemptStart,
                                cbInfo,
                                TraceDetails.FailoverDecision.builder()
                                        .action("STREAM_ABORT")
                                        .reason("流式响应已发出首个 Token，禁止重试与跨通道 Failover，避免向客户端输出重复或拼接内容")
                                        .build());
                        recorder.finalize(candidate);
                        return Flux.error(ex);
                    }
                    if (shouldSkipFailover(ex) || !allowFailover) {
                        markTerminalStage(context, "UPSTREAM");
                        TraceDetails.FailoverDecision decision = shouldSkipFailover(ex)
                                ? buildFastFailDecision(ex)
                                : TraceDetails.FailoverDecision.builder()
                                        .action("ALL_FAILED")
                                        .reason("仅 1 个可用候选，失败后无备用通道可切换")
                                        .build();
                        recorder.upsert(index, candidate, "FAILED",
                                extractErrorMessage(ex), extractHttpStatus(ex), extractErrorType(ex),
                                recorder.retryDelta(retryStart), attemptStart, cbInfo, decision);
                        recorder.finalize(null);
                        return Flux.error(ex);
                    }
                    log.warn("[故障转移-流式] 候选 #{} 失败: provider={}, model={}, error={}, correlationId={}",
                            index, candidate.getProviderName(), candidate.getTargetModel(), ex.getMessage(), correlationId);
                    candidateErrors.add(candidateError(candidate, ex));
                    recorder.upsert(index, candidate, "FAILED",
                            extractErrorMessage(ex), extractHttpStatus(ex), extractErrorType(ex),
                            recorder.retryDelta(retryStart), attemptStart,
                            cbInfo, buildFailoverSwitchDecision(ex, nextCandidate, context));
                    if (context != null) {
                        context.incrementFailoverCount();
                        markTerminalStage(context, "FAILOVER");
                    }
                    return Flux.empty();
                });
    }

    private <T> Mono<T> wrapSingleCandidateMono(Function<RouteResult, Mono<T>> callFunction,
                                                 RouteResult candidate,
                                                 CandidateAttemptRecorder recorder,
                                                 RequestStatsContext context) {
        // 单候选非流式同样检查熔断状态，与多候选/流式分支保持一致，避免漏记 circuitOpenSkippedCount 及误报 502
        if (circuitBreakerManager.isCircuitOpen(candidate.getProviderName(), candidate.getTargetModel())) {
            TraceDetails.CircuitBreakerInfo cbInfo = getCircuitDiagnosticsSafe(candidate);
            String circuitMsg = cbInfo != null && cbInfo.getTriggerReason() != null
                    ? cbInfo.getTriggerReason() : "circuit-open";
            TraceDetails.FailoverDecision decision = TraceDetails.FailoverDecision.builder()
                    .action("ALL_FAILED")
                    .reason("唯一候选熔断已打开，无其他备用通道可降级")
                    .build();
            recorder.record(0, candidate, "CIRCUIT_OPEN", circuitMsg, null, "CIRCUIT_OPEN", 0, null, cbInfo, decision);
            if (context != null) {
                context.incrementCircuitOpenSkippedCount();
                markTerminalStage(context, "FAILOVER");
            }
            recorder.finalize(null);
            return Mono.error(new GatewayException(ErrorCode.PROVIDER_CIRCUIT_OPEN, "provider circuit is open"));
        }

        recorder.beginAttempt();
        long attemptStart = System.currentTimeMillis();
        int retryStart = recorder.retryCount();
        // 用 Mono.defer 包裹，确保同步异常被转为响应式 error
        return Mono.defer(() -> callFunction.apply(candidate))
                .doOnNext(result -> recorder.record(0, candidate, "SUCCESS", null, null, null,
                        recorder.retryDelta(retryStart), attemptStart,
                        getCircuitDiagnosticsSafe(candidate),
                        TraceDetails.FailoverDecision.builder()
                                .action("NONE")
                                .reason("唯一候选调用成功")
                                .build()))
                .doOnError(ex -> {
                    TraceDetails.FailoverDecision decision = shouldSkipFailover(ex)
                            ? buildFastFailDecision(ex)
                            : TraceDetails.FailoverDecision.builder()
                                    .action("ALL_FAILED")
                                    .reason("仅 1 个可用候选，失败后无备用通道可切换")
                                    .build();
                    recorder.record(0, candidate, "FAILED",
                            extractErrorMessage(ex), extractHttpStatus(ex), extractErrorType(ex),
                            recorder.retryDelta(retryStart), attemptStart,
                            getCircuitDiagnosticsSafe(candidate), decision);
                })
                .doFinally(signalType -> {
                    if (signalType == SignalType.ON_COMPLETE) {
                        recorder.finalize(candidate);
                    } else {
                        recorder.finalize(null);
                    }
                });
    }

    // ===================== 诊断与决策说明 =====================

    private TraceDetails.CircuitBreakerInfo getCircuitDiagnosticsSafe(RouteResult candidate) {
        if (candidate == null || candidate.getProviderName() == null) {
            return null;
        }
        try {
            return circuitBreakerManager.getDiagnostics(candidate.getProviderName(), candidate.getTargetModel());
        } catch (Exception ignored) {
            return null;
        }
    }

    private TraceDetails.FailoverDecision buildCircuitOpenDecision(RouteResult nextCandidate) {
        if (nextCandidate != null) {
            return TraceDetails.FailoverDecision.builder()
                    .action("SWITCH_NEXT")
                    .reason("当前候选熔断器处于 OPEN 状态，跳过调用并切换至下一候选")
                    .nextProviderCode(nextCandidate.getProviderName())
                    .nextTargetModel(nextCandidate.getTargetModel())
                    .build();
        }
        return TraceDetails.FailoverDecision.builder()
                .action("ALL_FAILED")
                .reason("当前候选熔断器处于 OPEN 状态，且已无更多备用候选")
                .build();
    }

    private TraceDetails.FailoverDecision buildFastFailDecision(Throwable ex) {
        String reason = "命中不可降级错误，快速失败并中止后续 Failover";
        if (ex instanceof GatewayException gwEx && gwEx.getErrorCode() != null) {
            reason = switch (gwEx.getErrorCode()) {
                case PROVIDER_AUTH_ERROR -> "上游认证/权限失败（401/403），属于配置类错误，按策略快速失败不触发 Failover";
                case INVALID_REQUEST, PROVIDER_BAD_REQUEST -> "请求参数不被上游接受（400/422），按策略快速失败不触发 Failover";
                case PROVIDER_RESOURCE_NOT_FOUND -> "上游模型或资源不存在（404），按策略快速失败不触发 Failover";
                case PROVIDER_RESPONSE_TOO_LARGE -> "上游响应体超出解码上限，按策略快速失败不触发 Failover";
                default -> reason;
            };
        }
        return TraceDetails.FailoverDecision.builder()
                .action("FAST_FAIL")
                .reason(reason)
                .build();
    }

    private TraceDetails.FailoverDecision buildFailoverSwitchDecision(Throwable ex,
                                                                      RouteResult nextCandidate,
                                                                      RequestStatsContext context) {
        String causeDesc = describeFailoverCause(ex, context);
        if (nextCandidate != null) {
            return TraceDetails.FailoverDecision.builder()
                    .action("SWITCH_NEXT")
                    .reason(causeDesc + "，触发跨通道 Failover 切换下一候选")
                    .nextProviderCode(nextCandidate.getProviderName())
                    .nextTargetModel(nextCandidate.getTargetModel())
                    .build();
        }
        return TraceDetails.FailoverDecision.builder()
                .action("ALL_FAILED")
                .reason(causeDesc + "，且所有候选均已耗尽")
                .build();
    }

    private String describeFailoverCause(Throwable ex, RequestStatsContext context) {
        boolean hadKeyDeg = context != null && context.snapshotCurrentKeyDegradations() != null;
        boolean hadRetry = context != null && context.snapshotCurrentRetryEvents() != null;
        if (ex instanceof GatewayException gwEx && gwEx.getErrorCode() != null) {
            return switch (gwEx.getErrorCode()) {
                case PROVIDER_RATE_LIMIT -> hadKeyDeg
                        ? "上游 429 限流且同通道备用 Key 降级已耗尽"
                        : "上游返回 429 限流";
                case PROVIDER_SERVER_ERROR -> hadRetry
                        ? "上游 5xx 服务错误且指数退避重试已耗尽"
                        : "上游返回 5xx 服务错误";
                case PROVIDER_TIMEOUT -> hadRetry
                        ? "上游请求超时且指数退避重试已耗尽"
                        : "上游请求超时";
                case PROVIDER_OVERLOADED -> "上游服务过载（529/overloaded_error），切换备用候选";
                case CONTEXT_LENGTH_EXCEEDED -> "输入超出当前模型上下文窗口，尝试更大容量的备用候选";
                case PROVIDER_CIRCUIT_OPEN -> "调用过程中熔断器打开";
                default -> "上游调用异常（" + gwEx.getErrorCode().name() + "）";
            };
        }
        return "上游调用异常";
    }

    // ===================== 错误处理 =====================

    public static boolean isNonFailoverError(ErrorCode code) {
        return code == ErrorCode.PROVIDER_AUTH_ERROR
                || code == ErrorCode.INVALID_REQUEST
                || code == ErrorCode.PROVIDER_BAD_REQUEST
                || code == ErrorCode.PROVIDER_RESPONSE_TOO_LARGE
                || code == ErrorCode.PROVIDER_RESOURCE_NOT_FOUND;
    }

    private boolean shouldSkipFailover(Throwable ex) {
        if (ex instanceof GatewayException gwEx) {
            return isNonFailoverError(gwEx.getErrorCode());
        }
        return false;
    }

    private String extractErrorMessage(Throwable ex) {
        if (ex instanceof GatewayException gwEx) {
            StringBuilder sb = new StringBuilder(ex.getMessage());
            if (gwEx.getUpstreamHttpStatus() != null) sb.append(" (HTTP ").append(gwEx.getUpstreamHttpStatus()).append(")");
            if (gwEx.getUpstreamErrorType() != null) sb.append(" [").append(gwEx.getUpstreamErrorType()).append("]");
            return sb.toString();
        }
        return ex.getMessage();
    }

    private Integer extractHttpStatus(Throwable ex) {
        if (ex instanceof GatewayException gwEx) {
            Integer status = gwEx.getUpstreamHttpStatus();
            return (status != null && status > 0) ? status : null;
        }
        return null;
    }

    private String extractErrorType(Throwable ex) {
        if (ex instanceof GatewayException gwEx) return gwEx.getUpstreamErrorType();
        return null;
    }

    private GatewayException buildAllFailedException(List<CandidateError> candidateErrors,
                                                     String correlationId, RequestStatsContext context) {
        markTerminalStage(context, "FAILOVER");
        if (candidateErrors.isEmpty()) {
            return new GatewayException(ErrorCode.PROVIDER_CIRCUIT_OPEN, "all providers are circuit-open or unavailable");
        }
        if (candidateErrors.stream().allMatch(error -> error.actionableFailure() != null)
                && candidateErrors.stream().map(error -> error.actionableFailure().getErrorCode()).distinct().count() == 1) {
            return candidateErrors.get(0).actionableFailure();
        }
        String details = candidateErrors.stream()
                .map(e -> e.provider() + "/" + e.model() + ": " + e.error())
                .collect(Collectors.joining("; "));
        log.error("[故障转移] 所有候选均失败, correlationId={}, 详情: {}", correlationId, details);
        return new GatewayException(ErrorCode.PROVIDER_CIRCUIT_OPEN, "all providers failed — " + details);
    }

    private void markTerminalStage(RequestStatsContext context, String terminalStage) {
        if (context != null) context.setTerminalStage(terminalStage);
    }

    /** Preserve a shared actionable cause once every eligible route has failed. */
    private CandidateError candidateError(RouteResult route, Throwable error) {
        GatewayException actionable = error instanceof GatewayException ge
                && (ge.getErrorCode() == ErrorCode.CONTEXT_LENGTH_EXCEEDED || "invalid_tool_arguments".equals(ge.getUpstreamErrorType())) ? ge : null;
        return new CandidateError(route.getProviderName(), route.getTargetModel(), extractErrorMessage(error), actionable);
    }

    private record CandidateError(String provider, String model, String error, GatewayException actionableFailure) {}
}
