package com.code.aigateway.api.request;

import com.code.aigateway.core.stats.StatsRequestInfo;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * Google Gemini API 请求
 * <p>
 * 兼容 Gemini generateContent API 的请求格式。
 * 注意：模型名称从 URL 路径中获取（/v1beta/models/{model}:generateContent），
 * 此 DTO 中的 model 字段用于统计和路由。
 * </p>
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class GeminiGenerateContentRequest implements StatsRequestInfo {

    /** 模型名称（从 URL 路径注入） */
    private String model;

    /** 内容列表（消息历史） */
    @Valid
    private List<Content> contents;

    /** 系统指令 */
    private SystemInstruction systemInstruction;

    /** 生成配置 */
    private GenerationConfig generationConfig;

    /** 工具定义列表 */
    @Valid
    private List<Tool> tools;

    /** 工具配置 */
    private ToolConfig toolConfig;

    private List<Map<String, Object>> safetySettings;
    @JsonAlias("cached_content")
    private String cachedContent;

    /** 是否启用流式输出（由 endpoint 决定，此处用于标记） */
    private Boolean stream = false;

    @Override
    public Boolean isStream() {
        return stream;
    }

    // ===================== 内容格式 =====================

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Content {
        private String role;
        private List<Part> parts;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Part {
        private String text;
        private Boolean thought;
        @JsonAlias("thought_signature")
        private String thoughtSignature;
        @JsonAlias("function_call")
        private FunctionCall functionCall;
        @JsonAlias("function_response")
        private FunctionResponse functionResponse;
        /** 内联二进制数据（图片 base64） */
        @JsonProperty("inlineData")
        private InlineData inlineData;
        /** 文件引用（图片 URL） */
        @JsonProperty("fileData")
        private FileData fileData;
    }

    /** Gemini inlineData：base64 编码的多模态数据 */
    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class InlineData {
        private String mimeType;
        private String data;
    }

    /** Gemini fileData：通过 URI 引用的文件 */
    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FileData {
        private String mimeType;
        @JsonProperty("fileUri")
        private String fileUri;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FunctionCall {
        private String id;
        private String name;
        private Object args;

        /** Keep an explicit JSON null distinct from the optional missing argument field. */
        @com.fasterxml.jackson.annotation.JsonSetter("args")
        public void setArgs(Object args) {
            this.args = args == null ? com.fasterxml.jackson.databind.node.NullNode.getInstance() : args;
        }
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FunctionResponse {
        private String id;
        private String name;
        private Object response;
        private List<Part> parts;
    }

    // ===================== 系统指令 =====================

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SystemInstruction {
        private List<Part> parts;
    }

    // ===================== 生成配置 =====================

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class GenerationConfig {
        @JsonProperty("maxOutputTokens")
        private Integer maxOutputTokens;
        private Double temperature;
        @JsonProperty("topP")
        private Double topP;
        @JsonProperty("topK")
        private Integer topK;
        private List<String> stopSequences;
        private Map<String, Object> thinkingConfig;
        private String responseMimeType;
        private Map<String, Object> responseSchema;
        private Integer candidateCount;
    }

    // ===================== 工具定义 =====================

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Tool {
        private Map<String, Object> googleSearch;
        private Map<String, Object> codeExecution;
        private Map<String, Object> retrieval;
        @JsonAlias("function_declarations")
        private List<FunctionDeclaration> functionDeclarations;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FunctionDeclaration {
        private String name;
        private String description;
        private Map<String, Object> parameters;
    }

    // ===================== 工具配置 =====================

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ToolConfig {
        @JsonAlias("function_calling_config")
        private FunctionCallingConfig functionCallingConfig;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FunctionCallingConfig {
        private String mode;
        @JsonAlias("allowed_function_names")
        private List<String> allowedFunctionNames;
    }
}
