<template>
  <div class="decision-flow">
    <div class="decision-flow__track">
      <!-- 1. 入站 / 解析 -->
      <button
        type="button"
        class="flow-node"
        :class="['flow-node--info', { 'is-active': activeSection === 'overview' }]"
        @click="emit('select-section', 'overview')"
      >
        <div class="flow-node__head">
          <span class="flow-node__step">01</span>
          <span class="flow-node__title">入站解析</span>
        </div>
        <div class="flow-node__main mono">{{ model || '-' }}</div>
        <div class="flow-node__sub">
          <span>{{ protocolLabel }}</span>
          <span v-if="isStream"> · 流式</span>
          <span v-if="thinkingEnabled === true"> · 思考</span>
        </div>
      </button>

      <div class="flow-arrow" aria-hidden="true">→</div>

      <!-- 2. 准入（鉴权 / 额度 / 限流） -->
      <button
        type="button"
        class="flow-node"
        :class="['flow-node--' + admissionTone, { 'is-active': activeSection === 'admission' }]"
        @click="emit('select-section', 'admission')"
      >
        <div class="flow-node__head">
          <span class="flow-node__step">02</span>
          <span class="flow-node__title">准入治理</span>
        </div>
        <div class="flow-node__main">{{ admissionHeadline }}</div>
        <div class="flow-node__sub">{{ admissionSubline }}</div>
      </button>

      <div class="flow-arrow" aria-hidden="true">→</div>

      <!-- 3. 路由筛选与排序 -->
      <button
        type="button"
        class="flow-node"
        :class="['flow-node--' + routingTone, { 'is-active': activeSection === 'routing' }]"
        @click="emit('select-section', 'routing')"
      >
        <div class="flow-node__head">
          <span class="flow-node__step">03</span>
          <span class="flow-node__title">路由决策</span>
        </div>
        <div class="flow-node__main">{{ routingHeadline }}</div>
        <div class="flow-node__sub">{{ routingSubline }}</div>
      </button>

      <div class="flow-arrow" aria-hidden="true">→</div>

      <!-- 4. 候选执行链 -->
      <button
        type="button"
        class="flow-node flow-node--wide"
        :class="['flow-node--' + executionTone, { 'is-active': activeSection === 'execution' }]"
        @click="emit('select-section', 'execution')"
      >
        <div class="flow-node__head">
          <span class="flow-node__step">04</span>
          <span class="flow-node__title">执行与容错链</span>
          <span v-if="attempts.length > 0" class="flow-node__count num">{{ attempts.length }}</span>
        </div>
        <div v-if="attempts.length > 0" class="flow-pills">
          <span
            v-for="item in attempts.slice(0, 4)"
            :key="item.index"
            class="flow-pill"
            :class="'flow-pill--' + attemptTone(item.status)"
          >
            <span class="flow-pill__idx">#{{ item.index + 1 }}</span>
            <span class="flow-pill__name">{{ item.providerCode || '-' }}</span>
            <span class="flow-pill__st">{{ shortAttemptStatus(item) }}</span>
          </span>
          <span v-if="attempts.length > 4" class="flow-pill flow-pill--muted">
            +{{ attempts.length - 4 }}
          </span>
        </div>
        <div v-else class="flow-node__sub">{{ executionEmptyText }}</div>
      </button>

      <div class="flow-arrow" aria-hidden="true">→</div>

      <!-- 5. 最终响应 / 结论 -->
      <button
        type="button"
        class="flow-node"
        :class="['flow-node--' + responseTone, { 'is-active': activeSection === 'response' }]"
        @click="emit('select-section', 'response')"
      >
        <div class="flow-node__head">
          <span class="flow-node__step">05</span>
          <span class="flow-node__title">{{ isPreview ? '预期结论' : '响应结果' }}</span>
        </div>
        <div class="flow-node__main">{{ responseHeadline }}</div>
        <div class="flow-node__sub">{{ responseSubline }}</div>
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import type { CandidateAttempt, TraceDetails } from '../../types/request-log'
import {
  formatDuration,
  routeBranchLabel,
  statusLabel,
  terminalStageLabel,
} from '../../utils/request-log'

const props = defineProps<{
  model?: string | null
  protocol?: string | null
  isStream?: boolean
  thinkingEnabled?: boolean | null
  overallStatus?: string | null
  terminalStage?: string | null
  durationMs?: number | null
  apiKeyPrefix?: string | null
  rateLimitTriggered?: boolean | null
  candidateCount?: number | null
  retryCount?: number | null
  failoverCount?: number | null
  circuitOpenSkippedCount?: number | null
  traceDetails?: TraceDetails | null
  activeSection?: string
  isPreview?: boolean
}>()

const emit = defineEmits<{
  (e: 'select-section', section: string): void
}>()

const attempts = computed<CandidateAttempt[]>(() => props.traceDetails?.candidateAttempts ?? [])

const protocolLabel = computed(() => {
  const raw = (props.protocol ?? '').toLowerCase()
  const map: Record<string, string> = {
    'openai-chat': 'OpenAI Chat',
    openai_chat: 'OpenAI Chat',
    'openai-responses': 'OpenAI Responses',
    openai_responses: 'OpenAI Responses',
    anthropic: 'Anthropic',
    gemini: 'Gemini',
    'openai-embedding': 'Embedding',
    openai_embedding: 'Embedding',
    rerank: 'Rerank',
  }
  return map[raw] ?? (props.protocol || '未知协议')
})

const admissionTone = computed(() => {
  const adm = props.traceDetails?.admission
  if (
    props.terminalStage === 'AUTH' ||
    props.terminalStage === 'QUOTA' ||
    props.terminalStage === 'RATE_LIMIT' ||
    adm?.authStatus === 'FAILED' ||
    adm?.quotaStatus === 'EXCEEDED' ||
    adm?.rateLimitStatus === 'EXCEEDED'
  ) {
    return 'err'
  }
  if (props.rateLimitTriggered) return 'warn'
  if (adm?.authStatus === 'SKIPPED' || adm?.authStatus === 'DISABLED') return 'muted'
  return 'ok'
})

const admissionHeadline = computed(() => {
  const adm = props.traceDetails?.admission
  if (props.terminalStage === 'AUTH' || adm?.authStatus === 'FAILED') return '鉴权拒绝'
  if (props.terminalStage === 'QUOTA' || adm?.quotaStatus === 'EXCEEDED') return '额度超限'
  if (props.terminalStage === 'RATE_LIMIT' || adm?.rateLimitStatus === 'EXCEEDED') return '触发限流'
  if (adm?.authStatus === 'DISABLED') return '鉴权已关闭'
  if (adm?.authStatus === 'SKIPPED') return '跳过预检'
  return '校验通过'
})

const admissionSubline = computed(() => {
  const adm = props.traceDetails?.admission
  const prefix = adm?.apiKeyPrefix || props.apiKeyPrefix
  if (prefix) {
    return adm?.apiKeyName ? `${adm.apiKeyName} (${prefix})` : prefix
  }
  if (adm?.authStatus === 'SKIPPED') return '未选模拟 Key'
  if (adm?.authStatus === 'DISABLED') return '全局免鉴权'
  return props.rateLimitTriggered ? '命中限流' : '正常放行'
})

const routingTone = computed(() => {
  if (props.terminalStage === 'ROUTING' || props.traceDetails?.routeDecision?.branch === 'FAILED') {
    return 'err'
  }
  const filteredLen = props.traceDetails?.routeDecision?.filteredCandidates?.length ?? 0
  if (filteredLen > 0) return 'warn'
  if (props.terminalStage === 'AUTH' || props.terminalStage === 'QUOTA' || props.terminalStage === 'RATE_LIMIT') {
    return props.traceDetails?.routeDecision ? 'muted' : 'muted'
  }
  return 'ok'
})

const routingHeadline = computed(() => {
  const rd = props.traceDetails?.routeDecision
  if (rd?.branch) return routeBranchLabel(rd.branch)
  if (props.terminalStage === 'ROUTING') return '路由失败'
  return '已路由'
})

const routingSubline = computed(() => {
  const rd = props.traceDetails?.routeDecision
  const selected = rd?.selectedCandidates?.length ?? props.candidateCount ?? 0
  const filtered = rd?.filteredCandidates?.length ?? 0
  if (rd?.matchedRule) {
    const ruleText = rd.matchedRule.length > 18 ? `${rd.matchedRule.slice(0, 18)}…` : rd.matchedRule
    return filtered > 0 ? `${ruleText} · 淘汰${filtered}` : `${ruleText} · ${selected}候选`
  }
  return filtered > 0 ? `入选 ${selected} · 淘汰 ${filtered}` : `候选数 ${selected}`
})

const executionTone = computed(() => {
  if (
    props.terminalStage === 'AUTH' ||
    props.terminalStage === 'QUOTA' ||
    props.terminalStage === 'RATE_LIMIT' ||
    props.terminalStage === 'ROUTING'
  ) {
    return 'muted'
  }
  if (props.overallStatus === 'ERROR') return 'err'
  const hasRetry = (props.retryCount ?? props.traceDetails?.totalRetries ?? 0) > 0
  const hasFailover = (props.failoverCount ?? props.traceDetails?.totalFailovers ?? 0) > 0
  const hasCircuit = (props.circuitOpenSkippedCount ?? props.traceDetails?.circuitOpenSkippedCount ?? 0) > 0
  const hasKeyDeg = attempts.value.some((a) => (a.keyDegradations?.length ?? 0) > 0)
  if (hasRetry || hasFailover || hasCircuit || hasKeyDeg) return 'warn'
  return 'ok'
})

const executionEmptyText = computed(() => {
  if (props.terminalStage === 'AUTH' || props.terminalStage === 'QUOTA' || props.terminalStage === 'RATE_LIMIT') {
    return '前置拦截未进入上游'
  }
  if (props.terminalStage === 'ROUTING') return '无可用候选'
  return '暂无候选尝试记录'
})

const responseTone = computed(() => {
  if (props.overallStatus === 'SUCCESS') {
    const hasGov =
      (props.retryCount ?? props.traceDetails?.totalRetries ?? 0) > 0 ||
      (props.failoverCount ?? props.traceDetails?.totalFailovers ?? 0) > 0 ||
      (props.circuitOpenSkippedCount ?? props.traceDetails?.circuitOpenSkippedCount ?? 0) > 0 ||
      attempts.value.some((a) => (a.keyDegradations?.length ?? 0) > 0)
    return hasGov ? 'warn' : 'ok'
  }
  if (props.overallStatus === 'CANCELLED') return 'warn'
  return 'err'
})

const responseHeadline = computed(() => {
  if (props.overallStatus === 'SUCCESS') {
    const hasFailover = (props.failoverCount ?? props.traceDetails?.totalFailovers ?? 0) > 0
    const hasCircuit = (props.circuitOpenSkippedCount ?? props.traceDetails?.circuitOpenSkippedCount ?? 0) > 0
    const hasRetry = (props.retryCount ?? props.traceDetails?.totalRetries ?? 0) > 0
    const hasKeyDeg = attempts.value.some((a) => (a.keyDegradations?.length ?? 0) > 0)
    if (hasFailover || hasCircuit) return props.isPreview ? '降级后成功' : '成功(经降级)'
    if (hasKeyDeg) return props.isPreview ? 'Key降级成功' : '成功(Key降级)'
    if (hasRetry) return props.isPreview ? '重试后成功' : '成功(有重试)'
    return props.isPreview ? '预期成功' : '成功'
  }
  return statusLabel(props.overallStatus)
})

const responseSubline = computed(() => {
  if (props.durationMs != null) {
    return `耗时 ${formatDuration(props.durationMs)}`
  }
  if (props.terminalStage) {
    return `终止于 ${terminalStageLabel(props.terminalStage)}`
  }
  if (props.traceDetails?.finalProviderCode) {
    return props.traceDetails.finalProviderCode
  }
  return props.isPreview ? '只读推演完成' : '-'
})

function attemptTone(status: string): string {
  switch (status) {
    case 'SUCCESS':
      return 'ok'
    case 'CIRCUIT_OPEN':
    case 'STREAMING':
      return 'warn'
    case 'FAILED':
      return 'err'
    default:
      return 'muted'
  }
}

function shortAttemptStatus(item: CandidateAttempt): string {
  const keyDegCount = item.keyDegradations?.length ?? 0
  if (item.status === 'SUCCESS') {
    if (keyDegCount > 0) return `✓ Key降级×${keyDegCount}`
    if (item.retryCount > 0) return `✓ 重试×${item.retryCount}`
    return '✓ 成功'
  }
  if (item.status === 'CIRCUIT_OPEN') return '⚡ 熔断跳过'
  if (item.status === 'FAILED') {
    if (keyDegCount > 0) return `✗ 429→Key×${keyDegCount}`
    if (item.retryCount > 0) return `✗ 重试×${item.retryCount}`
    return item.httpStatus ? `✗ ${item.httpStatus}` : '✗ 失败'
  }
  if (item.status === 'STREAMING') return '✗ 流式中断'
  if (item.status === 'STANDBY') return '备用'
  if (item.status === 'SKIPPED') return '跳过'
  return item.status
}
</script>

<style scoped>
.decision-flow {
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-lg);
  padding: 14px;
  overflow-x: auto;
}

.decision-flow__track {
  display: flex;
  align-items: stretch;
  gap: 8px;
  min-width: 720px;
}

.flow-arrow {
  display: flex;
  align-items: center;
  justify-content: center;
  color: var(--gray-400);
  font-size: 15px;
  font-weight: 700;
  flex-shrink: 0;
  padding: 0 2px;
}

.flow-node {
  flex: 1 1 0;
  min-width: 118px;
  text-align: left;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  border-top: 3px solid var(--gray-300);
  border-radius: var(--radius-md);
  padding: 10px 11px;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 4px;
  transition: all var(--transition-fast);
}

.flow-node--wide {
  flex: 1.75 1 0;
  min-width: 196px;
}

.flow-node:hover {
  border-color: var(--border-strong);
  box-shadow: var(--shadow-sm);
  transform: translateY(-1px);
}

.flow-node.is-active {
  box-shadow: 0 0 0 2px rgba(29, 78, 216, 0.16);
}

.flow-node--info {
  border-top-color: var(--color-primary);
}

.flow-node--ok {
  border-top-color: var(--status-ok);
}

.flow-node--warn {
  border-top-color: var(--status-warn);
}

.flow-node--err {
  border-top-color: var(--status-err);
}

.flow-node--muted {
  border-top-color: var(--gray-400);
  opacity: 0.85;
}

.flow-node__head {
  display: flex;
  align-items: center;
  gap: 6px;
}

.flow-node__step {
  font-family: var(--font-mono);
  font-size: 10px;
  font-weight: 700;
  color: var(--ink-muted);
  background: var(--gray-100);
  padding: 1px 5px;
  border-radius: 4px;
}

.flow-node__title {
  font-size: 11.5px;
  font-weight: 700;
  color: var(--ink-secondary);
}

.flow-node__count {
  margin-left: auto;
  font-size: 11px;
  font-weight: 700;
  color: var(--color-primary);
  background: var(--accent-tint);
  padding: 0 6px;
  border-radius: 999px;
}

.flow-node__main {
  font-size: 13px;
  font-weight: 700;
  color: var(--ink-primary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.flow-node__sub {
  font-size: 11px;
  color: var(--ink-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.flow-pills {
  display: flex;
  flex-direction: column;
  gap: 4px;
  margin-top: 2px;
}

.flow-pill {
  display: flex;
  align-items: center;
  gap: 5px;
  padding: 3px 6px;
  border-radius: 6px;
  font-size: 11px;
  line-height: 1.2;
  border: 1px solid transparent;
}

.flow-pill--ok {
  background: var(--status-ok-bg);
  color: var(--status-ok);
  border-color: rgba(4, 120, 87, 0.16);
}

.flow-pill--warn {
  background: var(--status-warn-bg);
  color: var(--status-warn);
  border-color: rgba(180, 83, 9, 0.18);
}

.flow-pill--err {
  background: var(--status-err-bg);
  color: var(--status-err);
  border-color: rgba(185, 28, 28, 0.18);
}

.flow-pill--muted {
  background: var(--gray-100);
  color: var(--ink-muted);
  border-color: var(--border-subtle);
}

.flow-pill__idx {
  font-family: var(--font-mono);
  font-weight: 700;
  opacity: 0.8;
}

.flow-pill__name {
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 96px;
}

.flow-pill__st {
  margin-left: auto;
  font-weight: 700;
  white-space: nowrap;
}
</style>
