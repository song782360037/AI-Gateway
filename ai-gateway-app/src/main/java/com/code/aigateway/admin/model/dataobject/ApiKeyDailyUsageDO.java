package com.code.aigateway.admin.model.dataobject;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * API Key 每日用量数据对象
 */
@Data
public class ApiKeyDailyUsageDO {

    /** 主键 */
    private Long id;

    /** API Key 配置 ID */
    private Long apiKeyConfigId;

    /** 统计日期 */
    private LocalDate statDate;

    /** 当日已用 Token */
    private Long usedTokenCount;

    /** 当日已用成本（USD，估算） */
    private BigDecimal usedCost;

    /** 更新时间 */
    private LocalDateTime updateTime;
}
