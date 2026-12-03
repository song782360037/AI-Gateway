package com.code.aigateway.admin.model.req;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

import java.time.LocalDateTime;

/** 管理操作审计日志分页查询请求 */
@Data
public class AdminOperationLogQueryReq {

    /** 页码，从 1 开始 */
    @Min(value = 1, message = "page 必须 >= 1")
    private int page = 1;

    /** 每页条数 */
    @Min(value = 1, message = "pageSize 必须 >= 1")
    @Max(value = 200, message = "pageSize 不能超过 200")
    private int pageSize = 20;

    /** 按管理员用户名精确过滤 */
    private String adminUsername;

    /** 按动作精确过滤，如 PROVIDER-CONFIG_DELETE */
    private String action;

    /** 按成功/失败过滤 */
    private Boolean success;

    /** 发生时间下限 */
    private LocalDateTime startTime;

    /** 发生时间上限 */
    private LocalDateTime endTime;
}
