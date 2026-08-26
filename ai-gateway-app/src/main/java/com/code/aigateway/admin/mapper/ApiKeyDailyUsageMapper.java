package com.code.aigateway.admin.mapper;

import com.code.aigateway.admin.model.dataobject.ApiKeyDailyUsageDO;
import org.apache.ibatis.annotations.*;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * API Key 每日用量 Mapper
 */
@Mapper
public interface ApiKeyDailyUsageMapper {

    /** 统一结果映射 */
    @Results(id = "apiKeyDailyUsageResultMap", value = {
            @Result(property = "id", column = "id"),
            @Result(property = "apiKeyConfigId", column = "api_key_config_id"),
            @Result(property = "statDate", column = "stat_date"),
            @Result(property = "usedTokenCount", column = "used_token_count"),
            @Result(property = "usedCost", column = "used_cost"),
            @Result(property = "updateTime", column = "update_time")
    })
    @Select("""
            SELECT id, api_key_config_id, stat_date, used_token_count, used_cost, update_time
            FROM api_key_daily_usage
            WHERE api_key_config_id = #{apiKeyConfigId}
              AND stat_date = #{statDate}
            LIMIT 1
            """)
    @ResultMap("apiKeyDailyUsageResultMap")
    ApiKeyDailyUsageDO selectByConfigIdAndDate(@Param("apiKeyConfigId") Long apiKeyConfigId,
                                               @Param("statDate") LocalDate statDate);

    /**
     * 新增当日用量记录，若已存在则累加（原子操作）。
     */
    @Insert("""
            INSERT INTO api_key_daily_usage (api_key_config_id, stat_date, used_token_count, used_cost)
            VALUES (#{apiKeyConfigId}, #{statDate}, #{usedTokenCount}, #{usedCost})
            ON DUPLICATE KEY UPDATE
                used_token_count = used_token_count + VALUES(used_token_count),
                used_cost = used_cost + VALUES(used_cost)
            """)
    int upsert(@Param("apiKeyConfigId") Long apiKeyConfigId,
               @Param("statDate") LocalDate statDate,
               @Param("usedTokenCount") long usedTokenCount,
               @Param("usedCost") BigDecimal usedCost);
}
