-- 为 provider_config 增加认证方式字段
-- 用于区分「需要 API Key」与「无需 Key 即可调用」的上游（如本地 Ollama、内网自建服务）
-- 这类上游带认证头反而会被拒绝，因此必须显式标记，不能与「漏配 Key」混为一谈
-- 默认 'API_KEY'：沿用原行为，无可用 Key 的 Provider 不参与路由
-- 'NONE'：请求不携带任何认证头，已配置的 Key 不参与调用
ALTER TABLE provider_config
    ADD COLUMN auth_mode VARCHAR(20) NOT NULL DEFAULT 'API_KEY'
        COMMENT '认证方式：API_KEY=需要 API Key，NONE=无需 Key'
        AFTER key_selection_strategy;

-- 回滚语句（需在 Flyway undo 迁移中执行）：
-- ALTER TABLE provider_config DROP COLUMN auth_mode;
