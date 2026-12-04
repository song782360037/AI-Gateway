import { markAuthRefreshRequired } from './auth-state'
import { getCsrfToken } from './request'

const CSRF_HEADER_NAME = 'X-CSRF-Token'

/**
 * 拼接接口地址：与 axios 的 baseURL 合并规则一致（base 末尾与 path 开头的斜杠只保留一个）。
 * 直接字符串相加会把 "/" + "/admin/x" 变成 "//admin/x"，被浏览器解析为协议相对地址（主机名 admin），
 * 触发 CSP connect-src 拦截。
 */
export function buildUrl(path: string): string {
  const base = (import.meta.env.VITE_API_BASE ?? '').replace(/\/+$/, '')
  return `${base}/${path.replace(/^\/+/, '')}`
}

/** 解析后的单个 SSE 事件；event 为空串表示未命名（默认 message）事件 */
export interface SseEvent {
  event: string
  data: string
}

export interface PostSseOptions {
  /** 中止信号：用户点击停止时中断流 */
  signal?: AbortSignal
  /** 每解析出一个事件就回调一次 */
  onEvent: (event: SseEvent) => void
}

/**
 * 从已缓冲的文本中切出完整的 SSE 事件（以空行分隔），返回剩余的不完整片段。
 * 独立导出便于单测，不依赖流式读取。
 */
export function extractSseEvents(buffer: string): { events: SseEvent[]; rest: string } {
  const events: SseEvent[] = []
  let rest = buffer
  // 兼容 \r\n 与 \n 换行；空行（连续两个换行）标志一个事件结束
  const frameSeparator = /\r?\n\r?\n/
  let match = rest.match(frameSeparator)
  while (match && match.index !== undefined) {
    const frame = rest.slice(0, match.index)
    rest = rest.slice(match.index + match[0].length)
    const event = parseFrame(frame)
    if (event) {
      events.push(event)
    }
    match = rest.match(frameSeparator)
  }
  return { events, rest }
}

/** 解析单个 SSE 帧：忽略注释行，data 多行以 \n 拼接；没有 data 的帧返回 null */
function parseFrame(frame: string): SseEvent | null {
  let event = ''
  const dataLines: string[] = []
  for (const rawLine of frame.split(/\r?\n/)) {
    if (!rawLine || rawLine.startsWith(':')) {
      continue
    }
    const colonIndex = rawLine.indexOf(':')
    const field = colonIndex === -1 ? rawLine : rawLine.slice(0, colonIndex)
    let value = colonIndex === -1 ? '' : rawLine.slice(colonIndex + 1)
    // 规范：值开头的单个空格要去掉
    if (value.startsWith(' ')) {
      value = value.slice(1)
    }
    if (field === 'event') {
      event = value
    } else if (field === 'data') {
      dataLines.push(value)
    }
  }
  if (dataLines.length === 0) {
    return null
  }
  return { event, data: dataLines.join('\n') }
}

/**
 * POST 并以 SSE 方式消费响应（fetch 流式读取，不走 axios：axios 的 15s 超时与 JSON 拦截器都不适合长连接）。
 * 自动携带 Admin 会话 Cookie 与 CSRF 头；非 2xx 时解析错误体并抛错。
 */
export async function postSse(
  url: string,
  body: unknown,
  options: PostSseOptions,
): Promise<void> {
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    Accept: 'text/event-stream',
  }
  const csrfToken = await getCsrfToken()
  if (csrfToken) {
    headers[CSRF_HEADER_NAME] = csrfToken
  }

  let response: Response
  try {
    response = await fetch(buildUrl(url), {
      method: 'POST',
      headers,
      body: JSON.stringify(body),
      credentials: 'include',
      signal: options.signal,
    })
  } catch (err) {
    if ((err as Error)?.name === 'AbortError') {
      throw err
    }
    throw new Error('网络异常，请稍后重试')
  }

  if (!response.ok) {
    throw await buildHttpError(response)
  }

  const reader = response.body?.getReader()
  if (!reader) {
    throw new Error('浏览器不支持流式读取')
  }

  const decoder = new TextDecoder()
  let buffer = ''
  try {
    for (;;) {
      const { done, value } = await reader.read()
      if (done) {
        break
      }
      buffer += decoder.decode(value, { stream: true })
      const { events, rest } = extractSseEvents(buffer)
      buffer = rest
      for (const event of events) {
        options.onEvent(event)
      }
    }
    // 流结束：冲掉解码器剩余字节，并处理最后一段没有以空行结尾的事件
    buffer += decoder.decode()
    for (const event of extractSseEvents(`${buffer}\n\n`).events) {
      options.onEvent(event)
    }
  } finally {
    reader.releaseLock()
  }
}

/** 非 2xx：按 R<T>（message）或 OpenAI 错误体（error.message）提取可读信息 */
async function buildHttpError(response: Response): Promise<Error> {
  if (response.status === 401) {
    markAuthRefreshRequired()
    return new Error('未登录或登录状态已失效')
  }
  const text = await response.text().catch(() => '')
  if (text) {
    try {
      const json = JSON.parse(text) as {
        message?: string
        error?: { message?: string } | string
      }
      const message =
        json.message ||
        (typeof json.error === 'string' ? json.error : json.error?.message) ||
        text
      return new Error(message)
    } catch {
      return new Error(text)
    }
  }
  return new Error(`请求失败（HTTP ${response.status}）`)
}
