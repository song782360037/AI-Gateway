package com.code.aigateway.admin.controller;

import com.code.aigateway.admin.audit.AdminAuditHolder;
import com.code.aigateway.admin.model.req.ModelRedirectConfigAddReq;
import com.code.aigateway.admin.model.req.ModelRedirectConfigQueryReq;
import com.code.aigateway.admin.model.req.ModelRedirectSyncExactReq;
import com.code.aigateway.admin.model.req.ModelRedirectConfigToggleReq;
import com.code.aigateway.admin.model.req.ModelRedirectConfigUpdateReq;
import com.code.aigateway.admin.model.rsp.ModelRedirectConfigRsp;
import com.code.aigateway.admin.model.rsp.ModelRedirectSyncResult;
import com.code.aigateway.admin.service.IModelRedirectConfigService;
import com.code.aigateway.admin.service.ProviderConnectionTestService;
import com.code.aigateway.common.exception.BizException;
import com.code.aigateway.common.result.PageResult;
import com.code.aigateway.common.result.R;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Optional;

/**
 * 模型重定向配置管理接口
 */
@RestController
@RequiredArgsConstructor
@Validated
@RequestMapping("/admin/model-redirect-config")
public class ModelRedirectConfigController {

    private final IModelRedirectConfigService modelRedirectConfigService;
    private final ProviderConnectionTestService connectionTestService;

    /**
     * 新增模型重定向配置
     *
     * @param req 新增请求参数
     * @return 新增记录的主键 ID
     */
    @PostMapping("/add")
    public Mono<R<Long>> add(@Valid @RequestBody ModelRedirectConfigAddReq req, ServerWebExchange exchange) {
        // JDBC/MyBatis 为阻塞调用，这里切到 boundedElastic，避免阻塞 WebFlux 事件线程。
        return Mono.fromCallable(() -> modelRedirectConfigService.add(req))
                .subscribeOn(Schedulers.boundedElastic())
                .doOnNext(id -> AdminAuditHolder.describe(exchange, "MODEL_REDIRECT", String.valueOf(id),
                        req.getAliasName() + " → " + req.getProviderCode() + "/" + req.getTargetModel()))
                .map(R::ok);
    }

    /**
     * 更新模型重定向配置
     *
     * @param req 更新请求参数，包含 id 和 versionNo
     */
    @PostMapping("/update")
    public Mono<R<Void>> update(@Valid @RequestBody ModelRedirectConfigUpdateReq req, ServerWebExchange exchange) {
        // 阻塞型写操作统一放到弹性线程池执行，避免影响响应式主链路。
        return Mono.fromRunnable(() -> modelRedirectConfigService.update(req))
                .subscribeOn(Schedulers.boundedElastic())
                .doOnSuccess(v -> AdminAuditHolder.describe(exchange, "MODEL_REDIRECT", String.valueOf(req.getId()), null))
                .thenReturn(R.ok());
    }

    /**
     * 切换路由规则启用/禁用状态
     *
     * @param req 切换请求参数，包含 id 和 versionNo
     */
    @PostMapping("/toggle")
    public Mono<R<Void>> toggle(@Valid @RequestBody ModelRedirectConfigToggleReq req) {
        // 阻塞型写操作统一切到弹性线程池执行。
        return Mono.fromRunnable(() -> modelRedirectConfigService.toggle(req.getId(), req.getVersionNo()))
                .subscribeOn(Schedulers.boundedElastic())
                .thenReturn(R.ok());
    }

    /**
     * 删除模型重定向配置
     *
     * @param id 重定向配置主键
     */
    @PostMapping("/delete/{id}")
    public Mono<R<Void>> delete(@PathVariable Long id) {
        // 阻塞型删除操作统一切线程执行。
        return Mono.fromRunnable(() -> modelRedirectConfigService.delete(id))
                .subscribeOn(Schedulers.boundedElastic())
                .thenReturn(R.ok());
    }

    /**
     * 查询模型重定向配置详情
     *
     * @param id 重定向配置主键
     * @return 重定向配置详情
     */
    @GetMapping("/{id}")
    public Mono<R<ModelRedirectConfigRsp>> getById(@PathVariable Long id) {
        // 阻塞型查询同样切到 boundedElastic，保持 WebFlux 线程模型一致。
        return Mono.fromCallable(() -> modelRedirectConfigService.getById(id))
                .subscribeOn(Schedulers.boundedElastic())
                .map(R::ok);
    }

    /**
     * 查询去重后的对外模型名称列表（跨 Provider 去重）
     * <p>
     * 供前端在新增/编辑路由规则时快速选择已有的对外模型名称。
     * </p>
     */
    @GetMapping("/alias-names")
    public Mono<R<List<String>>> listDistinctAliasNames() {
        return Mono.fromCallable(() -> modelRedirectConfigService.listDistinctAliasNames())
                .subscribeOn(Schedulers.boundedElastic())
                .map(R::ok);
    }

    /**
     * 一键精确配置：拉取上游模型列表，为每个模型创建「别名 = 模型名」的精确规则
     * <p>
     * 已有同别名精确规则的模型自动跳过；单次同步只刷新一次运行时快照。
     * 上游模型列表为响应式 HTTP 调用，DB 读写切到弹性线程池。
     * </p>
     *
     * @param req 包含 providerCode 的请求
     * @return 新建 / 恢复 / 跳过数量
     */
    @PostMapping("/sync-exact")
    public Mono<R<ModelRedirectSyncResult>> syncExact(@Valid @RequestBody ModelRedirectSyncExactReq req,
                                                      ServerWebExchange exchange) {
        String providerCode = req.getProviderCode();
        // 注意：loadTestContext 返回 null 时 Mono.fromCallable 会直接完成（空 Mono → HTTP 200 空体），
        // 必须用 Optional 包住，保证 null 也能走到错误分支
        return Mono.fromCallable(() -> Optional.ofNullable(connectionTestService.loadTestContextByProviderCode(providerCode)))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(ctx -> ctx.isPresent()
                        ? connectionTestService.fetchUpstreamModels(ctx.get())
                        : Mono.<List<String>>error(new BizException("BAD_REQUEST",
                                "无法获取上游模型：" + connectionTestService.getLoadFailureReason())))
                .flatMap(models -> {
                    if (models.isEmpty()) {
                        return Mono.<ModelRedirectSyncResult>error(new BizException("BAD_REQUEST",
                                "上游未返回任何模型，请检查该提供商是否支持 /v1/models 接口"));
                    }
                    return Mono.fromCallable(() -> modelRedirectConfigService.syncExactRules(providerCode, models))
                            .subscribeOn(Schedulers.boundedElastic());
                })
                .onErrorMap(ex -> !(ex instanceof BizException), ex -> new BizException("BAD_REQUEST",
                        "获取上游模型列表失败: " + ex.getMessage()))
                .doOnNext(result -> AdminAuditHolder.describe(exchange, "MODEL_REDIRECT", null,
                        String.format("%s 一键精确配置：新建 %d，跳过 %d",
                                providerCode, result.created(), result.skipped())))
                .map(R::ok);
    }

    /**
     * 分页查询模型重定向配置
     *
     * @param req 查询条件，包含分页参数
     * @return 分页结果
     */
    @PostMapping("/list")
    public Mono<R<PageResult<ModelRedirectConfigRsp>>> list(@Valid @RequestBody ModelRedirectConfigQueryReq req) {
        // 分页查询底层仍是阻塞数据库访问，需要切线程池执行。
        return Mono.fromCallable(() -> modelRedirectConfigService.list(req))
                .subscribeOn(Schedulers.boundedElastic())
                .map(R::ok);
    }
}
