package com.code.aigateway.core;

/**
 * 网关内部上下文 key 常量。
 * 用于 UnifiedRequest.getInternalContext() 的存取，统一管理避免拼写错误。
 * <p>internalContext 永不序列化、不上行；客户端声明的协议元数据放在 UnifiedRequest.getMetadata()。</p>
 */
public final class GatewayMetadataKeys {

    private GatewayMetadataKeys() {}

    /** 该 Provider 所有可用的 API Key 列表（List<ProviderKeyEntry>） */
    public static final String PROVIDER_KEY_ENTRIES = "providerKeyEntries";

    /** Key 选择策略（KeySelectionStrategy 枚举或字符串） */
    public static final String KEY_SELECTION_STRATEGY = "keySelectionStrategy";

    /** 本次请求选中的 API Key 脱敏标识（前8后4格式） */
    public static final String USED_API_KEY_PREFIX = "usedApiKeyPrefix";

    /** 提供商认证方式（"API_KEY" / "NONE"），NONE 时 Provider 客户端不发送认证头 */
    public static final String PROVIDER_AUTH_MODE = "providerAuthMode";

    /** Thinking 兼容模式（"full" / "simplified"） */
    public static final String THINKING_COMPAT_MODE = "thinkingCompatMode";

    /** 请求统计上下文（RequestStatsContext） */
    public static final String STATS_CONTEXT = "statsContext";

    /** Prompt Cache 亲和键（供成功回调续期粘性绑定） */
    public static final String PROMPT_CACHE_AFFINITY_KEY = "promptCacheAffinityKey";
}
