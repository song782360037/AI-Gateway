-- ============================================
-- AI-Gateway 管理后台操作审计日志
-- 版本: V26
-- 说明: 记录所有管理后台写操作（谁、何时、从哪个 IP、做了什么、是否成功），
--       为配置误删/篡改提供追溯依据。由 AdminOperationLogFilter 自动写入。
-- ============================================

CREATE TABLE IF NOT EXISTS `admin_operation_log` (
    `id`              bigint       NOT NULL AUTO_INCREMENT,
    `admin_username`  varchar(64)  NOT NULL DEFAULT 'anonymous' COMMENT '操作管理员，未认证时为 anonymous',
    `method`          varchar(10)  NOT NULL COMMENT 'HTTP 方法',
    `path`            varchar(512) NOT NULL COMMENT '请求路径',
    `action`          varchar(64)  NOT NULL COMMENT '规范化动作，如 PROVIDER-CONFIG_DELETE',
    `target_type`     varchar(64)           DEFAULT NULL COMMENT '业务对象类型（控制器补充）',
    `target_id`       varchar(128)          DEFAULT NULL COMMENT '业务对象 ID（路径末段或控制器补充）',
    `target_name`     varchar(255)          DEFAULT NULL COMMENT '业务对象名称（控制器补充，如 provider_code）',
    `summary`         varchar(1024)         DEFAULT NULL COMMENT '业务摘要（控制器补充）',
    `client_ip`        varchar(64)           DEFAULT NULL COMMENT '来源 IP',
    `status_code`     int                   DEFAULT NULL COMMENT '响应状态码',
    `success`         bit(1)       NOT NULL DEFAULT b'0' COMMENT '是否成功（2xx）',
    `error_message`   varchar(1024)         DEFAULT NULL COMMENT '失败原因',
    `duration_ms`     bigint       NOT NULL DEFAULT 0 COMMENT '耗时（毫秒）',
    `create_time`      datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '发生时间',
    `update_time`     datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    KEY `idx_aol_create_time` (`create_time`),
    KEY `idx_aol_admin_username` (`admin_username`),
    KEY `idx_aol_action` (`action`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '管理后台操作审计日志';
