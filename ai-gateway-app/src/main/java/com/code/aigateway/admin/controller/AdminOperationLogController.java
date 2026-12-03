package com.code.aigateway.admin.controller;

import com.code.aigateway.admin.audit.AdminOperationLogService;
import com.code.aigateway.admin.model.req.AdminOperationLogQueryReq;
import com.code.aigateway.admin.model.rsp.AdminOperationLogRsp;
import com.code.aigateway.common.result.PageResult;
import com.code.aigateway.common.result.R;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 管理操作审计日志控制器（只读）
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/admin/operation-log")
public class AdminOperationLogController {

    private final AdminOperationLogService adminOperationLogService;

    /** 分页查询审计日志 */
    @PostMapping("/list")
    public Mono<R<PageResult<AdminOperationLogRsp>>> list(@Valid @RequestBody AdminOperationLogQueryReq req) {
        return Mono.fromCallable(() -> adminOperationLogService.list(req))
                .subscribeOn(Schedulers.boundedElastic())
                .map(R::ok);
    }
}
