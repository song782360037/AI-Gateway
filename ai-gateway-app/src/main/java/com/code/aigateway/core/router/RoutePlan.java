package com.code.aigateway.core.router;

import com.code.aigateway.core.trace.TraceDetails;

import java.util.List;

/**
 * 路由规划结果：包含最终进入能力校验的候选列表及完整路由决策追踪元数据。
 */
public record RoutePlan(
        List<RouteResult> candidates,
        TraceDetails.RouteDecisionTrace decision
) {
    public static RoutePlan of(List<RouteResult> candidates, TraceDetails.RouteDecisionTrace decision) {
        return new RoutePlan(candidates != null ? candidates : List.of(), decision);
    }
}
