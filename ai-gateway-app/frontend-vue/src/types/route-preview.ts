import type { CircuitBreakerInfo, TraceDetails } from './request-log'

export type RoutePreviewMode = 'STRUCTURED' | 'RAW_JSON'

export type FaultType =
  | 'CIRCUIT_OPEN'
  | 'RATE_LIMIT_429'
  | 'SERVER_ERROR_500'
  | 'TIMEOUT'
  | 'AUTH_ERROR_401'
  | 'BAD_REQUEST_400'
  | 'NOT_FOUND_404'
  | 'CONTEXT_LENGTH_EXCEEDED'
  | 'STREAM_MID_ERROR'

export interface FaultInjectionReq {
  providerCode: string
  targetModel?: string
  faultType: FaultType
  rateLimitFailKeys?: number | null
  customMessage?: string
}

export interface RoutePreviewReq {
  mode: RoutePreviewMode
  protocol: string
  model?: string
  rawJson?: string
  apiKeyConfigId?: number | null
  stream?: boolean
  n?: number | null
  vision?: boolean
  remoteHttpImage?: boolean
  tools?: boolean
  toolChoiceRequired?: boolean
  reasoning?: boolean
  reasoningEffort?: string
  reasoningBudgetTokens?: number | null
  jsonOutput?: boolean
  estimatedInputTokens?: number | null
  requestedOutputTokens?: number | null
  intent?: string
  faultInjections?: FaultInjectionReq[]
}

export interface ParsedRequestSummary {
  model: string
  protocol: string
  stream: boolean
  messageCount: number
  toolCount: number
  hasVision: boolean
  hasReasoning: boolean
  jsonOutput: boolean
  n?: number | null
  estimatedInputTokens: number
  requestedOutputTokens?: number | null
}

export interface KeyPoolItem {
  id: number
  masked: string
  remark?: string | null
  weight: number
  sortOrder: number
  weightPercent?: number | null
  initialSelected: boolean
  degradationOrder?: number | null
}

export interface CandidateKeyPoolPreview {
  index: number
  providerCode: string
  targetModel: string
  strategy: string
  selectionReason?: string | null
  totalKeys: number
  initialKeyMasked?: string | null
  initialKeyRemark?: string | null
  keys: KeyPoolItem[]
  /** 429 降级顺序说明；RANDOM 策略下真实为随机选择，顺序仅为近似 */
  degradationOrderNote?: string | null
}

export interface RoutePreviewRsp {
  previewMode: 'READ_ONLY' | 'WHAT_IF'
  snapshotLoaded: boolean
  snapshotVersion?: number | null
  snapshotSource?: string | null
  requestProtocol: string
  requestedModel: string
  stream: boolean
  thinkingEnabled?: boolean | null
  thinkingDepth?: string | null
  overallStatus: 'SUCCESS' | 'ERROR' | 'REJECTED'
  terminalStage?: string | null
  errorCode?: string | null
  errorMessage?: string | null
  finalProviderCode?: string | null
  finalProviderType?: string | null
  finalTargetModel?: string | null
  parsedRequest?: ParsedRequestSummary | null
  traceDetails?: TraceDetails | null
  keyPoolPreviews?: CandidateKeyPoolPreview[] | null
  activeFaultCount: number
}

export interface ModelOption {
  value: string
  category: 'AUTO' | 'EXACT' | 'GLOB' | 'REGEX' | 'SUPPORTED' | string
  hint?: string
}

export interface ProviderOption {
  providerCode: string
  providerType: string
  priority: number
  keySelectionStrategy: string
  keyCount: number
  /** 无需 API Key 的通道（authMode=NONE），请求不携带认证头 */
  noAuth?: boolean
  supportedProtocols?: string[]
}

export interface ApiKeyOption {
  id: number
  name: string
  keyPrefix: string
  status: string
}

export interface OpenCircuitItem {
  providerCode: string
  targetModel: string
  diagnostics: CircuitBreakerInfo
}

export interface RoutePreviewOptionsRsp {
  snapshotLoaded: boolean
  snapshotVersion?: number | null
  snapshotSource?: string | null
  authEnabled: boolean
  rateLimitEnabled: boolean
  circuitBreakerEnabled: boolean
  defaultMaxRetries: number
  models: ModelOption[]
  providers: ProviderOption[]
  apiKeys: ApiKeyOption[]
  openCircuits: OpenCircuitItem[]
}
