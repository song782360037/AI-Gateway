package com.code.aigateway.admin.model.dataobject;

import lombok.Data;

import java.time.LocalDateTime;

/** 管理后台操作审计日志 */
@Data
public class AdminOperationLogDO {

    private Long id;

    /** 操作管理员，未认证时为 anonymous */
    private String adminUsername;

    /** HTTP 方法 */
    private String method;

    /** 请求路径 */
    private String path;

    /** 规范化动作，如 PROVIDER-CONFIG_DELETE */
    private String action;

    /** 业务对象类型 */
    private String targetType;

    /** 业务对象 ID */
    private String targetId;

    /** 业务对象名称 */
    private String targetName;

    /** 业务摘要 */
    private String summary;

    /** 来源 IP */
    private String clientIp;

    /** 响应状态码 */
    private Integer statusCode;

    /** 是否成功 */
    private Boolean success;

    /** 失败原因 */
    private String errorMessage;

    /** 耗时（毫秒） */
    private Long durationMs;

    /** 发生时间 */
    private LocalDateTime createTime;
}
