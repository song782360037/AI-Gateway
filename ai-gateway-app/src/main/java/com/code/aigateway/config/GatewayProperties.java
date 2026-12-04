package com.code.aigateway.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 网关配置属性类
 * <p>
 * 用于映射 application.yml 中以 "gateway" 为前缀的配置项，
 * 包含认证、模型别名和提供商配置。
 * </p>
 *
 * @author sst
 */
@Data
@Component
@ConfigurationProperties(prefix = "gateway")
public class GatewayProperties {

    /**
     * 认证配置
     */
    private AuthProperties auth;

    /**
     * 模型别名映射配置
     * <p>
     * key: 别名（用户请求时使用的模型名称）
     * value: 别名属性（映射到实际的提供商和模型）
     * </p>
     */
    private Map<String, ModelAliasProperties> modelAliases;

    /**
     * AI 提供商配置
     * <p>
     * key: 提供商名称（如 openai、anthropic、gemini）
     * value: 提供商的具体配置
     * </p>
     */
    private Map<String, ProviderProperties> providers;

    /**
     * 全局重试配置（流式和非流式统一）
     * <p>
     * 未配置时默认不重试（maxRetries=0）。
     * </p>
     */
    private RetryProperties retry;

    /**
     * 管理后台认证配置
     */
    private AdminAuthProperties adminAuth;

    /**
     * CORS 跨域配置
     */
    private CorsProperties cors;

    /**
     * 限流配置
     */
    private RateLimitProperties rateLimit;

    /**
     * 熔断器配置
     */
    private CircuitBreakerProperties circuitBreaker;

    /**
     * WebClient HTTP 传输层配置（连接池、超时等）
     */
    private HttpClientProperties httpClient = new HttpClientProperties();

    /**
     * 认证配置类
     * <p>
     * API Key 认证基于数据库 api_key_config 表，SHA-256 哈希校验。
     * 此配置仅控制认证开关，不支持 YAML 静态配置 API Key。
     * </p>
     */
    @Data
    public static class AuthProperties {
        /** 是否启用认证，默认启用 */
        private boolean enabled = true;
    }

    /**
     * 模型别名配置类
     * <p>
     * 将用户请求的模型别名映射到实际的提供商和模型名称
     * </p>
     */
    @Data
    public static class ModelAliasProperties {
        /**
         * 提供商名称（如 openai、anthropic）
         */
        private String provider;

        /**
         * 实际的模型名称（如 gpt-4-turbo、claude-3-opus）
         */
        private String model;
    }

    /**
     * 提供商配置类
     * <p>
     * 配置 AI 提供商的连接信息和认证
     * </p>
     */
    @Data
    public static class ProviderProperties {
        /**
         * 是否启用该提供商
         */
        private boolean enabled;

        /**
         * 提供商 API 基础地址
         */
        private String baseUrl;

        /**
         * 提供商 API Key
         */
        private String apiKey;

        /**
         * 请求超时时间（秒），默认 60 秒
         */
        private Integer timeoutSeconds = 60;
    }

    /**
     * 全局重试配置
     * <p>
     * 适用于非流式和流式请求。流式请求仅在首个 token 到达前重试。
     * 默认值仅在 retry 配置段存在但字段缺失时生效；
     * 整个 retry 段不存在时，默认不重试（maxRetries 回退为 0）。
     * </p>
     */
    @Data
    public static class RetryProperties {
        /**
         * 最大重试次数（不含首次请求），默认 3
         */
        private int maxRetries = 3;

        /**
         * 初始退避间隔（毫秒），默认 1000ms
         * <p>
         * 名义间隔 = min(initialIntervalMs * 2^attempt, maxIntervalMs)；
         * Reactor Retry.backoff 默认带 0.5 的随机抖动，实际等待在名义值的 0.5x ~ 1.5x 之间随机。
         * </p>
         */
        private long initialIntervalMs = 1000;

        /**
         * 最大退避间隔（毫秒），默认 30000ms
         */
        private long maxIntervalMs = 30000;
    }

    /**
     * 管理后台认证配置
     */
    @Data
    public static class AdminAuthProperties {
        /**
         * 后台登录会话有效期（天），默认 7 天
         */
        private long sessionTtlDays = 7L;

        /**
         * CSRF Token 签名密钥（Base64 编码，32 字节）
         * <p>
         * 为空时每次启动随机生成，重启后旧 Token 失效；多实例部署时各实例密钥不一致会导致校验失败。
         * 生产环境建议通过环境变量 GATEWAY_ADMIN_CSRF_SIGNING_KEY 设置固定密钥。
         * </p>
         */
        private String csrfSigningKey;

        /**
         * CSRF Cookie 的 SameSite 属性。
         * <p>
         * 可选值：Lax、Strict、None。
         * 默认 Lax，在同源部署下正常工作。
         * 在 Docker 部署且使用反向代理（如 Nginx）导致前端与后端不同源时，需设置为 None
         * （同时须确保已启用 HTTPS，否则浏览器会拒绝 None 类型的 Cookie）。
         * </p>
         */
        private String csrfCookieSameSite = "Lax";

        /**
         * 是否信任反向代理写入的 X-Forwarded-* 请求头。
         * <p>
         * 默认关闭，避免直连或代理未清洗请求头时被伪造来源影响 CSRF 同源判断和 Cookie Secure 标记。
         * 仅在应用部署于可信反向代理之后，且代理会覆盖/清洗外部传入的 X-Forwarded-* 头时开启。
         * </p>
         */
        private boolean trustForwardedHeaders = false;

        /**
         * 管理后台 CSRF Origin 校验的可信来源列表。
         * <p>
         * 当前端与后端不在同源（如开发环境前端在 localhost:5173、后端在 localhost:8080），
         * 浏览器发出的 Origin 头与后端实际地址不同源，导致请求被拒。
         * 在此列表中配置的 Origin 会被视为可信来源，绕过同源校验。
         * 生产环境建议仅配置实际的前端域名。
         * </p>
         */
        private List<String> trustedOrigins = List.of();
    }

    /**
     * CORS 跨域配置
     */
    @Data
    public static class CorsProperties {
        /** 允许的 Origin 列表 */
        private List<String> allowedOrigins = List.of("*");
        /** 允许的 HTTP 方法 */
        private List<String> allowedMethods = List.of("GET", "POST", "PUT", "DELETE", "OPTIONS");
        /** 允许的请求头 */
        private List<String> allowedHeaders = List.of("*");
        /** 是否允许携带凭证 */
        private boolean allowCredentials = false;
        /** 预检请求缓存时间（秒） */
        private long maxAgeSeconds = 3600;
        /** 暴露给前端的响应头列表 */
        private List<String> exposedHeaders = List.of();
    }

    /**
     * API Key 限流配置
     */
    @Data
    public static class RateLimitProperties {
        /** 是否启用限流 */
        private boolean enabled = true;
        /** 默认每分钟请求上限（RPM） */
        private int defaultRpm = 60;
        /** 默认每小时请求上限（RPH） */
        private int defaultHourlyRpm = 3600;
        /** 默认每分钟 Token 上限（TPM），<=0 表示不限制 */
        private long defaultTpm = 0;
        /** 默认单 API Key 最大在途并发流/请求数，<=0 表示不限制 */
        private int defaultMaxConcurrent = 0;
        /** 网关全局最大在途并发请求数（过载保护），<=0 表示不限制 */
        private int globalMaxConcurrent = 0;
        /** API Key 配置本地缓存 TTL（秒），减少热路径查库 */
        private long apiKeyCacheTtlSeconds = 30;
    }

    /**
     * 熔断器配置
     */
    @Data
    public static class CircuitBreakerProperties {
        /** 是否启用熔断 */
        private boolean enabled = true;
        /** 滑动窗口大小（最近 N 次调用） */
        private int slidingWindowSize = 10;
        /** 失败率阈值（百分比），超过则打开熔断 */
        private float failureRateThreshold = 50.0f;
        /** 慢调用判定阈值（毫秒，流式按首 Token 延迟 TTFT 衡量） */
        private int slowCallDurationMs = 10000;
        /** 慢调用率阈值（百分比） */
        private float slowCallRateThreshold = 80.0f;
        /** 熔断打开后等待时间（毫秒），之后进入半开 */
        private int waitDurationInOpenStateMs = 60000;
        /** 半开状态允许的探测请求数 */
        private int permittedNumberOfCallsInHalfOpenState = 5;
        /** 触发熔断计算的最小调用次数 */
        private int minimumNumberOfCalls = 5;
        /** 熔断器注册表最大实例数（防透传模式随机模型名 OOM），默认 2000 */
        private int maxRegistryEntries = 2000;
    }

    /**
     * WebClient 连接池与 HTTP 传输层配置
     */
    @Data
    public static class HttpClientProperties {
        /** 单个上游 JSON 响应或 SSE 事件允许缓冲的最大字节数。 */
        private int maxResponseBytes = 4 * 1024 * 1024;

        /** 保证上游解码器始终有有限的缓冲预算。 */
        public void setMaxResponseBytes(int maxResponseBytes) {
            if (maxResponseBytes <= 0) {
                throw new IllegalArgumentException("gateway.http-client.max-response-bytes must be positive");
            }
            this.maxResponseBytes = maxResponseBytes;
        }
        /** 连接池最大连接数，默认 500 */
        private int maxConnections = 500;
        /** 连接池等待获取连接的超时时间（毫秒），默认 30000ms */
        private long pendingAcquireTimeoutMs = 30000;
        /** 连接最大空闲时间（毫秒），默认 120000ms (2 min) */
        private long maxIdleTimeMs = 120000;
        /** 连接最大存活时间（毫秒），默认 1800000ms (30 min) */
        private long maxLifeTimeMs = 1800000;
        /** 后台主动清理空闲/失效连接的周期（毫秒），防止 Keep-Alive 复用引发 PrematureCloseException */
        private long evictInBackgroundMs = 30000;
        /** TCP 连接超时（毫秒），默认 10000ms */
        private int connectTimeoutMs = 10000;
        /** HTTP 响应超时（毫秒），默认 0（不限制，由 per-request timeout 控制） */
        private long responseTimeoutMs = 0;
        /** 流式首 Token 超时（TTFT 超时，秒），<=0 表示沿用 provider.timeoutSeconds */
        private int ttftTimeoutSeconds = 0;
        /** 流式帧间空闲超时（秒），<=0 表示沿用 provider.timeoutSeconds */
        private int streamIdleTimeoutSeconds = 0;
        /** 单次流式请求总时长预算（秒，防止僵死流永久占用连接），默认 600 秒，<=0 表示不限制 */
        private int totalStreamTimeoutSeconds = 600;
        /** SSE 心跳注释帧发送间隔（秒），长思考沉默期防 Nginx/Cloudflare 524 断连；<=0 表示关闭 */
        private int sseKeepaliveSeconds = 15;
        /** 可选出口代理主机（如访问海外上游） */
        private String proxyHost;
        /** 可选出口代理端口 */
        private int proxyPort = 0;
        /** 代理类型：HTTP / SOCKS5 */
        private String proxyType = "HTTP";
        /** 可选代理用户名 */
        private String proxyUsername;
        /** 可选代理密码 */
        private String proxyPassword;
    }
}
