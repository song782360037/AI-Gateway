import request from '../utils/request'
import { postSse } from '../utils/stream'
import type { SseEvent } from '../utils/stream'

/** 流结束时后端追加的归因事件名（AdminPlaygroundController.META_EVENT） */
export const PLAYGROUND_META_EVENT = 'x-gateway-meta'

/** 路由归因信息：命中的 Provider / 目标模型 / Key 与治理计数 */
export interface PlaygroundMeta {
  requestId: string | null
  providerCode: string | null
  providerType: string | null
  targetModel: string | null
  providerApiKeyMasked: string | null
  providerKeyId: number | null
  candidateCount: number | null
  attemptCount: number | null
  failoverCount: number | null
  retryCount: number | null
  circuitOpenSkippedCount: number | null
  firstTokenLatencyMs: number | null
  durationMs: number | null
}

export interface PlaygroundChatRsp {
  /** 网关返回的 OpenAI Chat Completions 响应（原样） */
  response: unknown
  meta: PlaygroundMeta
}

export interface PlaygroundMessage {
  role: 'system' | 'user' | 'assistant'
  content: string
}

/** 请求体即 OpenAI Chat Completions 请求，额外参数通过索引签名透传 */
export interface PlaygroundRequest {
  model: string
  messages: PlaygroundMessage[]
  stream?: boolean
  temperature?: number
  max_tokens?: number
  [key: string]: unknown
}

/** 流式聊天：逐事件回调，signal 用于停止 */
export function streamPlayground(
  body: PlaygroundRequest,
  onEvent: (event: SseEvent) => void,
  signal?: AbortSignal,
) {
  return postSse('/admin/playground/stream', body, { onEvent, signal })
}

/** 非流式聊天 */
export function chatPlayground(body: PlaygroundRequest) {
  return request.post<PlaygroundRequest, PlaygroundChatRsp>('/admin/playground/chat', body)
}
