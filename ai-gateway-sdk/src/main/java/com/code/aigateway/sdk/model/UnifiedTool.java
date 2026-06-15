package com.code.aigateway.sdk.model;

import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 统一的工具定义
 */
@Data
public class UnifiedTool {

    /** 工具/函数名称 */
    private String name;

    /** 工具描述 */
    private String description;

    /** 工具类型 */
    private String type;

    /** 是否严格模式 */
    private Boolean strict;

    /** 输入参数 JSON Schema */
    private Map<String, Object> inputSchema;

    /** 工具类别：custom（自定义函数）、server_web_search（Anthropic内置搜索）、server_code_execution（Anthropic/Gemini内置代码执行） */
    private String toolCategory;

    /** 允许调用此工具的 agent 名称列表（Anthropic allowed_callers） */
    private List<String> allowedCallers;

    /** 是否延迟加载工具定义（Anthropic defer_loading） */
    private Boolean deferLoading;
}
