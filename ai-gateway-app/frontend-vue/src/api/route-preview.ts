import request from '../utils/request'
import type {
  RoutePreviewOptionsRsp,
  RoutePreviewReq,
  RoutePreviewRsp,
} from '../types/route-preview'

/** 获取路由预览页面辅助选项（模型、通道、API Key、当前异常熔断器） */
export function fetchRoutePreviewOptions() {
  return request.get<never, RoutePreviewOptionsRsp>('/admin/route-preview/options')
}

/** 执行全链路路由只读预演与 What-If 假设故障推演 */
export function simulateRoutePreview(data: RoutePreviewReq) {
  return request.post<RoutePreviewReq, RoutePreviewRsp>('/admin/route-preview/simulate', data)
}
