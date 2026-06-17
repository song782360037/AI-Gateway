package com.code.aigateway.sdk.model;

import lombok.Data;

import java.util.Map;

/**
 * 统一的内容部分
 * <p>
 * 表示消息中的一个内容片段，支持多种类型：
 * text / image / thinking / file / server_tool_use / web_search_tool_result / code_execution_tool_result
 * </p>
 */
@Data
public class UnifiedPart {

    public static final String TYPE_TEXT = "text";
    public static final String TYPE_IMAGE = "image";
    public static final String TYPE_THINKING = "thinking";
    public static final String TYPE_FILE = "file";

    /** Anthropic 服务器端工具调用（web_search/code_execution 等） */
    public static final String TYPE_SERVER_TOOL_USE = "server_tool_use";
    /** Anthropic 网络搜索工具结果 */
    public static final String TYPE_WEB_SEARCH_TOOL_RESULT = "web_search_tool_result";
    /** Anthropic 代码执行工具结果 */
    public static final String TYPE_CODE_EXECUTION_TOOL_RESULT = "code_execution_tool_result";

    /** 内容类型：text / image / thinking / file / server_tool_use / web_search_tool_result / code_execution_tool_result */
    private String type;

    /** 文本内容（type 为 text 或 thinking 时使用） */
    private String text;

    /** MIME 类型（可选） */
    private String mimeType;

    /** 资源 URL（type 为 image 时使用） */
    private String url;

    /** Base64 编码数据（可选） */
    private String base64Data;

    /** 文件 URI（fileData/file_url） */
    private String fileUri;

    /** 文件 MIME 类型 */
    private String fileMimeType;

    /** 文件名 */
    private String fileName;

    /** 扩展属性（存储额外信息，如图片 detail、thinking signature 等） */
    private Map<String, Object> attributes;
}
