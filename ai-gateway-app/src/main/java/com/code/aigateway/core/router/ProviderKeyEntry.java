package com.code.aigateway.core.router;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * 提供商 API Key 运行时条目
 *
 * <p>存储在路由快照中的 Key 信息，apiKey 为解密后的明文。
 * 序列化时排除 apiKey 以防止泄露到 Redis/日志。</p>
 */
public record ProviderKeyEntry(
        /** Key 记录 ID */
        long id,
        /** 解密后的明文 API Key，序列化时排除 */
        @JsonIgnore String apiKey,
        /** API Key 脱敏标识（前8后4格式），用于日志记录 */
        String apiKeyPrefix,
        /** 备注名称，用于链路追踪与预演可读展示 */
        String remark,
        /** 权重（用于加权随机策略） */
        int weight,
        /** 排序号（用于 FALLBACK 策略） */
        int sortOrder
) {
    /**
     * 无需 Key 的 Provider 所用的占位条目（空对象）。
     * <p>id 为 -1、apiKey 为空串，仅用于让"无需 Key"的 Provider 复用同一条路由与统计流程；
     * 它永不进入 Key 池（providerKeyEntries 为空列表），也不参与 Key 降级。</p>
     */
    public static final ProviderKeyEntry ANONYMOUS =
            new ProviderKeyEntry(-1L, "", "无需Key", null, 0, 0);

    /** 兼容旧构造器（不含备注） */
    public ProviderKeyEntry(long id, String apiKey, String apiKeyPrefix, int weight, int sortOrder) {
        this(id, apiKey, apiKeyPrefix, null, weight, sortOrder);
    }
}
