package com.code.aigateway.sdk.model;

import lombok.Data;
import lombok.ToString;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 统一的响应模型
 * <p>
 * 协议无关的响应中间表示，各协议的 Encoder 将此结构编码为协议特定格式。
 * </p>
 */
@Data
public class UnifiedResponse {

    /** 同协议响应保留上游输出项和签名，跨协议使用统一字段编码。 */
    @JsonIgnore
    @ToString.Exclude
    private JsonNode nativePayload;

    /** 响应唯一标识 */
    private String id;

    /** 使用的模型名称 */
    private String model;

    /** 提供商名称 */
    private String provider;

    /** 完成原因：stop / length / tool_calls / content_filter / error */
    private String finishReason;

    /** 匹配的停止序列文本（当 finishReason 对应 stop_sequence 时由 Provider 设置，可选） */
    private String stopSequence;

    /** 创建时间（Unix 秒） */
    private Long created;

    /** 服务层级（OpenAI service_tier） */
    private String serviceTier;

    /** 系统指纹（OpenAI system_fingerprint） */
    private String systemFingerprint;

    /** Token 使用统计 */
    private UnifiedUsage usage;

    /** 输出列表 */
    private List<UnifiedOutput> outputs;

    /**
     * 响应级别的扩展元数据（可选）。
     * <p>
     * 用于透传协议特有的响应字段，避免跨协议转换时丢失。
     * <b>当前实现状态：</b>
     * <ul>
     *   <li>Gemini：已端到端打通（GeminiProviderClient.parseResponseMetadata 填充 +
     *       GeminiProtocolAdapter.encodeResponse 透传），包括 promptFeedback、responseId</li>
     *   <li>OpenAI Responses / Anthropic：字段预留，Provider 层暂未填充。
     *       后续如需透传 incomplete_details、service_tier 等字段，需在对应 ProviderClient
     *       解析并 setMetadata，并在对应 ProtocolAdapter.encodeResponse 中输出</li>
     * </ul>
     * </p>
     */
    private Map<String, Object> metadata;

    /** Embedding 数据列表，非 Embedding 响应为 null */
    private List<EmbeddingData> embeddingData;

    /** Rerank 结果列表，非 Rerank 响应为 null */
    private List<RerankResult> rerankResults;

    /**
     * Embedding 向量值的类型安全封装。
     * <p>支持两种编码格式：float 数组（默认）和 base64 字符串。</p>
     */
    public sealed interface EmbeddingValue {
        /** 返回原始值，用于 JSON 序列化 */
        Object raw();

        /** double 数组格式的 Embedding 向量，保留上游原始精度 */
        record FloatArray(double[] values) implements EmbeddingValue {
            @Override
            public Object raw() { return values; }

            @Override
            public boolean equals(Object obj) {
                if (this == obj) return true;
                if (!(obj instanceof FloatArray other)) return false;
                return java.util.Arrays.equals(values, other.values);
            }

            @Override
            public int hashCode() {
                return java.util.Arrays.hashCode(values);
            }
        }

        /** base64 编码格式的 Embedding 向量 */
        record Base64String(String encoded) implements EmbeddingValue {
            @Override
            public Object raw() { return encoded; }
        }
    }

    /**
     * Embedding 数据项
     */
    @Data
    public static class EmbeddingData {
        /** 在输入数组中的索引 */
        private Integer index;
        /** 向量数据（float 数组或 base64 字符串） */
        private EmbeddingValue embedding;
    }

    /**
     * Rerank 结果项
     */
    @Data
    public static class RerankResult {
        /** 在原始文档数组中的索引 */
        private Integer index;
        /** 相关性分数（0-1） */
        private Double relevanceScore;
        /** 文档原文（仅当 return_documents=true 时有值） */
        private String document;
    }

    /** 从所有 output 中聚合文本内容 */
    public String collectText() {
        if (outputs == null || outputs.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (UnifiedOutput output : outputs) {
            if (output.getParts() == null) continue;
            for (UnifiedPart part : output.getParts()) {
                if (UnifiedPart.TYPE_TEXT.equals(part.getType()) && part.getText() != null) {
                    sb.append(part.getText());
                }
            }
        }
        return sb.toString();
    }

    /** 从所有 output 中聚合 thinking 内容 */
    public List<UnifiedPart> collectThinkingParts() {
        if (outputs == null || outputs.isEmpty()) {
            return List.of();
        }
        List<UnifiedPart> result = new ArrayList<>();
        for (UnifiedOutput output : outputs) {
            if (output.getParts() == null) continue;
            for (UnifiedPart part : output.getParts()) {
                if (UnifiedPart.TYPE_THINKING.equals(part.getType()) && part.getText() != null) {
                    result.add(part);
                }
            }
        }
        return result;
    }

    /** 从所有 output 中聚合工具调用 */
    public List<UnifiedToolCall> collectToolCalls() {
        if (outputs == null || outputs.isEmpty()) {
            return List.of();
        }
        List<UnifiedToolCall> result = new ArrayList<>();
        for (UnifiedOutput output : outputs) {
            if (output.getToolCalls() != null) {
                result.addAll(output.getToolCalls());
            }
        }
        return result;
    }
}
