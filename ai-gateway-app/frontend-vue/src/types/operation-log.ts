/** 管理操作审计日志分页查询参数 */
export interface OperationLogQueryReq {
  /** 管理员用户名（前缀匹配） */
  adminUsername?: string
  /** 规范化动作（前缀匹配），如 PROVIDER-CONFIG */
  action?: string
  /** 仅看成功 / 失败 */
  success?: boolean
  startTime?: string
  endTime?: string
  page: number
  pageSize: number
}

/** 管理操作审计日志记录 */
export interface OperationLogRsp {
  id: number
  /** 操作管理员，未认证时为 anonymous */
  adminUsername: string
  /** HTTP 方法 */
  method: string
  /** 请求路径 */
  path: string
  /** 规范化动作，如 PROVIDER-CONFIG_DELETE */
  action: string
  /** 业务对象类型，如 PROVIDER */
  targetType: string | null
  /** 业务对象 ID */
  targetId: string | null
  /** 业务对象名称，如 provider_code */
  targetName: string | null
  /** 业务摘要，如级联删除数量 */
  summary: string | null
  clientIp: string | null
  statusCode: number | null
  success: boolean
  errorMessage: string | null
  durationMs: number | null
  createTime: string | null
}
