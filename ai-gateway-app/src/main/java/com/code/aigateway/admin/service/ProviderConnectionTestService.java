package com.code.aigateway.admin.service;

import com.code.aigateway.admin.mapper.ProviderConfigMapper;
import com.code.aigateway.admin.mapper.ProviderApiKeyMapper;
import com.code.aigateway.admin.model.dataobject.ProviderApiKeyDO;
import com.code.aigateway.admin.model.dataobject.ProviderConfigDO;
import com.code.aigateway.admin.model.rsp.ConnectionTestResult;
import com.code.aigateway.infra.crypto.ApiKeyEncryptor;
import com.code.aigateway.provider.ProviderType;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.net.ConnectException;
import java.nio.channels.ClosedChannelException;
import java.time.Duration;
import java.util.concurrent.TimeoutException;

/**
 * 提供商连接测试服务
 * <p>
 * 根据 ProviderType 构造轻量级验证请求，确认服务可达性和凭证有效性。
 * <ul>
 *   <li>OpenAI / OpenAI Responses — GET /v1/models（零消耗，验证连通性 + 认证）</li>
 *   <li>Anthropic — POST /v1/messages（最小化请求，max_tokens=1）</li>
 *   <li>Gemini — GET /v1beta/models（x-goog-api-key 请求头，零消耗，验证连通性 + 认证）</li>
 * </ul>
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProviderConnectionTestService {

    /** 连接测试专用超时，不宜过长 */
    private static final int TEST_TIMEOUT_SECONDS = 10;

    /** 最近一次 loadTestContext 返回 null 的原因（ThreadLocal 隔离，避免并发串扰） */
    private final ThreadLocal<String> lastLoadFailureReason = new ThreadLocal<>();

    private final ProviderConfigMapper providerConfigMapper;
    private final ProviderApiKeyMapper providerApiKeyMapper;
    private final ApiKeyEncryptor apiKeyEncryptor;
    private final WebClient.Builder webClientBuilder;

    @Autowired(required = false)
    private ReactorClientHttpConnector clientHttpConnector;

    /** 构建独立隔离的 WebClient，绝不修改共享的 webClientBuilder 实例 */
    private WebClient buildIsolatedClient(String baseUrl) {
        WebClient.Builder cloned = webClientBuilder.clone().baseUrl(baseUrl);
        if (clientHttpConnector != null) {
            cloned.clientConnector(clientHttpConnector);
        }
        return cloned.build();
    }

    /**
     * 加载提供商配置并解密 API Key（阻塞操作，调用方需切线程）
     *
     * @param providerId 提供商配置主键
     * @return 加载结果，配置不存在或（API Key 模式下）无可用 Key 时返回 null（通过 {@link #getLoadFailureReason()} 获取原因）
     */
    public TestContext loadTestContext(Long providerId) {
        return loadContext(providerConfigMapper.selectById(providerId), "连接测试");
    }

    /**
     * 获取最近一次 loadTestContext 返回 null 的原因
     */
    public String getLoadFailureReason() {
        return lastLoadFailureReason.get();
    }

    /**
     * 根据提供商编码加载测试上下文（阻塞操作，调用方需切线程）
     *
     * @param providerCode 提供商业务编码
     * @return 加载结果，配置不存在或无可用 Key 时返回 null
     */
    public TestContext loadTestContextByProviderCode(String providerCode) {
        return loadContext(providerConfigMapper.selectByProviderCode(providerCode), "上游模型查询");
    }

    /**
     * 公共加载逻辑：从 ProviderConfigDO 构建 TestContext（解密 API Key）
     */
    private TestContext loadContext(ProviderConfigDO config, String scene) {
        lastLoadFailureReason.remove();
        if (config == null) {
            lastLoadFailureReason.set("提供商配置不存在");
            return null;
        }
        List<ProviderApiKeyDO> keys = providerApiKeyMapper.selectEnabledByProviderCode(config.getProviderCode());
        if (keys.isEmpty() && !config.isNoAuth()) {
            lastLoadFailureReason.set("提供商 " + config.getProviderCode() + " 无可用 API Key，请添加并启用至少一个 Key");
            log.warn("[{}] Provider {} 无可用 API Key", scene, config.getProviderCode());
            return null;
        }
        // 无需 Key 的 Provider 不携带认证头（如本地 Ollama），以空 Key 构建上下文
        String apiKey = keys.isEmpty()
                ? ""
                : apiKeyEncryptor.decrypt(keys.get(0).getApiKeyIv(), keys.get(0).getApiKeyCiphertext());
        ProviderType providerType = ProviderType.valueOf(config.getProviderType());
        return new TestContext(config.getProviderCode(), providerType, trimTrailingSlash(config.getBaseUrl()), apiKey);
    }

    /**
     * 查询上游提供商的模型列表（纯响应式，无阻塞操作）
     * <p>
     * 统一调用上游 /v1/models 接口获取可用模型列表并按字母排序返回。
     * 所有 Provider 类型（含 Anthropic/Gemini 代理）均走同一接口。
     * </p>
     *
     * @param ctx 加载的测试上下文
     * @return 模型标识列表
     */
    public Mono<List<String>> fetchUpstreamModels(TestContext ctx) {
        return fetchOpenAiModels(ctx.baseUrl(), ctx.apiKey());
    }

    /**
     * 从 OpenAI 兼容接口获取模型列表：GET /v1/models
     * 解析响应体中 data[].id 字段
     */
    private Mono<List<String>> fetchOpenAiModels(String baseUrl, String apiKey) {
        WebClient.RequestHeadersSpec<?> request = buildIsolatedClient(baseUrl)
                .get()
                .uri("/v1/models")
                .accept(MediaType.APPLICATION_JSON);
        return withAuthHeader(request, apiKey)
                .retrieve()
                .bodyToMono(JsonNode.class)
                .timeout(Duration.ofSeconds(TEST_TIMEOUT_SECONDS))
                .map(json -> {
                    List<String> models = new ArrayList<>();
                    JsonNode data = json.path("data");
                    if (data.isArray()) {
                        for (JsonNode item : data) {
                            String id = item.path("id").asText(null);
                            if (id != null && !id.isBlank()) {
                                models.add(id);
                            }
                        }
                    }
                    Collections.sort(models);
                    log.info("[上游模型查询] OpenAI 返回 {} 个模型", models.size());
                    return models;
                });
    }

    /**
     * 执行连接测试（纯响应式，无阻塞操作）
     *
     * @param ctx 加载的测试上下文
     * @return 测试结果
     */
    public Mono<ConnectionTestResult> executeTest(TestContext ctx) {
        return doExecuteTest(ctx.type(), ctx.baseUrl(), ctx.apiKey())
                .doOnNext(result -> log.info("[连接测试] 提供商: {}, 类型: {}, 结果: {}, 延迟: {}ms",
                        ctx.providerCode(), ctx.type(),
                        result.isSuccess() ? "成功" : "失败",
                        result.getLatencyMs()));
    }

    /**
     * 按协议类型分发测试请求
     */
    private Mono<ConnectionTestResult> doExecuteTest(ProviderType type, String baseUrl, String apiKey) {
        return switch (type) {
            case OPENAI, OPENAI_RESPONSES -> testOpenAi(baseUrl, apiKey);
            case ANTHROPIC -> testAnthropic(baseUrl, apiKey);
            case GEMINI -> testGemini(baseUrl, apiKey);
        };
    }

    /**
     * OpenAI 测试：GET /v1/models
     * <p>仅验证连通性和认证，不消耗 token。</p>
     */
    private Mono<ConnectionTestResult> testOpenAi(String baseUrl, String apiKey) {
        long startMs = System.currentTimeMillis();

        WebClient.RequestHeadersSpec<?> request = buildIsolatedClient(baseUrl)
                .get()
                .uri("/v1/models")
                .accept(MediaType.APPLICATION_JSON);
        return withAuthHeader(request, apiKey)
                .retrieve()
                .toBodilessEntity()
                .timeout(Duration.ofSeconds(TEST_TIMEOUT_SECONDS))
                .map(response -> ConnectionTestResult.builder()
                        .success(true)
                        .latencyMs(System.currentTimeMillis() - startMs)
                        .build())
                .onErrorResume(ex -> Mono.just(buildErrorResult(ex, startMs)));
    }

    /**
     * Anthropic 测试：GET /v1/models（零 token 消耗）
     * <p>Anthropic 官方及主流兼容渠道均提供 GET /v1/models 验证连通性与认证，不消耗任何 token 费用，
     * 也不会因硬编码特定模型下线导致误报不可用。</p>
     */
    private Mono<ConnectionTestResult> testAnthropic(String baseUrl, String apiKey) {
        long startMs = System.currentTimeMillis();

        WebClient.RequestHeadersSpec<?> request = buildIsolatedClient(baseUrl)
                .get()
                .uri("/v1/models")
                .header("anthropic-version", "2023-06-01")
                .accept(MediaType.APPLICATION_JSON);
        return withAuthHeader(request, apiKey, "x-api-key", false)
                .retrieve()
                .toBodilessEntity()
                .timeout(Duration.ofSeconds(TEST_TIMEOUT_SECONDS))
                .map(response -> ConnectionTestResult.builder()
                        .success(true)
                        .latencyMs(System.currentTimeMillis() - startMs)
                        .build())
                .onErrorResume(ex -> Mono.just(buildErrorResult(ex, startMs)));
    }

    /**
     * Gemini 测试：GET /v1beta/models
     * <p>仅验证连通性和认证，不消耗 token。使用 x-goog-api-key 请求头传递凭证，避免 key 暴露在 URL 中。</p>
     */
    private Mono<ConnectionTestResult> testGemini(String baseUrl, String apiKey) {
        long startMs = System.currentTimeMillis();

        WebClient.RequestHeadersSpec<?> request = buildIsolatedClient(baseUrl)
                .get()
                .uri("/v1beta/models")
                .accept(MediaType.APPLICATION_JSON);
        return withAuthHeader(request, apiKey, "x-goog-api-key", false)
                .retrieve()
                .toBodilessEntity()
                .timeout(Duration.ofSeconds(TEST_TIMEOUT_SECONDS))
                .map(response -> ConnectionTestResult.builder()
                        .success(true)
                        .latencyMs(System.currentTimeMillis() - startMs)
                        .build())
                .onErrorResume(ex -> Mono.just(buildErrorResult(ex, startMs)));
    }

    // ==================== 认证头 ====================

    /** 默认 Bearer Token 认证；无需 Key 的 Provider（apiKey 为空）不携带认证头 */
    private WebClient.RequestHeadersSpec<?> withAuthHeader(WebClient.RequestHeadersSpec<?> request, String apiKey) {
        return withAuthHeader(request, apiKey, HttpHeaders.AUTHORIZATION, true);
    }

    /** 按 headerName 设置认证头，apiKey 为空时不设置（兼容无需 Key 的 Provider） */
    private WebClient.RequestHeadersSpec<?> withAuthHeader(WebClient.RequestHeadersSpec<?> request,
                                                           String apiKey, String headerName, boolean bearer) {
        if (apiKey == null || apiKey.isBlank()) {
            return request;
        }
        return request.header(headerName, bearer ? "Bearer " + apiKey : apiKey);
    }

    // ==================== 错误处理 ====================

    /**
     * 将异常分类为用户友好的错误类型和描述
     */
    private ConnectionTestResult buildErrorResult(Throwable ex, long startMs) {
        long latencyMs = System.currentTimeMillis() - startMs;
        String errorType;
        String errorMessage;

        if (isAuthError(ex)) {
            errorType = "AUTH_FAILED";
            errorMessage = "认证失败：API Key 无效或已过期";
        } else if (isRateLimitError(ex)) {
            errorType = "RATE_LIMIT";
            errorMessage = "请求频率超限：上游服务商返回 429 Too Many Requests";
        } else if (isTimeout(ex)) {
            errorType = "TIMEOUT";
            errorMessage = "连接超时：服务商未在 " + TEST_TIMEOUT_SECONDS + " 秒内响应";
        } else if (isNetworkError(ex)) {
            errorType = "NETWORK_ERROR";
            errorMessage = "网络错误：" + resolveNetworkDetail(ex);
        } else if (isServerError(ex)) {
            errorType = "SERVER_ERROR";
            errorMessage = "服务端错误：上游服务商返回 5xx 错误";
        } else {
            errorType = "UNKNOWN";
            errorMessage = "未知错误：" + resolveRootMessage(ex);
        }

        log.warn("[连接测试] 失败, errorType={}, message={}", errorType, errorMessage, ex);
        return ConnectionTestResult.builder()
                .success(false)
                .latencyMs(latencyMs)
                .errorType(errorType)
                .errorMessage(errorMessage)
                .build();
    }

    /**
     * 从异常链中提取有意义的错误描述，避免返回 null
     */
    private String resolveRootMessage(Throwable ex) {
        Throwable cause = ex;
        while (cause != null) {
            if (cause.getMessage() != null && !cause.getMessage().isBlank()) {
                return cause.getMessage();
            }
            cause = cause.getCause();
        }
        return ex.getClass().getSimpleName();
    }

    /**
     * 针对 SSL 握手失败等网络异常，提取更具体的描述
     */
    private String resolveNetworkDetail(Throwable ex) {
        // 检查 suppressed 异常（SSL 握手失败信息在 suppressed 中）
        for (Throwable suppressed : ex.getSuppressed()) {
            if (suppressed instanceof javax.net.ssl.SSLHandshakeException) {
                return "SSL/TLS 握手失败，请检查 Base URL 和网络配置";
            }
        }
        Throwable cause = ex;
        while (cause != null) {
            if (cause instanceof java.net.UnknownHostException) {
                return "DNS 解析失败，请检查 Base URL";
            }
            if (cause instanceof ConnectException) {
                return "连接被拒绝，请检查 Base URL 和端口";
            }
            if (cause instanceof ClosedChannelException) {
                return "连接被对端关闭，可能是 SSL 握手失败或网络中断";
            }
            if (cause instanceof javax.net.ssl.SSLException) {
                return "SSL/TLS 握手失败，请检查 Base URL 和网络配置";
            }
            // 检查 suppressed
            for (Throwable suppressed : cause.getSuppressed()) {
                if (suppressed instanceof javax.net.ssl.SSLHandshakeException) {
                    return "SSL/TLS 握手失败，请检查 Base URL 和网络配置";
                }
            }
            cause = cause.getCause();
        }
        return "无法连接到服务商，请检查 Base URL 和网络配置";
    }

    /** 认证失败：HTTP 401/403 */
    private boolean isAuthError(Throwable ex) {
        if (ex instanceof org.springframework.web.reactive.function.client.WebClientResponseException webEx) {
            int status = webEx.getStatusCode().value();
            return status == 401 || status == 403;
        }
        Throwable cause = ex.getCause();
        while (cause != null) {
            if (cause instanceof org.springframework.web.reactive.function.client.WebClientResponseException webEx) {
                int status = webEx.getStatusCode().value();
                return status == 401 || status == 403;
            }
            cause = cause.getCause();
        }
        return false;
    }

    /** 频率限制：HTTP 429 */
    private boolean isRateLimitError(Throwable ex) {
        if (ex instanceof org.springframework.web.reactive.function.client.WebClientResponseException webEx) {
            return webEx.getStatusCode().value() == 429;
        }
        Throwable cause = ex.getCause();
        while (cause != null) {
            if (cause instanceof org.springframework.web.reactive.function.client.WebClientResponseException webEx) {
                return webEx.getStatusCode().value() == 429;
            }
            cause = cause.getCause();
        }
        return false;
    }

    /** 超时异常 */
    private boolean isTimeout(Throwable ex) {
        if (ex instanceof TimeoutException) return true;
        Throwable cause = ex.getCause();
        while (cause != null) {
            if (cause instanceof TimeoutException) return true;
            cause = cause.getCause();
        }
        return false;
    }

    /**
     * 网络异常：DNS 解析失败、连接拒绝、SSL 握手失败、连接关闭等
     */
    private boolean isNetworkError(Throwable ex) {
        if (matchesNetworkError(ex)) return true;
        Throwable cause = ex.getCause();
        while (cause != null) {
            if (matchesNetworkError(cause)) return true;
            cause = cause.getCause();
        }
        // 检查 suppressed（SSL 握手失败信息在 suppressed 中）
        if (hasSuppressedNetworkError(ex)) return true;
        return false;
    }

    /** 判断单个异常是否为网络异常 */
    private boolean matchesNetworkError(Throwable ex) {
        return ex instanceof ConnectException
                || ex instanceof java.net.UnknownHostException
                || ex instanceof ClosedChannelException
                || ex instanceof javax.net.ssl.SSLException;
    }

    /** 检查异常链中是否有 suppressed 的网络异常 */
    private boolean hasSuppressedNetworkError(Throwable ex) {
        Throwable current = ex;
        while (current != null) {
            for (Throwable suppressed : current.getSuppressed()) {
                if (suppressed instanceof javax.net.ssl.SSLHandshakeException) return true;
                if (suppressed instanceof javax.net.ssl.SSLException) return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /** 服务端错误：HTTP 5xx */
    private boolean isServerError(Throwable ex) {
        if (ex instanceof org.springframework.web.reactive.function.client.WebClientResponseException webEx) {
            return webEx.getStatusCode().is5xxServerError();
        }
        Throwable cause = ex.getCause();
        while (cause != null) {
            if (cause instanceof org.springframework.web.reactive.function.client.WebClientResponseException webEx) {
                return webEx.getStatusCode().is5xxServerError();
            }
            cause = cause.getCause();
        }
        return false;
    }

    /**
     * 连接测试上下文（不可变），承载从数据库加载的配置信息
     */
    public record TestContext(String providerCode, ProviderType type, String baseUrl, String apiKey) {
    }

    private String trimTrailingSlash(String url) {
        if (url == null) return null;
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
