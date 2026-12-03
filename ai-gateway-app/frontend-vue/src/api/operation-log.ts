import request from '../utils/request'
import type { PageResult } from '../types/common'
import type { OperationLogQueryReq, OperationLogRsp } from '../types/operation-log'

/** 分页查询管理操作审计日志 */
export function fetchOperationLogPage(data: OperationLogQueryReq) {
  return request.post<OperationLogQueryReq, PageResult<OperationLogRsp>>(
    '/admin/operation-log/list',
    data,
  )
}
