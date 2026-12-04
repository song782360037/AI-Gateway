import { describe, it, expect, vi, beforeEach } from 'vitest'

vi.mock('../../utils/request', () => ({
  getCsrfToken: vi.fn().mockResolvedValue('csrf-token'),
}))

vi.mock('../../utils/auth-state', () => ({
  markAuthRefreshRequired: vi.fn(),
}))

import { getCsrfToken } from '../../utils/request'
import { markAuthRefreshRequired } from '../../utils/auth-state'
import { buildUrl, extractSseEvents, postSse } from '../../utils/stream'
import type { SseEvent } from '../../utils/stream'

/** 用一段完整/分片的 SSE 文本构造 fetch 响应 */
function sseResponse(chunks: string[], init?: ResponseInit) {
  const encoder = new TextEncoder()
  const stream = new ReadableStream<Uint8Array>({
    start(controller) {
      for (const chunk of chunks) {
        controller.enqueue(encoder.encode(chunk))
      }
      controller.close()
    },
  })
  return new Response(stream, {
    status: 200,
    headers: { 'Content-Type': 'text/event-stream' },
    ...init,
  })
}

async function collect(chunks: string[]): Promise<SseEvent[]> {
  const events: SseEvent[] = []
  const fetchMock = vi.fn().mockResolvedValue(sseResponse(chunks))
  vi.stubGlobal('fetch', fetchMock)
  await postSse('/admin/playground/stream', { model: 'm' }, { onEvent: (e) => events.push(e) })
  vi.unstubAllGlobals()
  return events
}

describe('SSE 流式请求', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  describe('buildUrl', () => {
    it('base 与 path 之间只保留一个斜杠，结果为同源绝对路径', () => {
      expect(buildUrl('/admin/playground/stream')).toBe('/admin/playground/stream')
    })
  })

  describe('extractSseEvents', () => {
    it('解析命名事件、默认事件，并忽略注释', () => {
      const text =
        ': keep-alive\n' +
        'event: x-gateway-meta\n' +
        'data: {"requestId":"r1"}\n' +
        '\n' +
        'data: [DONE]\n' +
        '\n'

      expect(extractSseEvents(text)).toEqual({
        events: [
          { event: 'x-gateway-meta', data: '{"requestId":"r1"}' },
          { event: '', data: '[DONE]' },
        ],
        rest: '',
      })
    })

    it('不完整的尾帧留在 rest 中等待后续分片', () => {
      const result = extractSseEvents('data: a\n\ndata: {"par')
      expect(result.events).toEqual([{ event: '', data: 'a' }])
      expect(result.rest).toBe('data: {"par')
    })

    it('多行 data 以换行拼接，兼容 CRLF', () => {
      const result = extractSseEvents('data: line1\r\ndata: line2\r\n\r\n')
      expect(result.events).toEqual([{ event: '', data: 'line1\nline2' }])
    })
  })

  describe('postSse', () => {
    it('跨 chunk 边界的事件被正确拼接并逐个回调', async () => {
      const events = await collect([
        'data: {"choices":[{"delta":{"content":"He"}}]}\n\nda',
        'ta: {"choices":[{"delta":{"content":"llo"}}]}\n\ndata: [DONE]\n\n',
      ])

      expect(events).toHaveLength(3)
      expect(events[2]).toEqual({ event: '', data: '[DONE]' })
      expect(JSON.parse(events[0].data).choices[0].delta.content).toBe('He')
      expect(JSON.parse(events[1].data).choices[0].delta.content).toBe('llo')
    })

    it('流结束时没有空行结尾的最后一个事件也会被分发', async () => {
      const events = await collect(['event: x-gateway-meta\ndata: {"requestId":"r9"}'])
      expect(events).toEqual([{ event: 'x-gateway-meta', data: '{"requestId":"r9"}' }])
    })

    it('请求携带 CSRF 头与凭据', async () => {
      const fetchMock = vi.fn().mockResolvedValue(sseResponse([]))
      vi.stubGlobal('fetch', fetchMock)

      await postSse('/admin/playground/stream', { model: 'm' }, { onEvent: () => {} })

      const [url, init] = fetchMock.mock.calls[0]
      // 必须是同源绝对路径：以 "//" 开头会被当作协议相对地址而被 CSP 拦截
      expect(url).toBe('/admin/playground/stream')
      expect(init.credentials).toBe('include')
      expect(init.headers['X-CSRF-Token']).toBe('csrf-token')
      expect(init.headers['Accept']).toBe('text/event-stream')
      expect(init.body).toBe('{"model":"m"}')
      expect(getCsrfToken).toHaveBeenCalled()
      vi.unstubAllGlobals()
    })

    it('非 2xx：优先取 R 包装的 message', async () => {
      vi.stubGlobal(
        'fetch',
        vi.fn().mockResolvedValue(
          new Response(JSON.stringify({ success: false, code: 'MODEL_NOT_FOUND', message: '模型不存在' }), {
            status: 404,
          }),
        ),
      )

      await expect(
        postSse('/admin/playground/stream', {}, { onEvent: () => {} }),
      ).rejects.toThrow('模型不存在')
      vi.unstubAllGlobals()
    })

    it('非 2xx：回退到 OpenAI 风格的 error.message', async () => {
      vi.stubGlobal(
        'fetch',
        vi.fn().mockResolvedValue(
          new Response(JSON.stringify({ error: { message: 'rate limited', type: 'rate_limit' } }), {
            status: 429,
          }),
        ),
      )

      await expect(
        postSse('/admin/playground/stream', {}, { onEvent: () => {} }),
      ).rejects.toThrow('rate limited')
      vi.unstubAllGlobals()
    })

    it('401：标记需要刷新登录态', async () => {
      vi.stubGlobal(
        'fetch',
        vi.fn().mockResolvedValue(new Response('', { status: 401 })),
      )

      await expect(
        postSse('/admin/playground/stream', {}, { onEvent: () => {} }),
      ).rejects.toThrow('未登录')
      expect(markAuthRefreshRequired).toHaveBeenCalled()
      vi.unstubAllGlobals()
    })
  })
})
