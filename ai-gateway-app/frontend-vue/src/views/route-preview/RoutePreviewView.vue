<template>
  <ConsoleLayout>
    <div class="console-view">
      <!-- 顶部工具栏 -->
      <div class="page-toolbar">
        <div class="page-toolbar__summary">
          <p class="page-toolbar__desc">
            纯只读预演：不向任何上游发请求、不消耗额度、不递增限流或轮询指针；支持注入假设故障（What-If）实时观察熔断、Key 降级与 Failover 路径。
          </p>
          <div v-if="options" class="inline-stats">
            <span>快照<strong>{{ options.snapshotLoaded ? `v${options.snapshotVersion}` : '未加载' }}</strong></span>
            <span class="stat-ok">活跃通道<strong>{{ options.providers.length }}</strong></span>
            <span>退避重试上限<strong>{{ options.defaultMaxRetries }}</strong></span>
            <span v-if="options.openCircuits.length > 0" class="stat-err">
              异常熔断<strong>{{ options.openCircuits.length }}</strong>
            </span>
          </div>
        </div>
        <div class="page-toolbar__actions">
          <el-button size="small" :loading="optionsLoading" @click="loadOptions">刷新快照与熔断状态</el-button>
          <el-button type="primary" size="small" :loading="simulating" @click="runSimulation">
            开始预演推算
          </el-button>
        </div>
      </div>

      <!-- 来源请求提示条（从请求日志一键带入时展示） -->
      <div v-if="replayedFromRequestId" class="syntax-note replay-banner">
        <span>
          已从请求日志 <code class="mono">{{ replayedFromRequestId }}</code> 带入基础参数并自动完成当前配置下的预演。
        </span>
        <el-button link type="primary" size="small" @click="replayedFromRequestId = ''">关闭提示</el-button>
      </div>

      <!-- 实时异常熔断器提醒 -->
      <div v-if="options && options.openCircuits.length > 0" class="circuit-alert">
        <div class="circuit-alert__title">⚡ 当前线上存在 {{ options.openCircuits.length }} 个异常熔断通道（预演将实时纳入计算）</div>
        <div class="circuit-alert__list">
          <span
            v-for="item in options.openCircuits"
            :key="`${item.providerCode}:${item.targetModel}`"
            class="circuit-pill"
          >
            <strong class="mono">{{ item.providerCode }} / {{ item.targetModel }}</strong>
            <span>{{ item.diagnostics.state }}</span>
            <span v-if="item.diagnostics.triggerReason" class="circuit-pill__reason">
              · {{ item.diagnostics.triggerReason }}
            </span>
          </span>
        </div>
      </div>

      <!-- 左右双栏主体 -->
      <div class="preview-workspace">
        <!-- 左侧：请求构造与 What-If 故障配置 -->
        <aside class="builder-panel sheet">
          <div class="builder-head">
            <span class="builder-head__title">模拟请求构造</span>
            <div class="segmented" role="tablist" aria-label="构造模式">
              <button
                type="button"
                class="segmented__item"
                :class="{ 'is-active': form.mode === 'STRUCTURED' }"
                @click="switchMode('STRUCTURED')"
              >
                结构化表单
              </button>
              <button
                type="button"
                class="segmented__item"
                :class="{ 'is-active': form.mode === 'RAW_JSON' }"
                @click="switchMode('RAW_JSON')"
              >
                原始 JSON
              </button>
            </div>
          </div>

          <div class="builder-body">
            <!-- 公共：入站协议 + API Key 预检 -->
            <div class="field-row">
              <label class="field-label">入站协议</label>
              <el-select v-model="form.protocol" style="width: 100%" @change="onProtocolChange">
                <el-option label="OpenAI Chat (/v1/chat/completions)" value="openai-chat" />
                <el-option label="OpenAI Responses (/v1/responses)" value="openai-responses" />
                <el-option label="Anthropic Messages (/v1/messages)" value="anthropic" />
                <el-option label="Google Gemini (/v1beta/models/...)" value="gemini" />
                <el-option label="OpenAI Embedding (/v1/embeddings)" value="openai-embedding" />
                <el-option label="Rerank (/v1/rerank)" value="rerank" />
              </el-select>
            </div>

            <!-- 模型选择（STRUCTURED 必填，RAW_JSON 可选覆写/Gemini 路径模型） -->
            <div class="field-row">
              <label class="field-label">
                {{ form.mode === 'STRUCTURED' ? '请求模型 / 别名' : '模型名（可选，Gemini 路径或留空从 JSON 读取）' }}
              </label>
              <el-select
                v-model="form.model"
                filterable
                allow-create
                default-first-option
                clearable
                placeholder="选择已有别名、auto / auto:key，或手填测试透传/正则"
                style="width: 100%"
              >
                <el-option
                  v-for="m in options?.models ?? []"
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

            <!-- 网关 API Key 预检（可选） -->
            <div class="field-row">
              <label class="field-label">网关 API Key 预检（可选，只读校验状态/额度/限流）</label>
              <el-select
                v-model="form.apiKeyConfigId"
                clearable
                filterable
                placeholder="不指定（跳过鉴权拦截，直接推演路由）"
                style="width: 100%"
              >
                <el-option
                  v-for="k in options?.apiKeys ?? []"
                  :key="k.id"
                  :label="`${k.name} (${k.keyPrefix}) [${k.status}]`"
                  :value="k.id"
                />
              </el-select>
            </div>

            <!-- 模式 A：结构化表单 -->
            <template v-if="form.mode === 'STRUCTURED'">
              <div class="section-divider">请求特征与能力约束</div>

              <div class="toggle-grid">
                <label class="toggle-item">
                  <span>流式输出 (stream)</span>
                  <el-switch v-model="form.stream" size="small" />
                </label>
                <label class="toggle-item">
                  <span>视觉输入 (vision)</span>
                  <el-switch v-model="form.vision" size="small" />
                </label>
                <label v-if="form.vision" class="toggle-item">
                  <span>外部 HTTP 图片 URL</span>
                  <el-switch v-model="form.remoteHttpImage" size="small" />
                </label>
                <label class="toggle-item">
                  <span>工具调用 (tools)</span>
                  <el-switch v-model="form.tools" size="small" />
                </label>
                <label class="toggle-item">
                  <span>强制工具 (required)</span>
                  <el-switch v-model="form.toolChoiceRequired" size="small" />
                </label>
                <label class="toggle-item">
                  <span>开启思考 (reasoning)</span>
                  <el-switch v-model="form.reasoning" size="small" />
                </label>
                <label class="toggle-item">
                  <span>JSON 输出格式</span>
                  <el-switch v-model="form.jsonOutput" size="small" />
                </label>
              </div>

              <div v-if="form.reasoning" class="compact-2col">
                <div class="field-row">
                  <label class="field-label">思考 Effort</label>
                  <el-select v-model="form.reasoningEffort" clearable placeholder="默认" size="small">
                    <el-option label="low" value="low" />
                    <el-option label="medium" value="medium" />
                    <el-option label="high" value="high" />
                    <el-option label="xhigh" value="xhigh" />
                  </el-select>
                </div>
                <div class="field-row">
                  <label class="field-label">思考预算 Tokens</label>
                  <el-input-number
                    v-model="form.reasoningBudgetTokens"
                    :min="0"
                    :step="1024"
                    size="small"
                    controls-position="right"
                    style="width: 100%"
                  />
                </div>
              </div>

              <div class="compact-2col">
                <div class="field-row">
                  <label class="field-label">多候选数 (n)</label>
                  <el-input-number
                    v-model="form.n"
                    :min="1"
                    :max="16"
                    size="small"
                    controls-position="right"
                    style="width: 100%"
                  />
                </div>
                <div class="field-row">
                  <label class="field-label">Auto 路由意图 (intent)</label>
                  <el-select v-model="form.intent" clearable placeholder="自动推断" size="small">
                    <el-option label="BALANCED (均衡)" value="BALANCED" />
                    <el-option label="FAST (低延迟)" value="FAST" />
                    <el-option label="CHEAP (低成本)" value="CHEAP" />
                    <el-option label="QUALITY (高质量)" value="QUALITY" />
                    <el-option label="AGENT (工具代理)" value="AGENT" />
                    <el-option label="VISION (视觉多模态)" value="VISION" />
                  </el-select>
                </div>
              </div>

              <div class="compact-2col">
                <div class="field-row">
                  <label class="field-label">估算输入 Tokens</label>
                  <el-input-number
                    v-model="form.estimatedInputTokens"
                    :min="0"
                    :step="1000"
                    size="small"
                    controls-position="right"
                    style="width: 100%"
                  />
                </div>
                <div class="field-row">
                  <label class="field-label">最大输出 Tokens</label>
                  <el-input-number
                    v-model="form.requestedOutputTokens"
                    :min="0"
                    :step="512"
                    size="small"
                    controls-position="right"
                    style="width: 100%"
                  />
                </div>
              </div>
            </template>

            <!-- 模式 B：原始协议 JSON -->
            <template v-else>
              <div class="json-toolbar">
                <span class="field-label">原始协议请求体 JSON</span>
                <div class="json-templates">
                  <button type="button" class="tpl-btn" @click="fillTemplate">填充当前协议示例</button>
                  <button type="button" class="tpl-btn" @click="formatRawJson">格式化</button>
                </div>
              </div>
              <el-input
                v-model="form.rawJson"
                type="textarea"
                :rows="11"
                placeholder="粘贴 OpenAI / Anthropic / Gemini 原始请求 JSON，后端将调用真实 ProtocolAdapter.parse() 解析"
                class="raw-json-input"
              />
            </template>

            <!-- What-If 假设故障推演区 -->
            <div class="section-divider">
              <span>What-If 假设故障推演</span>
              <span v-if="faultInjections.length > 0" class="fault-count num">{{ faultInjections.length }}</span>
            </div>

            <div class="fault-editor">
              <div v-if="faultInjections.length === 0" class="fault-empty">
                当前为纯只读推演。可添加假设故障，或在右侧候选卡片上直接点击快捷按钮模拟熔断 / 429 / 500 / 401。
              </div>

              <div v-for="(fault, idx) in faultInjections" :key="idx" class="fault-item">
                <div class="fault-item__row">
                  <el-select
                    v-model="fault.providerCode"
                    placeholder="选择通道"
                    size="small"
                    filterable
                    style="flex: 1"
                  >
                    <el-option
                      v-for="p in options?.providers ?? []"
                      :key="p.providerCode"
                      :label="p.noAuth ? `${p.providerCode}（无需 Key）` : p.providerCode"
                      :value="p.providerCode"
                    />
                  </el-select>
                  <el-select v-model="fault.faultType" size="small" style="flex: 1.2">
                    <el-option label="⚡ 熔断已打开" value="CIRCUIT_OPEN" />
                    <el-option label="429 限流 (Key降级)" value="RATE_LIMIT_429" />
                    <el-option label="500 服务端错误 (重试→切换)" value="SERVER_ERROR_500" />
                    <el-option label="请求超时 (重试→切换)" value="TIMEOUT" />
                    <el-option label="401 认证失败 (快速失败)" value="AUTH_ERROR_401" />
                    <el-option label="400 参数错误 (快速失败)" value="BAD_REQUEST_400" />
                    <el-option label="404 模型不存在 (快速失败)" value="NOT_FOUND_404" />
                    <el-option label="上下文超限 (允许切换)" value="CONTEXT_LENGTH_EXCEEDED" />
                    <el-option label="流式首Token后中断 (禁止切换)" value="STREAM_MID_ERROR" />
                  </el-select>
                  <el-button link type="danger" size="small" @click="removeFault(idx)">删除</el-button>
                </div>

                <div class="fault-item__extra">
                  <el-input
                    v-model.trim="fault.targetModel"
                    size="small"
                    placeholder="限定目标模型（留空匹配该通道全部模型）"
                    style="flex: 1"
                  />
                  <el-input-number
                    v-if="fault.faultType === 'RATE_LIMIT_429'"
                    v-model="fault.rateLimitFailKeys"
                    :min="0"
                    :max="20"
                    size="small"
                    controls-position="right"
                    placeholder="限流Key数(空=全耗尽)"
                    style="width: 145px"
                  />
                </div>
              </div>

              <div class="fault-actions">
                <el-button size="small" @click="addEmptyFault">+ 添加假设故障</el-button>
                <el-button v-if="faultInjections.length > 0" link type="info" size="small" @click="clearFaults">
                  清空假设恢复纯只读
                </el-button>
              </div>
            </div>

            <div class="builder-footer">
              <el-button type="primary" style="width: 100%" :loading="simulating" @click="runSimulation">
                {{ faultInjections.length > 0 ? '运行假设故障推演 (What-If)' : '运行全链路只读预览' }}
              </el-button>
            </div>
          </div>
        </aside>

        <!-- 右侧：实时可视化决策流图 + 详情瀑布 -->
        <section ref="resultRootRef" class="result-panel">
          <div v-if="simulating && !result" class="sheet result-placeholder">
            <el-skeleton :rows="12" animated />
          </div>

          <div v-else-if="simError" class="sheet result-error">
            <strong>推演请求失败</strong>
            <p>{{ simError }}</p>
            <el-button type="primary" size="small" @click="runSimulation">重试</el-button>
          </div>

          <template v-else-if="result">
            <!-- 推演结果总览头 -->
            <div class="sheet result-summary">
              <div class="result-summary__top">
                <div class="result-summary__title">
                  <span
                    class="status-badge"
                    :class="result.previewMode === 'WHAT_IF' ? 'status-badge--warn' : 'status-badge--info'"
                  >
                    {{ result.previewMode === 'WHAT_IF' ? `What-If 假设推演 (${result.activeFaultCount} 项故障)` : '纯只读预演' }}
                  </span>
                  <span class="status-badge" :class="overallBadgeClass">
                    {{ overallSummaryText }}
                  </span>
                  <span v-if="result.snapshotVersion != null" class="mono result-meta">
                    快照 v{{ result.snapshotVersion }} ({{ result.snapshotSource || '-' }})
                  </span>
                </div>
                <div v-if="result.finalProviderCode" class="result-final">
                  <span>预期最终命中：</span>
                  <strong class="mono">{{ result.finalProviderCode }}</strong>
                  <span class="proto-token">{{ providerLabel(result.finalProviderType) }}</span>
                  <span class="mono">{{ result.finalTargetModel }}</span>
                </div>
              </div>

              <div v-if="result.errorMessage" class="result-error-banner">
                <strong v-if="result.errorCode" class="mono">{{ result.errorCode }}</strong>
                <span>{{ result.errorMessage }}</span>
              </div>

              <!-- 解析特征摘要 -->
              <div v-if="result.parsedRequest" class="parsed-strip">
                <span class="parsed-chip mono">model={{ result.parsedRequest.model }}</span>
                <span class="parsed-chip">协议: {{ result.parsedRequest.protocol }}</span>
                <span class="parsed-chip">{{ result.parsedRequest.stream ? '流式' : '非流式' }}</span>
                <span class="parsed-chip num">消息 {{ result.parsedRequest.messageCount }}</span>
                <span v-if="result.parsedRequest.toolCount > 0" class="parsed-chip num">
                  工具 {{ result.parsedRequest.toolCount }}
                </span>
                <span class="parsed-chip num">
                  估算输入 {{ result.parsedRequest.estimatedInputTokens.toLocaleString() }} tok
                </span>
                <span v-if="result.parsedRequest.n && result.parsedRequest.n > 1" class="parsed-chip num">
                  n={{ result.parsedRequest.n }}
                </span>
              </div>
            </div>

            <!-- 共享横向决策流图 -->
            <TraceDecisionFlow
              :model="result.requestedModel"
              :protocol="result.requestProtocol"
              :is-stream="result.stream"
              :thinking-enabled="result.thinkingEnabled"
              :overall-status="result.overallStatus"
              :terminal-stage="result.terminalStage"
              :api-key-prefix="result.traceDetails?.admission?.apiKeyPrefix"
              :candidate-count="result.traceDetails?.routeDecision?.selectedCandidates?.length ?? 0"
              :retry-count="result.traceDetails?.totalRetries ?? 0"
              :failover-count="result.traceDetails?.totalFailovers ?? 0"
              :circuit-open-skipped-count="result.traceDetails?.circuitOpenSkippedCount ?? 0"
              :trace-details="result.traceDetails"
              :active-section="activeSection"
              :is-preview="true"
              @select-section="scrollToSection"
            />

            <!-- 共享准入 / 路由筛选 / 执行瀑布明细（支持快捷点击注入假设故障） -->
            <TraceWaterfallPanel
              :trace-details="result.traceDetails"
              :key-pool-previews="result.keyPoolPreviews"
              :is-preview="true"
              :allow-quick-fault="true"
              @inject-fault="onQuickInjectFault"
            />
          </template>

          <div v-else class="sheet result-empty">
            <strong>配置左侧模拟请求，点击「运行全链路只读预览」</strong>
            <p>可完整查看该请求将命中的路由规则、被淘汰的候选原因、实时熔断状态、Key 池降级次序及跨通道 Failover 路径。</p>
          </div>
        </section>
      </div>
    </div>
  </ConsoleLayout>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import ConsoleLayout from '../../layout/ConsoleLayout.vue'
import TraceDecisionFlow from '../../components/trace/TraceDecisionFlow.vue'
import TraceWaterfallPanel from '../../components/trace/TraceWaterfallPanel.vue'
import { fetchRoutePreviewOptions, simulateRoutePreview } from '../../api/route-preview'
import type {
  FaultInjectionReq,
  RoutePreviewMode,
  RoutePreviewOptionsRsp,
  RoutePreviewReq,
  RoutePreviewRsp,
} from '../../types/route-preview'
import { providerLabel, statusLabel } from '../../utils/request-log'

const route = useRoute()

const optionsLoading = ref(false)
const options = ref<RoutePreviewOptionsRsp | null>(null)
const simulating = ref(false)
const simError = ref('')
const result = ref<RoutePreviewRsp | null>(null)
const activeSection = ref('routing')
const resultRootRef = ref<HTMLElement | null>(null)
const replayedFromRequestId = ref('')

const form = reactive<RoutePreviewReq>({
  mode: 'STRUCTURED',
  protocol: 'openai-chat',
  model: '',
  rawJson: '',
  apiKeyConfigId: null,
  stream: false,
  n: 1,
  vision: false,
  remoteHttpImage: false,
  tools: false,
  toolChoiceRequired: false,
  reasoning: false,
  reasoningEffort: '',
  reasoningBudgetTokens: null,
  jsonOutput: false,
  estimatedInputTokens: 200,
  requestedOutputTokens: 1024,
  intent: '',
})

const faultInjections = ref<FaultInjectionReq[]>([])

const overallBadgeClass = computed(() => {
  if (!result.value) return 'status-badge--muted'
  if (result.value.overallStatus === 'SUCCESS') {
    const td = result.value.traceDetails
    if ((td?.totalFailovers ?? 0) > 0 || (td?.circuitOpenSkippedCount ?? 0) > 0 || (td?.totalRetries ?? 0) > 0) {
      return 'status-badge--warn'
    }
    return 'status-badge--ok'
  }
  return 'status-badge--err'
})

const overallSummaryText = computed(() => {
  if (!result.value) return '-'
  if (result.value.overallStatus === 'SUCCESS') {
    const td = result.value.traceDetails
    if ((td?.totalFailovers ?? 0) > 0 || (td?.circuitOpenSkippedCount ?? 0) > 0) {
      return '预期降级后成功'
    }
    if (td?.candidateAttempts?.some((a) => (a.keyDegradations?.length ?? 0) > 0)) {
      return '预期 Key 降级后成功'
    }
    return '预期成功'
  }
  return `预期${statusLabel(result.value.overallStatus)}`
})

function buildTemplateJson(protocol: string, model: string): string {
  const m = model || 'gpt-4o'
  switch (protocol) {
    case 'anthropic':
      return JSON.stringify(
        {
          model: m,
          max_tokens: 1024,
          stream: true,
          thinking: { type: 'enabled', budget_tokens: 4096 },
          messages: [{ role: 'user', content: '你好，请帮我分析一段代码的性能瓶颈' }],
        },
        null,
        2,
      )
    case 'gemini':
      return JSON.stringify(
        {
          contents: [{ role: 'user', parts: [{ text: 'Summarize the architecture of this gateway.' }] }],
          generationConfig: { maxOutputTokens: 1024, responseMimeType: 'application/json' },
        },
        null,
        2,
      )
    case 'openai-responses':
      return JSON.stringify(
        {
          model: m,
          stream: true,
          reasoning: { effort: 'high' },
          input: [{ role: 'user', content: 'Compare failover strategies for LLM gateways.' }],
        },
        null,
        2,
      )
    case 'openai-embedding':
      return JSON.stringify({ model: m, input: 'hello world' }, null, 2)
    case 'rerank':
      return JSON.stringify(
        { model: m, query: 'circuit breaker', documents: ['doc A', 'doc B'], top_n: 2 },
        null,
        2,
      )
    default:
      return JSON.stringify(
        {
          model: m,
          stream: true,
          max_tokens: 1024,
          messages: [{ role: 'user', content: '请介绍全链路故障转移机制' }],
        },
        null,
        2,
      )
  }
}

function switchMode(mode: RoutePreviewMode) {
  form.mode = mode
  if (mode === 'RAW_JSON' && !form.rawJson) {
    form.rawJson = buildTemplateJson(form.protocol, form.model || '')
  }
}

function onProtocolChange() {
  if (form.mode === 'RAW_JSON') {
    form.rawJson = buildTemplateJson(form.protocol, form.model || '')
  }
}

function fillTemplate() {
  form.rawJson = buildTemplateJson(form.protocol, form.model || '')
}

function formatRawJson() {
  if (!form.rawJson?.trim()) return
  try {
    form.rawJson = JSON.stringify(JSON.parse(form.rawJson), null, 2)
  } catch {
    ElMessage.warning('JSON 格式有误，无法格式化')
  }
}

function addEmptyFault() {
  const firstProvider =
    result.value?.traceDetails?.routeDecision?.selectedCandidates?.[0]?.providerCode ||
    options.value?.providers?.[0]?.providerCode ||
    ''
  faultInjections.value.push({
    providerCode: firstProvider,
    targetModel: '',
    faultType: 'CIRCUIT_OPEN',
    rateLimitFailKeys: null,
  })
}

function removeFault(index: number) {
  faultInjections.value.splice(index, 1)
  runSimulation()
}

function clearFaults() {
  faultInjections.value = []
  runSimulation()
}

function onQuickInjectFault(fault: FaultInjectionReq) {
  const existingIdx = faultInjections.value.findIndex(
    (f) => f.providerCode === fault.providerCode && (f.targetModel || '') === (fault.targetModel || ''),
  )
  if (existingIdx >= 0) {
    faultInjections.value.splice(existingIdx, 1, fault)
  } else {
    faultInjections.value.push(fault)
  }
  runSimulation()
}

function scrollToSection(section: string) {
  activeSection.value = section
  const el = resultRootRef.value?.querySelector(`#trace-sec-${section}`)
  if (el) {
    el.scrollIntoView({ behavior: 'smooth', block: 'start' })
  }
}

async function loadOptions() {
  optionsLoading.value = true
  try {
    options.value = await fetchRoutePreviewOptions()
    if (!form.model && options.value.models.length > 0) {
      form.model = options.value.models[0].value
    }
  } catch {
    ElMessage.error('加载路由预览选项失败')
  } finally {
    optionsLoading.value = false
  }
}

async function runSimulation() {
  if (form.mode === 'STRUCTURED' && !form.model?.trim()) {
    ElMessage.warning('请先选择或输入模型名')
    return
  }
  if (form.mode === 'RAW_JSON' && !form.rawJson?.trim()) {
    ElMessage.warning('请填写原始请求体 JSON')
    return
  }
  simulating.value = true
  simError.value = ''
  try {
    const payload: RoutePreviewReq = {
      ...form,
      model: form.model?.trim() || undefined,
      reasoningEffort: form.reasoningEffort || undefined,
      intent: form.intent || undefined,
      faultInjections: faultInjections.value
        .filter((f) => f.providerCode)
        .map((f) => ({
          ...f,
          targetModel: f.targetModel?.trim() || undefined,
          rateLimitFailKeys: f.faultType === 'RATE_LIMIT_429' ? (f.rateLimitFailKeys || null) : null,
        })),
    }
    result.value = await simulateRoutePreview(payload)
  } catch (err: unknown) {
    simError.value = err instanceof Error ? err.message : '路由预演失败'
  } finally {
    simulating.value = false
  }
}

function applyQueryParams(): boolean {
  const q = route.query
  let hasReplay = false
  if (typeof q.protocol === 'string' && q.protocol) {
    form.protocol = q.protocol
    hasReplay = true
  }
  if (typeof q.model === 'string' && q.model) {
    form.model = q.model
    hasReplay = true
  }
  if (typeof q.stream === 'string') {
    form.stream = q.stream === 'true'
  }
  if (q.reasoning === 'true') {
    form.reasoning = true
    if (typeof q.thinkingDepth === 'string' && q.thinkingDepth) {
      const asNum = Number(q.thinkingDepth)
      if (!Number.isNaN(asNum) && asNum > 0) {
        form.reasoningBudgetTokens = asNum
      } else {
        form.reasoningEffort = q.thinkingDepth
      }
    }
  }
  if (q.vision === 'true') form.vision = true
  if (q.tools === 'true') form.tools = true
  if (q.toolChoiceRequired === 'true') form.toolChoiceRequired = true
  if (q.jsonOutput === 'true') form.jsonOutput = true
  if (typeof q.estimatedInputTokens === 'string' && Number(q.estimatedInputTokens) > 0) {
    form.estimatedInputTokens = Number(q.estimatedInputTokens)
  }
  if (typeof q.requestedOutputTokens === 'string' && Number(q.requestedOutputTokens) > 0) {
    form.requestedOutputTokens = Number(q.requestedOutputTokens)
  }
  if (typeof q.intent === 'string' && q.intent) {
    form.intent = q.intent
  }
  if (typeof q.fromRequestId === 'string' && q.fromRequestId) {
    replayedFromRequestId.value = q.fromRequestId
  }
  return hasReplay
}

onMounted(async () => {
  const hasQuery = applyQueryParams()
  await loadOptions()
  if (hasQuery || form.model) {
    await runSimulation()
  }
})
</script>

<style scoped>
.replay-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.stat-err strong {
  color: var(--status-err);
}

.circuit-alert {
  background: var(--status-err-bg);
  border: 1px solid rgba(185, 28, 28, 0.22);
  border-radius: var(--radius-lg);
  padding: 11px 14px;
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.circuit-alert__title {
  font-size: 12.5px;
  font-weight: 700;
  color: var(--status-err);
}

.circuit-alert__list {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.circuit-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 3px 9px;
  border-radius: 6px;
  background: #ffffff;
  border: 1px solid rgba(185, 28, 28, 0.18);
  font-size: 11.5px;
  color: var(--status-err);
}

.circuit-pill__reason {
  color: var(--ink-secondary);
}

.preview-workspace {
  display: grid;
  grid-template-columns: 390px minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}

@media (max-width: 1120px) {
  .preview-workspace {
    grid-template-columns: 1fr;
  }
}

.builder-panel {
  overflow: hidden;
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

.section-divider {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
  font-weight: 700;
  color: var(--ink-muted);
  text-transform: uppercase;
  letter-spacing: 0.03em;
  padding-top: 6px;
  border-top: 1px dashed var(--border-subtle);
}

.fault-count {
  background: var(--status-warn-bg);
  color: var(--status-warn);
  padding: 0 6px;
  border-radius: 999px;
  font-size: 11px;
}

.toggle-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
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
  cursor: pointer;
}

.compact-2col {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.json-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.json-templates {
  display: flex;
  gap: 6px;
}

.tpl-btn {
  border: 1px solid var(--border-subtle);
  background: var(--bg-subtle);
  color: var(--color-primary);
  font-size: 11px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 5px;
  cursor: pointer;
}

.tpl-btn:hover {
  background: var(--accent-tint);
  border-color: var(--accent-border);
}

.raw-json-input :deep(textarea) {
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.5;
}

.fault-editor {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.fault-empty {
  font-size: 12px;
  color: var(--ink-muted);
  line-height: 1.5;
  padding: 9px 10px;
  background: var(--bg-subtle);
  border-radius: 8px;
  border: 1px dashed var(--border-strong);
}

.fault-item {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 9px 10px;
  background: #fffdf7;
  border: 1px solid #fde68a;
  border-radius: 8px;
}

.fault-item__row,
.fault-item__extra {
  display: flex;
  align-items: center;
  gap: 6px;
}

.fault-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.builder-footer {
  padding-top: 6px;
}

/* 右侧结果区 */
.result-panel {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-width: 0;
}

.result-placeholder,
.result-empty,
.result-error {
  padding: 28px 24px;
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
}

.result-empty p,
.result-error p {
  margin: 0;
  font-size: 13px;
  color: var(--ink-secondary);
  max-width: 520px;
}

.result-summary {
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.result-summary__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}

.result-summary__title {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.result-meta {
  font-size: 12px;
  color: var(--ink-muted);
}

.result-final {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 12.5px;
  color: var(--ink-secondary);
}

.result-final strong {
  color: var(--ink-primary);
}

.result-error-banner {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
  padding: 9px 12px;
  border-radius: 8px;
  background: var(--status-err-bg);
  border: 1px solid rgba(185, 28, 28, 0.2);
  color: var(--status-err);
  font-size: 12.5px;
}

.parsed-strip {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.parsed-chip {
  font-size: 11.5px;
  color: var(--ink-secondary);
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
  padding: 2px 8px;
  border-radius: 6px;
}
</style>
