package com.code.aigateway.admin.model.rsp;

import lombok.Data;

import java.time.LocalDateTime;

/** 管理操作审计日志响应 */
@Data
public class AdminOperationLogRsp {

    private Long id;

    /** 操作管理员，未认证时为 anonymous */
    private String adminUsername;

    private String method;

    private String path;

    /** 规范化动作，如 PROVIDER-CONFIG_DELETE */
    private String action;

    private String targetType;

    private String targetId;

    private String targetName;

    /** 业务摘要 */
    private String summary;

    private String clientIp;

    private Integer statusCode;

    private Boolean success;

    private String errorMessage;

    private Long durationMs;

    private LocalDateTime createTime;
}
