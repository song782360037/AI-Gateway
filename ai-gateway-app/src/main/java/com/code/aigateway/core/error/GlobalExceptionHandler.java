package com.code.aigateway.core.error;

import com.code.aigateway.core.protocol.ProtocolResolver;
import com.code.aigateway.sdk.AiGatewaySdk;
import com.code.aigateway.sdk.error.ErrorCode;
import com.code.aigateway.sdk.error.ProtocolException;
import com.code.aigateway.sdk.protocol.ProtocolAdapter;
import com.code.aigateway.core.stats.RequestStatsCollector;
import com.code.aigateway.core.stats.RequestStatsContext;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.support.WebExchangeBindException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;

import java.util.stream.Collectors;

/**
 * 全局异常处理器
 * <p>
 * 统一处理网关中抛出的异常，根据当前请求的协议类型返回对应格式的错误响应。
 * 通过 ProtocolResolver 解析协议，委托 ProtocolAdapter 构建错误体。
 * </p>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final RequestStatsCollector requestStatsCollector;
    private final AiGatewaySdk sdk;

    /** 将 SDK 参数错误映射回调用方的协议和 HTTP 状态。 */
    @ExceptionHandler(ProtocolException.class)
    public Mono<ResponseEntity<?>> handleProtocolException(ProtocolException ex, ServerWebExchange exchange) {
        return handleGatewayException(new GatewayException(ex.getErrorCode(), ex.getMessage(), ex.getParam()), exchange);
    }

    public GlobalExceptionHandler(RequestStatsCollector requestStatsCollector, AiGatewaySdk sdk) {
        this.requestStatsCollector = requestStatsCollector;
        this.sdk = sdk;
    }

    /**
     * 处理网关业务异常。
     * <p>
     * 对于 SSE/流式响应，如果响应头已经提交，则不能再尝试构造新的 ResponseEntity，
     * 否则会触发 ReadOnlyHttpHeaders/response already committed 异常。
     * </p>
     */
    @ExceptionHandler(GatewayException.class)
    public Mono<ResponseEntity<?>> handleGatewayException(GatewayException ex, ServerWebExchange exchange) {
        collectStats(exchange, ex);
        if (exchange.getResponse().isCommitted()) {
            log.warn("[网关] response already committed, skip gateway error rendering: {}", ex.getMessage());
            return Mono.empty();
        }
        ProtocolAdapter adapter = resolveAdapter(exchange);
        HttpStatusCode status = mapStatus(ex.getErrorCode(), adapter.getProtocolType());
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status);
        if (ex.getRetryAfterSeconds() != null && ex.getRetryAfterSeconds() > 0) {
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.getRetryAfterSeconds()));
        }
        return Mono.just(builder
                .body(adapter.buildError(
                        ex.getMessage(),
                        adapter.mapErrorType(ex.getErrorCode()),
                        ex.getErrorCode().wireCode(),
                        ex.getParam()
                )));
    }

    /**
     * 处理请求参数校验异常
     */
    @ExceptionHandler(WebExchangeBindException.class)
    public Mono<ResponseEntity<?>> handleWebExchangeBindException(WebExchangeBindException ex, ServerWebExchange exchange) {
        collectStats(exchange, ex);
        if (exchange.getResponse().isCommitted()) {
            log.warn("[网关] response already committed, skip validation error rendering: {}", ex.getMessage());
            return Mono.empty();
        }
        String message = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField() + " " + error.getDefaultMessage())
                .collect(Collectors.joining("; "));
        String param = ex.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(fieldError -> fieldError.getField())
                .orElse(null);
        return Mono.just(buildClientError(exchange, message, ErrorCode.INVALID_REQUEST, param));
    }

    /**
     * 处理请求体输入异常
     */
    @ExceptionHandler(ServerWebInputException.class)
    public Mono<ResponseEntity<?>> handleServerWebInputException(ServerWebInputException ex, ServerWebExchange exchange) {
        collectStats(exchange, ex);
        if (exchange.getResponse().isCommitted()) {
            log.warn("[网关] response already committed, skip input error rendering: {}", ex.getMessage());
            return Mono.empty();
        }
        String message = ex.getReason() == null ? "invalid request body" : ex.getReason();
        return Mono.just(buildClientError(exchange, message, ErrorCode.INVALID_REQUEST, null));
    }

    /**
     * 处理约束校验异常
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public Mono<ResponseEntity<?>> handleConstraintViolationException(ConstraintViolationException ex, ServerWebExchange exchange) {
        collectStats(exchange, ex);
        if (exchange.getResponse().isCommitted()) {
            log.warn("[网关] response already committed, skip constraint violation rendering: {}", ex.getMessage());
            return Mono.empty();
        }
        String message = ex.getConstraintViolations().stream()
                .map(violation -> violation.getPropertyPath() + " " + violation.getMessage())
                .collect(Collectors.joining("; "));
        return Mono.just(buildClientError(exchange, message, ErrorCode.INVALID_REQUEST, null));
    }

    /**
     * 处理未知异常
     */
    @ExceptionHandler(Exception.class)
    public Mono<ResponseEntity<?>> handleException(Exception ex, ServerWebExchange exchange) {
        log.error("[网关] unexpected exception", ex);
        collectStats(exchange, ex);
        if (exchange.getResponse().isCommitted()) {
            log.warn("[网关] response already committed, skip internal error rendering: {}", ex.getMessage());
            return Mono.empty();
        }
        ProtocolAdapter adapter = resolveAdapter(exchange);
        return Mono.just(ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(adapter.buildError(
                        "internal server error",
                        adapter.mapErrorType(ErrorCode.INTERNAL_ERROR),
                        ErrorCode.INTERNAL_ERROR.name(),
                        null
                )));
    }

    /**
     * 从 exchange 中取出统计上下文，如果存在则记录失败事件
     */
    private void collectStats(ServerWebExchange exchange, Throwable ex) {
        RequestStatsContext context = exchange.getAttribute(RequestStatsContext.ATTRIBUTE_KEY);
        requestStatsCollector.collectError(context, ex);
    }

    /**
     * 构建客户端错误响应（BAD_REQUEST）
     */
    private ResponseEntity<?> buildClientError(ServerWebExchange exchange, String message, ErrorCode errorCode, String param) {
        ProtocolAdapter adapter = resolveAdapter(exchange);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(adapter.buildError(
                        message,
                        adapter.mapErrorType(errorCode),
                        errorCode.name(),
                        param
                ));
    }

    /**
     * 根据协议类型解析对应的适配器
     */
    private ProtocolAdapter resolveAdapter(ServerWebExchange exchange) {
        com.code.aigateway.sdk.model.ProtocolType protocol = ProtocolResolver.fromExchange(exchange);
        try {
            return sdk.adapter(protocol);
        } catch (java.util.NoSuchElementException e) {
            // 协议类型未注册时降级到 OpenAI Chat 格式，避免异常处理器自身抛异常
            log.warn("[网关] no adapter for protocol: {}, fallback to OPENAI_CHAT", protocol);
            return sdk.adapter(com.code.aigateway.sdk.model.ProtocolType.OPENAI_CHAT);
        }
    }

    private HttpStatusCode mapStatus(ErrorCode errorCode, com.code.aigateway.sdk.model.ProtocolType protocol) {
        return switch (errorCode) {
            case INVALID_REQUEST, MODEL_NOT_FOUND, CAPABILITY_NOT_SUPPORTED,
                 CONTEXT_LENGTH_EXCEEDED, PROVIDER_BAD_REQUEST -> HttpStatus.BAD_REQUEST;
            case PROVIDER_RESOURCE_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case AUTH_FAILED -> HttpStatus.UNAUTHORIZED;
            case RATE_LIMITED, PROVIDER_RATE_LIMIT -> HttpStatus.TOO_MANY_REQUESTS;
            case PROVIDER_OVERLOADED -> protocol == com.code.aigateway.sdk.model.ProtocolType.ANTHROPIC
                    ? HttpStatusCode.valueOf(529) : HttpStatus.SERVICE_UNAVAILABLE;
            case PROVIDER_CIRCUIT_OPEN -> HttpStatus.SERVICE_UNAVAILABLE;
            case PROVIDER_AUTH_ERROR, PROVIDER_NOT_FOUND, PROVIDER_DISABLED,
                 PROVIDER_ERROR, STREAM_PARSE_ERROR, PROVIDER_SERVER_ERROR,
                 PROVIDER_RESPONSE_TOO_LARGE -> HttpStatus.BAD_GATEWAY;
            case PROVIDER_TIMEOUT -> HttpStatus.GATEWAY_TIMEOUT;
            case CONFIG_NOT_FOUND, CONFIG_CONFLICT -> HttpStatus.BAD_REQUEST;
            case CONFIG_CONCURRENT_MODIFIED -> HttpStatus.CONFLICT;
            case CONFIG_REFRESH_FAILED -> HttpStatus.INTERNAL_SERVER_ERROR;
            default -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }
}
