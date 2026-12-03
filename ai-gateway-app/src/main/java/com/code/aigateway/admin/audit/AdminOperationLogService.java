package com.code.aigateway.admin.audit;

import com.code.aigateway.admin.model.dataobject.AdminOperationLogDO;
import com.code.aigateway.admin.model.req.AdminOperationLogQueryReq;
import com.code.aigateway.admin.model.rsp.AdminOperationLogRsp;
import com.code.aigateway.admin.mapper.AdminOperationLogMapper;
import com.code.aigateway.common.result.PageResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.LocalDateTime;
import java.util.List;

/** 管理操作审计日志服务 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdminOperationLogService {

    private final AdminOperationLogMapper adminOperationLogMapper;

    /**
     * 异步落库。审计是旁路能力：任何异常只记录日志，绝不影响主请求。
     */
    public void recordAsync(AdminOperationLogDO record) {
        Mono.fromRunnable(() -> {
                    try {
                        adminOperationLogMapper.insert(record);
                    } catch (Exception ex) {
                        log.error("[审计日志] 写入失败: action={}, path={}", record.getAction(), record.getPath(), ex);
                    }
                })
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(null, ex -> log.error("[审计日志] 写入调度失败", ex));
    }

    /** 分页查询审计日志 */
    public PageResult<AdminOperationLogRsp> list(AdminOperationLogQueryReq req) {
        int offset = (req.getPage() - 1) * req.getPageSize();
        List<AdminOperationLogDO> records = adminOperationLogMapper.selectPage(req, offset, req.getPageSize());
        long total = adminOperationLogMapper.countPage(req);
        List<AdminOperationLogRsp> rspList = records.stream().map(this::toRsp).toList();
        return PageResult.of(rspList, total, req.getPage(), req.getPageSize());
    }

    private AdminOperationLogRsp toRsp(AdminOperationLogDO d) {
        AdminOperationLogRsp r = new AdminOperationLogRsp();
        r.setId(d.getId());
        r.setAdminUsername(d.getAdminUsername());
        r.setMethod(d.getMethod());
        r.setPath(d.getPath());
        r.setAction(d.getAction());
        r.setTargetType(d.getTargetType());
        r.setTargetId(d.getTargetId());
        r.setTargetName(d.getTargetName());
        r.setSummary(d.getSummary());
        r.setClientIp(d.getClientIp());
        r.setStatusCode(d.getStatusCode());
        r.setSuccess(Boolean.TRUE.equals(d.getSuccess()));
        r.setErrorMessage(d.getErrorMessage());
        r.setDurationMs(d.getDurationMs());
        r.setCreateTime(d.getCreateTime() == null ? null : d.getCreateTime());
        return r;
    }

    /** 构造一条待落库的记录（时间戳由调用方决定） */
    public static AdminOperationLogDO newRecord(String adminUsername, String method, String path, String action) {
        AdminOperationLogDO record = new AdminOperationLogDO();
        record.setAdminUsername(adminUsername == null || adminUsername.isBlank() ? "anonymous" : adminUsername);
        record.setMethod(method);
        record.setPath(path);
        record.setAction(action);
        record.setCreateTime(LocalDateTime.now());
        return record;
    }
}
