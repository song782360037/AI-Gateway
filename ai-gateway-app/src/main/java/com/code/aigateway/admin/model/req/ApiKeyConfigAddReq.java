package com.code.aigateway.admin.model.req;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 新增 API Key 配置请求对象
 */
@Data
public class ApiKeyConfigAddReq {

    /** 名称/备注 */
    @NotBlank(message = "名称不能为空")
    @Size(max = 128, message = "名称最长 128 字符")
    private String name;

    /** 状态，默认 ACTIVE */
    private String status = "ACTIVE";

    /** 每日调用上限（NULL 不限） */
    private Integer dailyLimit;

    /** 每分钟请求上限（NULL 使用全局默认） */
    private Integer rpmLimit;

    /** 每小时请求上限（NULL 使用全局默认） */
    private Integer hourlyLimit;

    /** 累计调用上限（NULL 不限） */
    private Long totalLimit;

    /** 累计 Token 上限（NULL 不限） */
    private Long totalTokenLimit;

    /** 每日 Token 上限（NULL 不限） */
    private Long dailyTokenLimit;

    /** 累计成本上限（USD，估算，NULL 不限） */
    private BigDecimal totalCostLimit;

    /** 每日成本上限（USD，估算，NULL 不限） */
    private BigDecimal dailyCostLimit;

    /** 过期时间（NULL 永不过期） */
    private LocalDateTime expireTime;
}
