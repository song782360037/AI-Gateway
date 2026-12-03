package com.code.aigateway.admin.controller;

import com.code.aigateway.admin.model.req.RoutePreviewReq;
import com.code.aigateway.admin.model.rsp.RoutePreviewOptionsRsp;
import com.code.aigateway.admin.model.rsp.RoutePreviewRsp;
import com.code.aigateway.admin.service.RoutePreviewService;
import com.code.aigateway.common.result.R;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 全链路路由预览与假设故障推演接口（纯只读）。
 */
@RestController
@RequiredArgsConstructor
@Validated
@RequestMapping("/admin/route-preview")
public class RoutePreviewController {

    private final RoutePreviewService routePreviewService;

    /**
     * 获取路由预览页辅助选项（模型列表、通道、API Key、当前熔断中的通道）。
     */
    @GetMapping("/options")
    public Mono<R<RoutePreviewOptionsRsp>> options() {
        return routePreviewService.loadOptions().map(R::ok);
    }

    /**
     * 执行全链路路由预览与 What-If 假设故障推演。
     */
    @PostMapping("/simulate")
    public Mono<R<RoutePreviewRsp>> simulate(@Valid @RequestBody RoutePreviewReq req) {
        return routePreviewService.simulate(req).map(R::ok);
    }
}
