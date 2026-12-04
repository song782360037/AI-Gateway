import request from '../utils/request'
import type { PageResult } from '../types/common'
import type {
  ModelRedirectConfigAddReq,
  ModelRedirectConfigQueryReq,
  ModelRedirectConfigRsp,
  ModelRedirectConfigUpdateReq,
} from '../types/model'

export function fetchModelRedirectPage(data: ModelRedirectConfigQueryReq) {
  return request.post<ModelRedirectConfigQueryReq, PageResult<ModelRedirectConfigRsp>>(
    '/admin/model-redirect-config/list',
    data,
  )
}

export function addModelRedirect(data: ModelRedirectConfigAddReq) {
  return request.post<ModelRedirectConfigAddReq, number>('/admin/model-redirect-config/add', data)
}

export function updateModelRedirect(data: ModelRedirectConfigUpdateReq) {
  return request.post<ModelRedirectConfigUpdateReq, void>(
    '/admin/model-redirect-config/update',
    data,
  )
}

export function deleteModelRedirect(id: number) {
  return request.post<never, void>(`/admin/model-redirect-config/delete/${id}`)
}

/** 切换路由规则启用/禁用状态 */
export function toggleModelRedirect(id: number, versionNo: number) {
  return request.post<never, void>('/admin/model-redirect-config/toggle', { id, versionNo })
}

/** 「一键精确配置」同步结果 */
export interface ModelRedirectSyncResult {
  created: number
  skipped: number
  total: number
}

/**
 * 按 providerCode 查询全部路由规则（用于展开行加载）。
 * 后端单页上限 100，一键精确配置可能产生数百条，这里分页拉全。
 */
export async function fetchModelRedirectsByProvider(providerCode: string) {
  const PAGE_SIZE = 100
  const list: ModelRedirectConfigRsp[] = []
  let page = 1
  while (page <= 100) {
    const result = await request.post<ModelRedirectConfigQueryReq, PageResult<ModelRedirectConfigRsp>>(
      '/admin/model-redirect-config/list',
      { providerCode, page, pageSize: PAGE_SIZE },
    )
    list.push(...result.list)
    if (result.list.length === 0 || list.length >= result.total) break
    page++
  }
  return { list, total: list.length, page: 1, pageSize: list.length }
}

/** 一键精确配置：拉取上游模型并为每个模型创建「别名 = 模型名」的精确规则，已存在的跳过 */
export function syncExactRoutes(providerCode: string) {
  return request.post<never, ModelRedirectSyncResult>(
    '/admin/model-redirect-config/sync-exact',
    { providerCode },
  )
}

/** 查询去重后的对外模型名称列表（跨 Provider） */
export function fetchDistinctAliasNames() {
  return request.get<never, string[]>('/admin/model-redirect-config/alias-names')
}
