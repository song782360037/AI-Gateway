<template>
  <ConsoleLayout>
    <div class="console-view">
      <!-- 顶部工具栏 -->
      <div class="page-toolbar">
        <div class="page-toolbar__summary">
          <p class="page-toolbar__desc">
            以当前登录身份走真实网关链路（路由 → 熔断 → Key 降级 → 上游），用于验证模型与路由配置。
            请求不关联 API Key、不扣额度，会计入仪表盘与请求日志。
          </p>
          <div v-if="options" class="inline-stats">
            <span>快照<strong>{{ options.snapshotLoaded ? `v${options.snapshotVersion}` : '未加载' }}</strong></span>
            <span>可用模型<strong>{{ options.models.length }}</strong></span>
          </div>
        </div>
        <div class="page-toolbar__actions">
          <el-button size="small" :loading="optionsLoading" @click="loadOptions">刷新模型列表</el-button>
          <el-button size="small" :disabled="messages.length === 0" @click="clearConversation">清空对话</el-button>
        </div>
      </div>

      <div v-if="options && !options.snapshotLoaded" class="syntax-note">
        路由快照尚未加载：模型将按 YAML 回退配置路由，结果可能不代表线上配置。
      </div>

      <!-- 左右双栏 -->
      <div class="playground-workspace">
        <!-- 左侧：请求参数 -->
        <aside class="builder-panel sheet">
          <div class="builder-head">
            <span class="builder-head__title">请求参数</span>
          </div>
          <div class="builder-body">
            <div class="field-row">
              <label class="field-label">模型 / 别名</label>
              <el-select
                v-model="form.model"
                filterable
                allow-create
                default-first-option
                clearable
                placeholder="选择别名或手填（如 auto / auto:key）"
                style="width: 100%"
              >
                <el-option
                  v-for="m in modelOptions"
                  :key="m.value"
                  :label="m.value"
                  :value="m.value"
                >
                  <div class="model-opt">
                    <span class="mono">{{ m.value }}</span>
                    <span class="model-opt__hint">{{ m.hint || m.category }}</span>
                  </div>
                </el-option>
              </el-select>
            </div>

            <div class="field-row">
              <label class="field-label">System 提示词（可选）</label>
              <el-input
                v-model="form.systemPrompt"
                type="textarea"
                :rows="4"
                placeholder="作为 messages 中的 system 消息随每轮请求发送"
              />
            </div>

            <div class="compact-2col">
              <div class="field-row">
                <label class="field-label">Temperature</label>
                <el-input-number
                  v-model="form.temperature"
                  :min="0"
                  :max="2"
                  :step="0.1"
                  :precision="2"
                  controls-position="right"
                  placeholder="默认"
                  style="width: 100%"
                />
              </div>
              <div class="field-row">
                <label class="field-label">Max tokens</label>
                <el-input-number
                  v-model="form.maxTokens"
                  :min="1"
                  :step="100"
                  :precision="0"
                  controls-position="right"
                  placeholder="默认"
                  style="width: 100%"
                />
              </div>
            </div>

            <div class="toggle-item">
              <span>流式输出</span>
              <el-switch v-model="form.stream" />
            </div>

            <div class="field-row">
              <label class="field-label">额外参数 JSON（可选，合并进请求体）</label>
              <el-input
                v-model="form.extraJson"
                class="raw-json-input"
                type="textarea"
                :rows="4"
                placeholder='例如 {"top_p": 0.9, "tools": [...]}'
              />
              <span v-if="extraJsonError" class="field-error">{{ extraJsonError }}</span>
            </div>

            <div class="builder-footer">
              <el-button
                v-if="streaming"
                type="danger"
                plain
                style="width: 100%"
                @click="stopStreaming"
              >
                停止生成
              </el-button>
              <el-button
                v-else
                type="primary"
                style="width: 100%"
                :disabled="!canSend"
                @click="send"
              >
                发送
              </el-button>
            </div>
          </div>
        </aside>

        <!-- 右侧：对话 -->
        <section class="chat-panel sheet">
          <div class="builder-head">
            <span class="builder-head__title">对话</span>
            <span class="result-meta">共 {{ messages.length }} 条 · Enter 发送 / Shift+Enter 换行</span>
          </div>

          <div ref="scrollRef" class="chat-scroll">
            <div v-if="messages.length === 0" class="result-empty">
              <p>选择模型后输入消息开始调试。回复下方会显示命中的 Provider、目标模型与 Key，并可一键打开全链路追踪。</p>
            </div>
            <div
              v-for="msg in messages"
              :key="msg.id"
              class="chat-msg"
              :class="`chat-msg--${msg.role}`"
            >
              <div class="chat-msg__head">
                <span class="chat-msg__role">{{ msg.role === 'user' ? '你' : '助手' }}</span>
                <span v-if="msg.model" class="chat-msg__model mono">{{ msg.model }}</span>
                <span v-if="msg.status === 'streaming'" class="status-badge status-badge--info">生成中</span>
                <span v-else-if="msg.status === 'error'" class="status-badge status-badge--err">失败</span>
                <span v-else-if="msg.status === 'cancelled'" class="status-badge status-badge--warn">已停止</span>
                <el-button
                  v-if="msg.role === 'assistant' && msg.content"
                  link
                  type="primary"
                  size="small"
                  @click="copyText(msg.content)"
                >
                  复制
                </el-button>
              </div>

              <div v-if="msg.role === 'user'" class="chat-msg__content">{{ msg.content }}</div>
              <template v-else>
                <div v-if="msg.content" class="chat-msg__content">
                  <MarkdownView :source="msg.content" />
                </div>
                <div v-else-if="msg.status === 'streaming'" class="chat-cursor">▍</div>

                <div v-if="msg.error" class="chat-msg__error">{{ msg.error }}</div>

                <div v-if="msg.meta" class="chat-msg__meta">
                  <span class="meta-chip">
                    通道<strong>{{ msg.meta.providerCode || '—' }}</strong>
                  </span>
                  <span class="meta-chip">
                    模型<strong>{{ msg.meta.targetModel || '—' }}</strong>
                  </span>
                  <span v-if="msg.meta.providerApiKeyMasked" class="meta-chip meta-chip--mono">
                    Key<strong>{{ msg.meta.providerApiKeyMasked }}</strong>
                  </span>
                  <span v-if="msg.meta.attemptCount != null" class="meta-chip">
                    尝试<strong>{{ msg.meta.attemptCount }}</strong>
                    <em v-if="msg.meta.failoverCount || msg.meta.retryCount">
                      （切换 {{ msg.meta.failoverCount ?? 0 }} / 重试 {{ msg.meta.retryCount ?? 0 }}）
                    </em>
                  </span>
                  <span v-if="msg.meta.firstTokenLatencyMs != null" class="meta-chip">
                    TTFT<strong>{{ msg.meta.firstTokenLatencyMs }}ms</strong>
                  </span>
                  <span v-if="msg.meta.durationMs != null" class="meta-chip">
                    耗时<strong>{{ formatDuration(msg.meta.durationMs) }}</strong>
                  </span>
                  <span v-if="msg.usage" class="meta-chip">
                    Token<strong>{{ msg.usage.prompt }} / {{ msg.usage.completion }}</strong>
                  </span>
                  <el-button link type="primary" size="small" @click="openTrace(msg)">
                    查看链路
                  </el-button>
                </div>
              </template>
            </div>
          </div>

          <div class="chat-input">
            <el-input
              v-model="input"
              type="textarea"
              :rows="3"
              resize="none"
              placeholder="输入消息…"
              @keydown.enter.exact.prevent="send"
            />
          </div>
        </section>
      </div>

      <TraceTimelineDrawer v-model="traceVisible" :loading="traceLoading" :data="traceData" />
    </div>
  </ConsoleLayout>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import ConsoleLayout from '../../layout/ConsoleLayout.vue'
import MarkdownView from '../../components/playground/MarkdownView.vue'
import TraceTimelineDrawer from '../log/TraceTimelineDrawer.vue'
import { fetchRoutePreviewOptions } from '../../api/route-preview'
import { fetchRequestLogDetail, fetchRequestLogPage } from '../../api/request-log'
import {
  PLAYGROUND_META_EVENT,
  chatPlayground,
  streamPlayground,
} from '../../api/playground'
import type { PlaygroundMeta, PlaygroundMessage, PlaygroundRequest } from '../../api/playground'
import type { RoutePreviewOptionsRsp } from '../../types/route-preview'
import type { RequestLogRsp } from '../../types/request-log'
import type { SseEvent } from '../../utils/stream'

type MessageStatus = 'streaming' | 'done' | 'error' | 'cancelled'

interface ChatMessage {
  id: number
  role: 'user' | 'assistant'
  content: string
  status: MessageStatus
  model?: string
  error?: string
  meta?: PlaygroundMeta | null
  usage?: { prompt: number; completion: number } | null
}

/** OpenAI Chat Completions 流式/非流式响应中本页用到的字段 */
interface ChatChunk {
  choices?: Array<{
    delta?: { content?: string | null }
    message?: { content?: string | null }
  }>
  usage?: { prompt_tokens?: number; completion_tokens?: number }
  error?: { message?: string } | string
}

const optionsLoading = ref(false)
const options = ref<RoutePreviewOptionsRsp | null>(null)

const form = reactive({
  model: '',
  systemPrompt: '',
  temperature: undefined as number | undefined,
  maxTokens: undefined as number | undefined,
  stream: true,
  extraJson: '',
})

const messages = ref<ChatMessage[]>([])
const input = ref('')
const streaming = ref(false)
const scrollRef = ref<HTMLElement | null>(null)
let seq = 0
let controller: AbortController | null = null

const traceVisible = ref(false)
const traceLoading = ref(false)
const traceData = ref<RequestLogRsp | null>(null)

const modelOptions = computed(() => options.value?.models ?? [])

const extraJsonError = computed(() => {
  const text = form.extraJson.trim()
  if (!text) {
    return ''
  }
  try {
    const parsed: unknown = JSON.parse(text)
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return '必须是 JSON 对象'
    }
    return ''
  } catch {
    return 'JSON 格式有误'
  }
})

const canSend = computed(
  () =>
    !streaming.value &&
    form.model.trim() !== '' &&
    input.value.trim() !== '' &&
    extraJsonError.value === '',
)

async function loadOptions() {
  optionsLoading.value = true
  try {
    options.value = await fetchRoutePreviewOptions()
  } catch {
    // 错误信息由请求拦截器统一处理
  } finally {
    optionsLoading.value = false
  }
}

function parseExtraParams(): Record<string, unknown> {
  const text = form.extraJson.trim()
  return text ? (JSON.parse(text) as Record<string, unknown>) : {}
}

function buildMessages(userText: string): PlaygroundMessage[] {
  // 只带上已完整结束的历史轮次；失败/被停止的半截回复不进入上下文
  const history: PlaygroundMessage[] = messages.value
    .filter((m) => m.role === 'user' || (m.role === 'assistant' && m.status === 'done' && m.content))
    .map((m) => ({ role: m.role, content: m.content }))

  const system = form.systemPrompt.trim()
  return [
    ...(system ? [{ role: 'system' as const, content: system }] : []),
    ...history,
    { role: 'user', content: userText },
  ]
}

function extractContent(response: unknown): string {
  const chunk = response as ChatChunk
  const content = chunk?.choices?.[0]?.message?.content
  return typeof content === 'string' ? content : ''
}

function handleStreamEvent(msg: ChatMessage, event: SseEvent) {
  if (event.event === PLAYGROUND_META_EVENT) {
    try {
      msg.meta = JSON.parse(event.data) as PlaygroundMeta
    } catch {
      // 忽略无法解析的归因事件
    }
    return
  }
  if (event.data === '[DONE]' || !event.data) {
    return
  }
  let chunk: ChatChunk
  try {
    chunk = JSON.parse(event.data) as ChatChunk
  } catch {
    return // 非 JSON 的保活内容
  }
  if (chunk.error) {
    msg.error = typeof chunk.error === 'string' ? chunk.error : chunk.error?.message || '上游返回错误'
    return
  }
  const delta = chunk.choices?.[0]?.delta?.content
  if (typeof delta === 'string') {
    msg.content += delta
  }
  if (chunk.usage) {
    msg.usage = {
      prompt: chunk.usage.prompt_tokens ?? 0,
      completion: chunk.usage.completion_tokens ?? 0,
    }
  }
}

async function send() {
  if (!canSend.value) {
    return
  }
  const userText = input.value.trim()
  const assistant = reactive<ChatMessage>({
    id: ++seq,
    role: 'assistant',
    content: '',
    status: 'streaming',
    model: form.model.trim(),
    meta: null,
    usage: null,
  })
  messages.value.push({ id: ++seq, role: 'user', content: userText, status: 'done' })
  messages.value.push(assistant)
  input.value = ''

  // 固定字段放在后面，额外参数无法覆盖 model / messages / stream
  const body: PlaygroundRequest = {
    ...parseExtraParams(),
    model: form.model.trim(),
    messages: buildMessages(userText),
    stream: form.stream,
    ...(form.temperature != null ? { temperature: form.temperature } : {}),
    ...(form.maxTokens != null ? { max_tokens: form.maxTokens } : {}),
  }

  streaming.value = true
  controller = new AbortController()
  try {
    if (form.stream) {
      await streamPlayground(body, (event) => handleStreamEvent(assistant, event), controller.signal)
    } else {
      const rsp = await chatPlayground(body)
      assistant.content = extractContent(rsp.response)
      assistant.meta = rsp.meta
    }
    assistant.status = assistant.error ? 'error' : 'done'
  } catch (err) {
    if (controller.signal.aborted) {
      assistant.status = 'cancelled'
    } else {
      assistant.status = 'error'
      assistant.error = (err as Error)?.message || '请求失败'
    }
  } finally {
    streaming.value = false
    controller = null
  }
}

function stopStreaming() {
  controller?.abort()
}

function clearConversation() {
  if (streaming.value) {
    stopStreaming()
  }
  messages.value = []
}

async function copyText(text: string) {
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success('已复制')
  } catch {
    ElMessage.error('复制失败')
  }
}

function formatDuration(ms: number) {
  return ms >= 1000 ? `${(ms / 1000).toFixed(2)}s` : `${ms}ms`
}

/** 统计是异步批量刷盘的（最长约 5 秒），按 requestId 轮询等待日志落库 */
async function openTrace(msg: ChatMessage) {
  const requestId = msg.meta?.requestId
  if (!requestId) {
    return
  }
  traceVisible.value = true
  traceLoading.value = true
  traceData.value = null
  try {
    for (let attempt = 0; attempt < 8; attempt++) {
      const page = await fetchRequestLogPage({ requestId, page: 1, pageSize: 1 })
      if (page.list.length > 0) {
        traceData.value = await fetchRequestLogDetail(page.list[0].id)
        return
      }
      await new Promise((resolve) => setTimeout(resolve, 1000))
    }
    ElMessage.warning('链路记录尚未生成，请稍后在请求日志中查看')
  } catch {
    ElMessage.error('加载链路详情失败')
  } finally {
    traceLoading.value = false
  }
}

function scrollToBottom() {
  const el = scrollRef.value
  if (el) {
    el.scrollTop = el.scrollHeight
  }
}

// 流式输出时持续跟随到底部
watch(
  () => messages.value.map((m) => m.content).join('\u0000'),
  () => nextTick(scrollToBottom),
)

onMounted(loadOptions)

onBeforeUnmount(() => {
  controller?.abort()
})
</script>

<style scoped>
.playground-workspace {
  display: grid;
  grid-template-columns: 360px minmax(0, 1fr);
  gap: 16px;
  align-items: stretch;
}

@media (max-width: 1120px) {
  .playground-workspace {
    grid-template-columns: 1fr;
  }
}

.builder-panel,
.chat-panel {
  overflow: hidden;
  display: flex;
  flex-direction: column;
}

.builder-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 12px 16px;
  background: var(--bg-subtle);
  border-bottom: 1px solid var(--border-subtle);
}

.builder-head__title {
  font-size: 13.5px;
  font-weight: 700;
  color: var(--ink-primary);
}

.result-meta {
  font-size: 12px;
  color: var(--ink-muted);
}

.builder-body {
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.field-row {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.field-label {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--ink-secondary);
}

.field-error {
  font-size: 11.5px;
  color: var(--status-err);
}

.model-opt {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  width: 100%;
}

.model-opt__hint {
  font-size: 11px;
  color: var(--ink-muted);
}

.compact-2col {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.toggle-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 7px 9px;
  border: 1px solid var(--border-subtle);
  border-radius: 8px;
  background: var(--bg-subtle);
  font-size: 12px;
  color: var(--ink-primary);
}

.raw-json-input :deep(textarea) {
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.5;
}

.builder-footer {
  padding-top: 4px;
  border-top: 1px dashed var(--border-subtle);
}

/* 对话区 */
.chat-scroll {
  flex: 1;
  min-height: 420px;
  max-height: calc(100vh - 290px);
  overflow-y: auto;
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.result-empty {
  padding: 48px 24px;
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
}

.result-empty p {
  margin: 0;
  font-size: 13px;
  color: var(--ink-secondary);
  max-width: 520px;
  line-height: 1.7;
}

.chat-msg {
  padding: 10px 14px;
  border-radius: var(--radius-lg);
  border: 1px solid var(--border-subtle);
  background: #ffffff;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.chat-msg--user {
  background: var(--accent-tint);
  border-color: var(--accent-border);
}

.chat-msg__head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.chat-msg__role {
  font-size: 12px;
  font-weight: 700;
  color: var(--ink-primary);
}

.chat-msg__model {
  font-size: 11px;
  color: var(--ink-muted);
}

.chat-msg__content {
  white-space: pre-wrap;
  color: var(--ink-primary);
  font-size: 13.5px;
  line-height: 1.7;
}

.chat-msg--assistant .chat-msg__content {
  white-space: normal;
}

.chat-cursor {
  color: var(--color-primary);
  font-size: 14px;
  animation: blink 1s steps(2) infinite;
}

@keyframes blink {
  to {
    opacity: 0;
  }
}

.chat-msg__error {
  font-size: 12.5px;
  color: var(--status-err);
  background: var(--status-err-bg);
  border-radius: var(--radius-sm);
  padding: 6px 10px;
  line-height: 1.6;
  word-break: break-word;
}

.chat-msg__meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  padding-top: 8px;
  border-top: 1px dashed var(--border-subtle);
}

.meta-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--bg-subtle);
  font-size: 11.5px;
  color: var(--ink-muted);
}

.meta-chip strong {
  color: var(--ink-primary);
  font-weight: 600;
}

.meta-chip em {
  font-style: normal;
  color: var(--ink-muted);
}

.meta-chip--mono strong {
  font-family: var(--font-mono);
  font-size: 11px;
}

.chat-input {
  padding: 10px 16px 14px;
  border-top: 1px solid var(--border-subtle);
}

.chat-input :deep(textarea) {
  font-family: inherit;
  font-size: 13.5px;
  line-height: 1.6;
}
</style>
