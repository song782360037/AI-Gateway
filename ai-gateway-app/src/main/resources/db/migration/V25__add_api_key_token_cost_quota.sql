-- ============================================
-- AI-Gateway API Key Token/成本额度控制
-- 版本: V25
-- 说明: 为 api_key_config 增加累计/每日 Token 与成本（估算）额度字段，
--       为 request_log 增加 api_key_config_id 以便按 Key 累计用量，
--       新增 api_key_daily_usage 表跟踪每日 Token/成本用量。
-- ============================================

-- 1) api_key_config 增加 Token / 成本额度字段
ALTER TABLE `api_key_config`
    ADD COLUMN `total_token_limit` bigint DEFAULT NULL COMMENT '累计 Token 上限（NULL 不限）' AFTER `total_limit`,
    ADD COLUMN `used_token_count` bigint NOT NULL DEFAULT 0 COMMENT '累计已用 Token' AFTER `total_token_limit`,
    ADD COLUMN `total_cost_limit` decimal(16,6) DEFAULT NULL COMMENT '累计成本上限（USD，估算，NULL 不限）' AFTER `used_token_count`,
    ADD COLUMN `used_cost` decimal(16,6) NOT NULL DEFAULT 0.000000 COMMENT '累计已用成本（USD，估算）' AFTER `total_cost_limit`,
    ADD COLUMN `daily_token_limit` bigint DEFAULT NULL COMMENT '每日 Token 上限（NULL 不限）' AFTER `used_cost`,
    ADD COLUMN `daily_cost_limit` decimal(16,6) DEFAULT NULL COMMENT '每日成本上限（USD，估算，NULL 不限）' AFTER `daily_token_limit`;

-- 2) request_log 增加 api_key_config_id，用于按 Key 累计用量与后续按 Key 筛选日志
ALTER TABLE `request_log`
    ADD COLUMN `api_key_config_id` bigint DEFAULT NULL COMMENT 'API Key 配置 ID（用于额度累计与按 Key 统计）' AFTER `api_key_prefix`;

CREATE INDEX `idx_request_log_api_key_config_id` ON `request_log` (`api_key_config_id`);

-- 3) 每日用量跟踪表
CREATE TABLE IF NOT EXISTS `api_key_daily_usage` (
    `id`                bigint        NOT NULL AUTO_INCREMENT COMMENT '主键',
    `api_key_config_id` bigint        NOT NULL COMMENT 'API Key 配置 ID',
    `stat_date`         date          NOT NULL COMMENT '统计日期',
    `used_token_count`  bigint        NOT NULL DEFAULT 0 COMMENT '当日已用 Token',
    `used_cost`         decimal(16,6) NOT NULL DEFAULT 0.000000 COMMENT '当日已用成本（USD，估算）',
    `update_time`       datetime      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_api_key_date` (`api_key_config_id`, `stat_date`) COMMENT 'Key + 日期联合唯一'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='API Key 每日用量表';
