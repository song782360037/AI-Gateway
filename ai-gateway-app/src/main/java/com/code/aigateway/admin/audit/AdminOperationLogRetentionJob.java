package com.code.aigateway.admin.audit;

import com.code.aigateway.admin.mapper.AdminOperationLogMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 审计日志保留期清理：按配置的保留天数删除过期记录，避免表无限增长。
 * <p>retention-days &lt;= 0 表示永久保留。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AdminOperationLogRetentionJob {

    private final AdminOperationLogMapper adminOperationLogMapper;

    @Value("${gateway.admin-audit.retention-days:180}")
    private int retentionDays;

    /** 每天凌晨清理一次（cron 由配置决定） */
    @Scheduled(cron = "${gateway.admin-audit.cleanup-cron:0 17 3 * * ?}")
    public void purgeExpired() {
        if (retentionDays <= 0) {
            return;
        }
        LocalDateTime before = LocalDateTime.now().minusDays(retentionDays);
        try {
            int deleted = adminOperationLogMapper.deleteBefore(before);
            if (deleted > 0) {
                log.info("[审计日志] 清理 {} 天前的过期记录 {} 条", retentionDays, deleted);
            }
        } catch (Exception ex) {
            log.error("[审计日志] 清理过期记录失败", ex);
        }
    }
}
