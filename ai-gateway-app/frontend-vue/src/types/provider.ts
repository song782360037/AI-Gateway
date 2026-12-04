export interface ProviderConfigQueryReq {
  providerCode?: string
  providerType?: string
  enabled?: boolean
  page: number
  pageSize: number
}

/** thinking 参数兼容模式：full=完整官方参数，simplified=仅输出 type 字段 */
export type ThinkingCompatMode = 'full' | 'simplified'

/** Key 选择策略：ROUND_ROBIN=轮询，RANDOM=加权随机（按 weight 字段），FALLBACK=按排序号降级 */
export type KeySelectionStrategy = 'ROUND_ROBIN' | 'RANDOM' | 'FALLBACK'

/** 认证方式：API_KEY=需要 API Key，NONE=无需 Key 即可调用（请求不携带认证头） */
export type ProviderAuthMode = 'API_KEY' | 'NONE'

export interface ProviderConfigAddReq {
  providerCode: string
  providerType: string
  displayName?: string
  enabled: boolean
  baseUrl: string
  keySelectionStrategy?: KeySelectionStrategy
  authMode?: ProviderAuthMode
  timeoutSeconds: number
  priority: number
  supportedProtocols?: string[]
  customHeaders?: Record<string, string>
  thinkingCompatMode?: ThinkingCompatMode
  /** 新增时一并添加的 API Key 列表 */
  apiKeys?: ProviderApiKeyAddReq[]
}

export interface ProviderConfigUpdateReq {
  id: number
  versionNo: number
  providerCode: string
  providerType: string
  displayName?: string
  enabled: boolean
  baseUrl: string
  keySelectionStrategy?: KeySelectionStrategy
  authMode?: ProviderAuthMode
  timeoutSeconds: number
  priority: number
  supportedProtocols?: string[]
  customHeaders?: Record<string, string>
  thinkingCompatMode?: ThinkingCompatMode
  /**
   * 随提供商一并保存的 API Key 全量状态。
   * 不传表示不改动；带 id 的项更新，不带 id 的项新增，未提交的已有 Key 会被删除。
   */
  apiKeys?: ProviderApiKeyItemReq[]
}

export interface ProviderConfigRsp {
  id: number
  providerCode: string
  providerType: string
  displayName?: string
  enabled: boolean
  baseUrl: string
  keySelectionStrategy?: string
  authMode?: ProviderAuthMode
  apiKeyCount?: number
  timeoutSeconds: number
  priority: number
  supportedProtocols?: string[]
  customHeaders?: Record<string, string>
  thinkingCompatMode?: ThinkingCompatMode
  versionNo: number
  createTime?: string
  updateTime?: string
}

/** 提供商 API Key 响应 */
export interface ProviderApiKeyRsp {
  id: number
  providerCode: string
  apiKeyMasked?: string
  remark?: string
  enabled: boolean
  weight: number
  sortOrder: number
  versionNo: number
  createTime?: string
  updateTime?: string
}

/** 提供商 API Key 新增请求 */
export interface ProviderApiKeyAddReq {
  providerCode: string
  apiKey: string
  remark?: string
  enabled?: boolean
  weight?: number
  sortOrder?: number
}

/** 随提供商更新一并提交的 API Key 项（无 id 即新增） */
export interface ProviderApiKeyItemReq {
  id?: number
  versionNo?: number
  /** 仅新增项使用 */
  apiKey?: string
  remark?: string
  enabled?: boolean
  weight?: number
  sortOrder?: number
}

/** 提供商 API Key 更新请求 */
export interface ProviderApiKeyUpdateReq {
  id: number
  versionNo: number
  remark?: string
  enabled?: boolean
  weight?: number
  sortOrder?: number
}

/** 提供商连接测试结果 */
export interface ConnectionTestResult {
  success: boolean
  latencyMs: number
  errorMessage?: string
  errorType?: string
}

/** 全局自定义请求头响应 */
export interface GlobalCustomHeadersRsp {
  customHeaders: Record<string, string>
  versionNo: number
}

/** 全局自定义请求头更新请求 */
export interface GlobalCustomHeadersUpdateReq {
  versionNo: number
  customHeaders?: Record<string, string>
}
