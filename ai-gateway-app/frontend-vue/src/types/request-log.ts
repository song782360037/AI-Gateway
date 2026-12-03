/** 请求日志分页查询参数 */
export interface RequestLogQueryReq {
  startTime?: string
  endTime?: string
  /** 提供商类型：OPENAI / ANTHROPIC / GEMINI / OPENAI_RESPONSES */
  providerType?: string
  /** 提供商编码 */
  providerCode?: string
  /** 请求状态：SUCCESS / ERROR / CANCELLED / REJECTED */
  status?: string
  /** 模型别名（模糊匹配） */
  aliasModel?: string
  /** 请求唯一标识 */
  requestId?: string
  /** 是否流式 */
  isStream?: boolean
  /** 是否发生重试 */
  hasRetry?: boolean
  /** 是否发生 Failover */
  hasFailover?: boolean
  page: number
  pageSize: number
}

/** 准入阶段追踪（鉴权 / 额度 / 限流） */
export interface AdmissionTrace {
  authEnabled?: boolean | null
  authStatus?: string | null
  apiKeyPrefix?: string | null
  apiKeyName?: string | null
  authRejectReason?: string | null
  quotaStatus?: string | null
  quotaDetail?: string | null
  rateLimitEnabled?: boolean | null
  rateLimitStatus?: string | null
  rpmLimit?: number | null
  rpmRemaining?: number | null
  hourlyLimit?: number | null
  hourlyRemaining?: number | null
  rateLimitDetail?: string | null
}

/** Auto 智能路由请求画像快照（后端 false/0 时省略字段，缺省即视为 false/0） */
export interface AutoProfileSnapshot {
  visionRequired?: boolean | null
  toolsRequired?: boolean | null
  toolChoiceRequired?: boolean | null
  reasoningRequired?: boolean | null
  jsonRequired?: boolean | null
  streamRequired?: boolean | null
  estimatedInputTokens?: number | null
  requestedOutputTokens?: number | null
  complexity?: string | null
  intent?: string | null
}

/** Auto 评分明细快照 */
export interface AutoScoreSnapshot {
  totalScore: number
  policyFitScore: number
  taskFitScore: number
  capabilityScore: number
  priorityScore: number
  reliabilityScore: number
  scoreBias?: number | null
}

/** 协议转换与直通信息 */
export interface ProtocolTransformInfo {
  sameProtocol: boolean
  requestProtocol?: string | null
  upstreamProtocol?: string | null
  summary?: string | null
  notes?: string[] | null
}

/** 进入执行链的候选规划信息 */
export interface PlannedCandidate {
  index: number
  providerCode?: string | null
  providerType?: string | null
  targetModel?: string | null
  priority?: number | null
  weight?: number | null
  rank?: number | null
  autoScore?: AutoScoreSnapshot | null
  selectionReason?: string | null
  keyPoolSize?: number | null
  keySelectionStrategy?: string | null
  selectedKeyMasked?: string | null
  selectedKeyRemark?: string | null
  keySelectionReason?: string | null
  protocolTransform?: ProtocolTransformInfo | null
}

/** 被提前过滤/淘汰的候选 */
export interface FilteredCandidate {
  providerCode?: string | null
  providerType?: string | null
  targetModel?: string | null
  stage?: string | null
  reason?: string | null
  param?: string | null
}

/** 路由决策追踪 */
export interface RouteDecisionTrace {
  requestedModel?: string | null
  requestProtocol?: string | null
  snapshotVersion?: number | null
  /** EXACT / GLOB / REGEX / AUTO / YAML / PASSTHROUGH / FAILED */
  branch?: string | null
  matchedRule?: string | null
  selectionBasis?: string | null
  autoProfile?: AutoProfileSnapshot | null
  totalRawCandidates?: number | null
  selectedCandidates?: PlannedCandidate[] | null
  filteredCandidates?: FilteredCandidate[] | null
}

/** 熔断器诊断信息 */
export interface CircuitBreakerInfo {
  state?: string | null
  failureRate?: number | null
  failureRateThreshold?: number | null
  slowCallRate?: number | null
  slowCallRateThreshold?: number | null
  bufferedCalls?: number | null
  failedCalls?: number | null
  slowCalls?: number | null
  minimumNumberOfCalls?: number | null
  waitDurationInOpenStateMs?: number | null
  remainingOpenMs?: number | null
  triggerReason?: string | null
  lastErrorMessage?: string | null
  lastErrorTime?: number | null
  simulated?: boolean | null
}

/** 同 Provider 429 Key 降级记录 */
export interface KeyDegradationEvent {
  step: number
  fromKeyMasked?: string | null
  fromKeyRemark?: string | null
  toKeyMasked?: string | null
  toKeyRemark?: string | null
  httpStatus?: number | null
  reason?: string | null
  durationMs?: number | null
  timestamp?: number | null
}

/** 指数退避重试事件 */
export interface RetryEvent {
  attempt: number
  maxRetries: number
  errorCode?: string | null
  httpStatus?: number | null
  reason?: string | null
  baseBackoffMs?: number | null
  timestamp?: number | null
}

/** Failover / 终止判定 */
export interface FailoverDecision {
  /** NONE / SWITCH_NEXT / FAST_FAIL / STREAM_ABORT / ALL_FAILED */
  action?: string | null
  reason?: string | null
  nextProviderCode?: string | null
  nextTargetModel?: string | null
}

/** 链路追踪候选尝试记录 */
export interface CandidateAttempt {
  /** 候选索引 */
  index: number
  /** 提供商编码 */
  providerCode: string | null
  /** 提供商类型 */
  providerType?: string | null
  /** 目标模型 */
  targetModel: string | null
  /** 尝试状态：SUCCESS / FAILED / CIRCUIT_OPEN / SKIPPED / STREAMING / STANDBY */
  status: string
  /** 错误消息 */
  errorMessage: string | null
  /** 上游HTTP状态码 */
  httpStatus: number | null
  /** 上游错误类型 */
  errorType: string | null
  /** 重试次数 */
  retryCount: number
  /** 尝试开始时间（毫秒时间戳） */
  attemptStartTime: number | null
  /** 尝试耗时（毫秒） */
  durationMs: number | null
  /** 初始选中 Key */
  selectedKeyMasked?: string | null
  selectedKeyRemark?: string | null
  keySelectionStrategy?: string | null
  keySelectionReason?: string | null
  protocolTransform?: ProtocolTransformInfo | null
  circuitBreaker?: CircuitBreakerInfo | null
  keyDegradations?: KeyDegradationEvent[] | null
  retryEvents?: RetryEvent[] | null
  failoverDecision?: FailoverDecision | null
  simulated?: boolean | null
}

/** 链路追踪详情 */
export interface TraceDetails {
  /** 最终选择的提供商编码 */
  finalProviderCode: string | null
  /** 最终选择的目标模型 */
  finalTargetModel: string | null
  /** 总尝试次数 */
  totalAttempts: number
  /** 总Failover次数 */
  totalFailovers: number
  /** 总重试次数 */
  totalRetries: number
  /** 熔断跳过次数 */
  circuitOpenSkippedCount: number
  /** 每个候选提供商的尝试记录 */
  candidateAttempts: CandidateAttempt[]
  /** Key 选择策略：ROUND_ROBIN / RANDOM / FALLBACK */
  keySelectionStrategy?: string | null
  /** Key 选择原因说明 */
  keySelectionReason?: string | null
  /** 准入阶段追踪 */
  admission?: AdmissionTrace | null
  /** 路由决策追踪 */
  routeDecision?: RouteDecisionTrace | null
}

/** 请求日志响应 */
export interface RequestLogRsp {
  id: number
  requestId: string
  aliasModel: string | null
  targetModel: string | null
  providerCode: string | null
  providerType: string | null
  responseProtocol: string | null
  requestPath: string | null
  httpMethod: string | null
  apiKeyPrefix: string | null
  /** 提供商 API Key 脱敏标识（前8后4） */
  providerApiKeyMasked: string | null
  /** 提供商 API Key 备注（查询时 JOIN 获取） */
  providerApiKeyRemark: string | null
  candidateCount: number | null
  attemptCount: number | null
  failoverCount: number | null
  retryCount: number | null
  circuitOpenSkippedCount: number | null
  rateLimitTriggered: boolean | null
  upstreamHttpStatus: number | null
  upstreamErrorType: string | null
  terminalStage: string | null
  /** 是否开启思考 */
  thinkingEnabled: boolean | null
  /** 思考深度 */
  thinkingDepth: string | null
  /** 是否映射思考 */
  thinkingMapped: boolean | null
  /** 详细链路追踪信息（JSON格式） */
  traceDetailsJson: string | null
  /** 首token响应时间（毫秒） */
  firstTokenLatencyMs: number | null
  isStream: boolean
  promptTokens: number | null
  cachedInputTokens: number | null
  completionTokens: number | null
  totalTokens: number | null
  durationMs: number | null
  status: string
  errorCode: string | null
  errorMessage: string | null
  sourceIp: string | null
  createTime: string
}
