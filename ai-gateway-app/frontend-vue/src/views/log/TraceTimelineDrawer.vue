<template>
  <el-drawer v-model="visible" title="全链路调用追踪" size="860px" destroy-on-close>
    <template v-if="loading">
      <div class="detail-loading">
        <el-skeleton :rows="14" animated />
      </div>
    </template>

    <template v-else-if="data">
      <div ref="scrollRootRef" class="trace-drawer-body">
        <!-- 顶部摘要卡片 -->
        <div class="trace-header">
          <div class="trace-header__top">
            <div class="trace-header__id">
              <span class="trace-header__label">请求 ID</span>
              <span class="trace-header__value mono">{{ data.requestId }}</span>
              <button
                v-if="data.requestId"
                class="trace-header__copy"
                type="button"
                @click="copyText(data.requestId)"
              >
                复制
              </button>
            </div>
            <el-button type="primary" plain size="small" @click="replayInPreview">
              <el-icon style="margin-right: 4px"><Compass /></el-icon>
              带入路由预览复现
            </el-button>
          </div>
          <div class="trace-header__meta">
            <el-tag :type="overallStatusType" size="small" effect="dark">
              {{ overallStatusLabel }}
            </el-tag>
            <span v-if="data.durationMs != null" class="trace-header__duration num">
              总耗时 {{ formatDuration(data.durationMs) }}
            </span>
            <span v-if="data.firstTokenLatencyMs != null" class="trace-header__ttft num">
              首 Token {{ formatDuration(data.firstTokenLatencyMs) }}
            </span>
            <span class="trace-header__time mono">{{ formatTime(data.createTime) }}</span>
          </div>
        </div>

        <!-- 顶部横向决策流图 -->
        <TraceDecisionFlow
          :model="data.aliasModel || data.targetModel"
          :protocol="data.responseProtocol || data.requestPath"
          :is-stream="data.isStream"
          :thinking-enabled="data.thinkingEnabled"
          :overall-status="data.status"
          :terminal-stage="data.terminalStage"
          :duration-ms="data.durationMs"
          :api-key-prefix="data.apiKeyPrefix"
          :rate-limit-triggered="data.rateLimitTriggered"
          :candidate-count="data.candidateCount"
          :retry-count="data.retryCount"
          :failover-count="data.failoverCount"
          :circuit-open-skipped-count="data.circuitOpenSkippedCount"
          :trace-details="parsedTraceDetails"
          :active-section="activeSection"
          @select-section="scrollToSection"
        />

        <!-- 01. 入站请求概况与思考配置 -->
        <section id="trace-sec-overview" class="wf-card">
          <div class="wf-card__head">
            <span class="wf-step">01</span>
            <h4>入站请求概况</h4>
            <span v-if="data.isStream" class="status-badge status-badge--info">流式</span>
            <span v-if="data.thinkingEnabled === true" class="status-badge status-badge--ok">
              思考已开启{{ data.thinkingDepth ? ` (${formatThinkingDepth(data.thinkingDepth)})` : '' }}
            </span>
          </div>
          <div class="wf-card__body">
            <div class="info-grid">
              <InfoItem label="请求路径" :value="data.requestPath" />
              <InfoItem label="HTTP 方法" :value="data.httpMethod" />
              <InfoItem label="响应协议" :value="data.responseProtocol" />
              <InfoItem label="请求模型 / 别名" :value="data.aliasModel" />
              <InfoItem label="最终目标模型" :value="data.targetModel" />
              <InfoItem label="最终提供商" :value="data.providerCode" />
              <InfoItem label="提供商协议" :value="providerLabel(data.providerType)" />
              <InfoItem label="来源 IP" :value="maskIp(data.sourceIp)" />
              <InfoItem
                v-if="data.thinkingEnabled !== null && data.thinkingEnabled !== undefined"
                label="思考映射"
                :value="booleanLabel(data.thinkingMapped)"
              />
              <InfoItem
                label="最终使用 Key"
                :value="data.providerApiKeyRemark || data.providerApiKeyMasked"
              />
            </div>
          </div>
        </section>

        <!-- 02 ~ 04. 共享准入 / 路由筛选 / 执行瀑布明细 -->
        <TraceWaterfallPanel
          :trace-details="parsedTraceDetails"
          :total-duration-ms="data.durationMs"
          :fallback-admission="{
            apiKeyPrefix: data.apiKeyPrefix,
            terminalStage: data.terminalStage,
            status: data.status,
            rateLimitTriggered: data.rateLimitTriggered,
          }"
          :fallback-routing="{
            candidateCount: data.candidateCount,
            aliasModel: data.aliasModel,
            targetModel: data.targetModel,
          }"
        />

        <!-- 05. 响应结果与 Token 用量 -->
        <section id="trace-sec-response" class="wf-card">
          <div class="wf-card__head">
            <span class="wf-step">05</span>
            <h4>响应结果与用量统计</h4>
            <el-tag :type="statusTagType(data.status)" size="small" effect="dark">
              {{ statusLabel(data.status) }}
            </el-tag>
          </div>
          <div class="wf-card__body">
            <div class="info-grid">
              <InfoItem label="最终状态" :value="statusLabel(data.status)" :highlight="isErrorStatus(data.status)" />
              <InfoItem label="终止阶段" :value="terminalStageLabel(data.terminalStage)" />
              <InfoItem label="上游 HTTP 状态" :value="formatNullableNumber(data.upstreamHttpStatus)" />
              <InfoItem label="上游错误类型" :value="data.upstreamErrorType" />
              <InfoItem label="错误码" :value="data.errorCode" :highlight="Boolean(data.errorCode)" />
              <InfoItem label="总耗时" :value="formatNullableDuration(data.durationMs)" />
            </div>

            <div v-if="data.errorMessage" class="response-error-box">
              <strong>错误详情：</strong>{{ data.errorMessage }}
            </div>

            <div v-if="data.totalTokens != null" class="token-section">
              <div class="token-section__title">Token 用量</div>
              <div class="token-bar">
                <div class="token-bar__item">
                  <div class="token-bar__value num">{{ (data.promptTokens ?? 0).toLocaleString() }}</div>
                  <div class="token-bar__label">输入</div>
                </div>
                <div v-if="(data.cachedInputTokens ?? 0) > 0" class="token-bar__item">
                  <div class="token-bar__value num">{{ (data.cachedInputTokens ?? 0).toLocaleString() }}</div>
                  <div class="token-bar__label">缓存命中</div>
                </div>
                <div class="token-bar__item">
                  <div class="token-bar__value num">{{ (data.completionTokens ?? 0).toLocaleString() }}</div>
                  <div class="token-bar__label">输出</div>
                </div>
                <div class="token-bar__item token-bar__total">
                  <div class="token-bar__value num">{{ (data.totalTokens ?? 0).toLocaleString() }}</div>
                  <div class="token-bar__label">总计</div>
                </div>
              </div>
            </div>
          </div>
        </section>
      </div>
    </template>

    <template v-else>
      <el-empty description="暂无详情数据" />
    </template>
  </el-drawer>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Compass } from '@element-plus/icons-vue'
import InfoItem from './InfoItem.vue'
import TraceDecisionFlow from '../../components/trace/TraceDecisionFlow.vue'
import TraceWaterfallPanel from '../../components/trace/TraceWaterfallPanel.vue'
import {
  booleanLabel,
  formatDuration,
  formatNullableDuration,
  formatNullableNumber,
  formatThinkingDepth,
  formatTime,
  isErrorStatus,
  maskIp,
  normalizePreviewProtocol,
  providerLabel,
  statusLabel,
  statusTagType,
  terminalStageLabel,
} from '../../utils/request-log'
import type { RequestLogRsp, TraceDetails } from '../../types/request-log'

const props = defineProps<{
  modelValue: boolean
  loading: boolean
  data: RequestLogRsp | null
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
}>()

const router = useRouter()
const scrollRootRef = ref<HTMLElement | null>(null)
const activeSection = ref('overview')

const visible = computed({
  get: () => props.modelValue,
  set: (val) => emit('update:modelValue', val),
})

const parsedTraceDetails = computed<TraceDetails | null>(() => {
  if (!props.data?.traceDetailsJson) return null
  try {
    const parsed = JSON.parse(props.data.traceDetailsJson)
    if (!isValidTraceDetails(parsed)) {
      return null
    }
    return parsed as TraceDetails
  } catch {
    return null
  }
})

function isValidTraceDetails(obj: unknown): obj is TraceDetails {
  if (obj === null || typeof obj !== 'object') return false
  const td = obj as Record<string, unknown>
  if (td.candidateAttempts !== undefined && !Array.isArray(td.candidateAttempts)) return false
  if (Array.isArray(td.candidateAttempts)) {
    for (const attempt of td.candidateAttempts) {
      if (typeof attempt !== 'object' || attempt === null) return false
      const a = attempt as Record<string, unknown>
      if (typeof a.index !== 'number' || typeof a.status !== 'string') return false
    }
  }
  return true
}

const hasKeyDegradation = computed(() =>
  Boolean(parsedTraceDetails.value?.candidateAttempts?.some((a) => (a.keyDegradations?.length ?? 0) > 0)),
)

const overallStatusType = computed(() => {
  if (!props.data) return 'info'
  if (props.data.status === 'SUCCESS') {
    if (
      (props.data.retryCount ?? 0) > 0 ||
      (props.data.failoverCount ?? 0) > 0 ||
      (props.data.circuitOpenSkippedCount ?? 0) > 0 ||
      hasKeyDegradation.value
    ) {
      return 'warning'
    }
    return 'success'
  }
  return statusTagType(props.data.status)
})

const overallStatusLabel = computed(() => {
  if (!props.data) return '-'
  if (props.data.status === 'SUCCESS') {
    if ((props.data.failoverCount ?? 0) > 0 || (props.data.circuitOpenSkippedCount ?? 0) > 0) {
      return '成功（经 Failover）'
    }
    if (hasKeyDegradation.value) {
      return '成功（经 Key 降级）'
    }
    if ((props.data.retryCount ?? 0) > 0) {
      return '成功（有重试）'
    }
    return '成功'
  }
  return statusLabel(props.data.status)
})

function scrollToSection(section: string) {
  activeSection.value = section
  const el = scrollRootRef.value?.querySelector(`#trace-sec-${section}`)
  if (el) {
    el.scrollIntoView({ behavior: 'smooth', block: 'start' })
  }
}

function replayInPreview() {
  if (!props.data) return
  const d = props.data
  const protocol = normalizePreviewProtocol(d.responseProtocol, d.requestPath)
  const query: Record<string, string> = {
    protocol,
    model: d.aliasModel || d.targetModel || '',
    stream: String(Boolean(d.isStream)),
    fromRequestId: d.requestId || '',
  }
  if (d.thinkingEnabled === true) {
    query.reasoning = 'true'
    if (d.thinkingDepth) {
      query.thinkingDepth = d.thinkingDepth
    }
  }
  const autoProfile = parsedTraceDetails.value?.routeDecision?.autoProfile
  if (autoProfile) {
    if (autoProfile.visionRequired) query.vision = 'true'
    if (autoProfile.toolsRequired) query.tools = 'true'
    if (autoProfile.toolChoiceRequired) query.toolChoiceRequired = 'true'
    if (autoProfile.jsonRequired) query.jsonOutput = 'true'
    if ((autoProfile.estimatedInputTokens ?? 0) > 0) {
      query.estimatedInputTokens = String(autoProfile.estimatedInputTokens)
    }
    if (autoProfile.requestedOutputTokens) {
      query.requestedOutputTokens = String(autoProfile.requestedOutputTokens)
    }
    if (autoProfile.intent) query.intent = autoProfile.intent
  }
  visible.value = false
  router.push({ path: '/route-preview', query })
}

async function copyText(text: string) {
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success('已复制')
  } catch {
    ElMessage.error('复制失败')
  }
}
</script>

<style scoped>
.detail-loading {
  padding: 12px 0;
}

.trace-drawer-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.trace-header {
  padding: 14px 16px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
  border-left: 3px solid var(--color-primary);
  border-radius: var(--radius-lg);
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.trace-header__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.trace-header__id {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.trace-header__label {
  font-size: 11px;
  font-weight: 700;
  color: var(--ink-muted);
  text-transform: uppercase;
}

.trace-header__value {
  font-size: 13px;
  font-weight: 700;
  color: var(--ink-primary);
  word-break: break-all;
}

.trace-header__copy {
  border: none;
  background: transparent;
  color: var(--color-primary);
  cursor: pointer;
  padding: 2px 6px;
  font-size: 12px;
  font-weight: 600;
  border-radius: 5px;
}

.trace-header__copy:hover {
  background: var(--accent-tint);
}

.trace-header__meta {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
}

.trace-header__duration {
  font-size: 13px;
  font-weight: 700;
  color: var(--ink-primary);
}

.trace-header__ttft {
  font-size: 12px;
  font-weight: 600;
  color: var(--color-primary);
}

.trace-header__time {
  font-size: 12px;
  color: var(--ink-muted);
}

.wf-card {
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-lg);
  overflow: hidden;
}

.wf-card__head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 12px 16px;
  background: var(--bg-subtle);
  border-bottom: 1px solid var(--border-subtle);
}

.wf-card__head h4 {
  margin: 0;
  font-size: 13.5px;
  font-weight: 700;
  color: var(--ink-primary);
}

.wf-step {
  font-family: var(--font-mono);
  font-size: 11px;
  font-weight: 700;
  color: var(--color-primary);
  background: var(--accent-tint);
  padding: 2px 6px;
  border-radius: 5px;
}

.wf-card__body {
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.info-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px 16px;
}

@media (max-width: 640px) {
  .info-grid {
    grid-template-columns: 1fr;
  }
}

.response-error-box {
  padding: 9px 12px;
  border-radius: 8px;
  background: var(--status-err-bg);
  border: 1px solid rgba(185, 28, 28, 0.2);
  color: var(--status-err);
  font-size: 12.5px;
  line-height: 1.5;
  word-break: break-all;
}

.token-section {
  padding-top: 10px;
  border-top: 1px dashed var(--border-subtle);
}

.token-section__title {
  font-size: 11px;
  font-weight: 700;
  color: var(--ink-muted);
  margin-bottom: 8px;
  text-transform: uppercase;
}

.token-bar {
  display: flex;
  gap: 10px;
}

.token-bar__item {
  flex: 1;
  text-align: center;
  padding: 10px 6px;
  border-radius: 8px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
}

.token-bar__total {
  background: var(--bg-surface);
  border-top: 2px solid var(--color-primary);
}

.token-bar__value {
  font-size: 16px;
  font-weight: 700;
  color: var(--ink-primary);
}

.token-bar__label {
  font-size: 11px;
  font-weight: 600;
  color: var(--ink-muted);
  margin-top: 3px;
}
</style>
