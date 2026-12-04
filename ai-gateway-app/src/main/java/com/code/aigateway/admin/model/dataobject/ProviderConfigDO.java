package com.code.aigateway.admin.model.dataobject;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 提供商配置数据对象
 */
@Data
public class ProviderConfigDO {

    /**
     * 主键 ID
     */
    private Long id;

    /**
     * 提供商业务编码
     */
    private String providerCode;

    /**
     * 提供商类型
     */
    private String providerType;

    /**
     * 展示名称
     */
    private String displayName;

    /**
     * 是否启用，映射 MySQL bit(1)
     */
    private Boolean enabled;

    /**
     * 提供商基础地址
     */
    private String baseUrl;

    /**
     * 请求超时时间，单位秒
     */
    private Integer timeoutSeconds;

    /**
     * 优先级，值越大优先级越高
     */
    private Integer priority;

    /**
     * 支持的下游协议（逗号分隔，如 OPENAI_CHAT,ANTHROPIC；NULL=全部支持）
     */
    private String supportedProtocols;

    /**
     * 提供商级别自定义请求头（JSON 键值对），覆盖全局同名头
     */
    private String customHeaders;

    /**
     * thinking 参数兼容模式
     * <ul>
     *   <li>"full" — 输出完整官方 thinking 参数（budget_tokens、summary、output_config 等），适用于原生 Anthropic API</li>
     *   <li>"simplified" — 仅输出 {"type":"enabled"} 或 {"type":"disabled"}，适用于第三方 Anthropic 兼容 API（如 MiMo）</li>
     * </ul>
     */
    private String thinkingCompatMode;

    /**
     * Key 选择策略：ROUND_ROBIN / RANDOM / FALLBACK
     */
    private String keySelectionStrategy;

    /** 认证方式 API_KEY */
    public static final String AUTH_MODE_API_KEY = "API_KEY";

    /** 认证方式 NONE（无需 Key） */
    public static final String AUTH_MODE_NONE = "NONE";

    /**
     * 认证方式
     * <ul>
     *   <li>"API_KEY" — 需要 API Key（默认），无可用 Key 的 Provider 不参与路由</li>
     *   <li>"NONE" — 无需 Key 即可调用（如本地 Ollama），请求不携带认证头</li>
     * </ul>
     */
    private String authMode;

    /**
     * 规范化认证方式。
     * <p>仅接受 "NONE"，其他值或 null 默认为 "API_KEY"，保证漏配不会退化成匿名调用。</p>
     *
     * @param mode 原始值
     * @return 规范化后的值（"API_KEY" 或 "NONE"）
     */
    public static String normalizeAuthMode(String mode) {
        if (AUTH_MODE_NONE.equalsIgnoreCase(mode)) {
            return AUTH_MODE_NONE;
        }
        return AUTH_MODE_API_KEY;
    }

    /** 是否无需 API Key */
    public boolean isNoAuth() {
        return AUTH_MODE_NONE.equals(authMode);
    }

    /**
     * 规范化 thinking 兼容模式值。
     * <p>仅接受 "full" 和 "simplified"，其他值或 null 默认为 "full"。</p>
     *
     * @param mode 原始值
     * @return 规范化后的值（"full" 或 "simplified"）
     */
    public static String normalizeThinkingCompatMode(String mode) {
        if ("simplified".equalsIgnoreCase(mode)) {
            return "simplified";
        }
        return "full";
    }

    /**
     * 乐观锁版本号
     */
    private Long versionNo;

    /**
     * 创建人
     */
    private String creator;

    /**
     * 创建时间
     */
    private LocalDateTime createTime;

    /**
     * 更新人
     */
    private String updater;

    /**
     * 更新时间
     */
    private LocalDateTime updateTime;

    /**
     * 逻辑删除标记，映射 MySQL bit(1)
     */
    private Boolean deleted;
}
