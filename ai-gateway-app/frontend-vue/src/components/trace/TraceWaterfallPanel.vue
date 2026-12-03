<template>
  <div class="trace-waterfall">
    <!-- 1. 准入与限流检查 -->
    <section id="trace-sec-admission" class="wf-card">
      <div class="wf-card__head">
        <span class="wf-step">02</span>
        <h4>准入治理（鉴权 / 额度 / 限流）</h4>
        <span class="status-badge" :class="admissionBadgeClass">{{ admissionSummaryTag }}</span>
      </div>
      <div class="wf-card__body">
        <div class="wf-grid">
          <div class="wf-kv">
            <span class="wf-kv__k">鉴权状态</span>
            <span class="wf-kv__v">{{ authStatusText }}</span>
          </div>
          <div class="wf-kv">
            <span class="wf-kv__k">网关 API Key</span>
            <span class="wf-kv__v mono">{{ apiKeyDisplay }}</span>
          </div>
          <div class="wf-kv">
            <span class="wf-kv__k">额度检查</span>
            <span class="wf-kv__v">{{ quotaStatusText }}</span>
          </div>
          <div class="wf-kv">
            <span class="wf-kv__k">限流检查</span>
            <span class="wf-kv__v">{{ rateLimitStatusText }}</span>
          </div>
        </div>
        <div v-if="admission?.authRejectReason" class="wf-callout wf-callout--warn">
          <strong>鉴权说明：</strong>{{ admission.authRejectReason }}
        </div>
        <div v-if="admission?.quotaDetail" class="wf-callout" :class="admission.quotaStatus === 'EXCEEDED' ? 'wf-callout--err' : 'wf-callout--info'">
          <strong>额度详情：</strong>{{ admission.quotaDetail }}
        </div>
        <div v-if="admission?.rateLimitDetail" class="wf-callout" :class="admission.rateLimitStatus === 'EXCEEDED' ? 'wf-callout--err' : 'wf-callout--info'">
          <strong>限流详情：</strong>{{ admission.rateLimitDetail }}
        </div>
      </div>
    </section>

    <!-- 2. 路由决策与淘汰列表 -->
    <section id="trace-sec-routing" class="wf-card">
      <div class="wf-card__head">
        <span class="wf-step">03</span>
        <h4>为什么这样选（路由决策与候选筛选）</h4>
        <span v-if="routeDecision?.branch" class="status-badge status-badge--info">
          {{ routeBranchLabel(routeDecision.branch) }}
        </span>
        <span v-if="routeDecision?.snapshotVersion != null" class="wf-meta-pill mono">
          快照 v{{ routeDecision.snapshotVersion }}
        </span>
      </div>

      <div class="wf-card__body">
        <template v-if="routeDecision">
          <div class="wf-decision-summary">
            <div class="wf-decision-row">
              <span class="wf-decision-label">命中规则</span>
              <span class="mono wf-decision-val">{{ routeDecision.matchedRule || routeDecision.requestedModel || '-' }}</span>
            </div>
            <div class="wf-decision-row">
              <span class="wf-decision-label">选择依据</span>
              <span class="wf-decision-val">{{ routeDecision.selectionBasis || '-' }}</span>
            </div>
            <div class="wf-decision-row">
              <span class="wf-decision-label">候选漏斗</span>
              <span class="wf-decision-val num">
                原始候选 {{ routeDecision.totalRawCandidates ?? (plannedCandidates.length + filteredCandidates.length) }}
                → 入选执行链 <strong>{{ plannedCandidates.length }}</strong>
                <template v-if="filteredCandidates.length > 0">
                  · 被提前淘汰 <strong class="text-err">{{ filteredCandidates.length }}</strong>
                </template>
              </span>
            </div>
          </div>

          <!-- Auto 请求画像 -->
          <div v-if="routeDecision.autoProfile" class="wf-subbox">
            <div class="wf-subbox__title">Auto 智能路由请求画像</div>
            <div class="profile-tags">
              <span class="wf-chip wf-chip--primary">意图：{{ routeDecision.autoProfile.intent || 'BALANCED' }}</span>
              <span class="wf-chip">复杂度：{{ routeDecision.autoProfile.complexity || 'NORMAL' }}</span>
              <span class="wf-chip num">估算输入：{{ (routeDecision.autoProfile.estimatedInputTokens ?? 0).toLocaleString() }} tok</span>
              <span v-if="routeDecision.autoProfile.requestedOutputTokens" class="wf-chip num">
                请求输出：{{ routeDecision.autoProfile.requestedOutputTokens.toLocaleString() }} tok
              </span>
              <span v-if="routeDecision.autoProfile.visionRequired" class="wf-chip wf-chip--accent">视觉</span>
              <span v-if="routeDecision.autoProfile.toolsRequired" class="wf-chip wf-chip--accent">工具调用</span>
              <span v-if="routeDecision.autoProfile.toolChoiceRequired" class="wf-chip wf-chip--accent">强制工具</span>
              <span v-if="routeDecision.autoProfile.reasoningRequired" class="wf-chip wf-chip--accent">深度推理</span>
              <span v-if="routeDecision.autoProfile.jsonRequired" class="wf-chip wf-chip--accent">JSON 输出</span>
              <span v-if="routeDecision.autoProfile.streamRequired" class="wf-chip wf-chip--accent">流式</span>
            </div>
          </div>

          <!-- 入选候选排序与 Auto 评分明细 -->
          <div v-if="plannedCandidates.length > 0" class="wf-subbox">
            <div class="wf-subbox__title">入选执行链排序（按优先执行顺序）</div>
            <div class="planned-list">
              <div v-for="cand in plannedCandidates" :key="cand.index" class="planned-item">
                <div class="planned-item__top">
                  <span class="planned-rank num">#{{ cand.rank ?? cand.index + 1 }}</span>
                  <span class="planned-provider">{{ cand.providerCode }}</span>
                  <span v-if="cand.providerType" class="proto-token">{{ providerLabel(cand.providerType) }}</span>
                  <span class="planned-model mono">{{ cand.targetModel }}</span>
                  <span v-if="cand.autoScore" class="planned-score num">
                    总分 {{ cand.autoScore.totalScore.toFixed(2) }}
                  </span>
                  <span v-else-if="cand.priority != null" class="planned-prio num">
                    优先级 {{ cand.priority }}
                  </span>
                </div>
                <div v-if="cand.selectionReason" class="planned-reason">{{ cand.selectionReason }}</div>
                <!-- Auto 6 维得分条 -->
                <div v-if="cand.autoScore" class="score-bars">
                  <div class="score-bar-item">
                    <span>策略 30%</span>
                    <div class="score-track"><div class="score-fill" :style="{ width: clampPct(cand.autoScore.policyFitScore) }" /></div>
                    <strong class="num">{{ cand.autoScore.policyFitScore.toFixed(1) }}</strong>
                  </div>
                  <div class="score-bar-item">
                    <span>任务 35%</span>
                    <div class="score-track"><div class="score-fill" :style="{ width: clampPct(cand.autoScore.taskFitScore) }" /></div>
                    <strong class="num">{{ cand.autoScore.taskFitScore.toFixed(1) }}</strong>
                  </div>
                  <div class="score-bar-item">
                    <span>能力 15%</span>
                    <div class="score-track"><div class="score-fill" :style="{ width: clampPct(cand.autoScore.capabilityScore) }" /></div>
                    <strong class="num">{{ cand.autoScore.capabilityScore.toFixed(1) }}</strong>
                  </div>
                  <div class="score-bar-item">
                    <span>优先 10%</span>
                    <div class="score-track"><div class="score-fill" :style="{ width: clampPct(cand.autoScore.priorityScore) }" /></div>
                    <strong class="num">{{ cand.autoScore.priorityScore.toFixed(1) }}</strong>
                  </div>
                  <div class="score-bar-item">
                    <span>可靠 10%</span>
                    <div class="score-track"><div class="score-fill" :style="{ width: clampPct(cand.autoScore.reliabilityScore) }" /></div>
                    <strong class="num">{{ cand.autoScore.reliabilityScore.toFixed(1) }}</strong>
                  </div>
                  <div v-if="cand.autoScore.scoreBias" class="score-bar-item">
                    <span>偏置</span>
                    <strong class="num">{{ cand.autoScore.scoreBias > 0 ? `+${cand.autoScore.scoreBias}` : cand.autoScore.scoreBias }}</strong>
                  </div>
                </div>
              </div>
            </div>
          </div>

          <!-- 被提前淘汰候选 -->
          <div v-if="filteredCandidates.length > 0" class="wf-subbox wf-subbox--warn">
            <button
              type="button"
              class="wf-collapse-trigger"
              @click="showFiltered = !showFiltered"
            >
              <span>被提前过滤 / 淘汰的候选（{{ filteredCandidates.length }} 个）</span>
              <span class="wf-collapse-action">{{ showFiltered ? '收起' : '展开查看原因' }}</span>
            </button>
            <div v-show="showFiltered" class="filtered-list">
              <div
                v-for="(fc, idx) in filteredCandidates"
                :key="`${fc.providerCode}-${fc.targetModel}-${idx}`"
                class="filtered-item"
              >
                <div class="filtered-item__head">
                  <span class="filtered-provider">{{ fc.providerCode || '-' }}</span>
                  <span v-if="fc.targetModel" class="mono filtered-model">{{ fc.targetModel }}</span>
                  <span class="status-badge status-badge--err">{{ filterStageLabel(fc.stage) }}</span>
                  <span v-if="fc.param" class="wf-meta-pill mono">参数: {{ fc.param }}</span>
                </div>
                <div class="filtered-reason">{{ fc.reason }}</div>
              </div>
            </div>
          </div>
        </template>

        <!-- 老日志兜底展示 -->
        <template v-else>
          <div class="wf-grid">
            <div class="wf-kv">
              <span class="wf-kv__k">候选路由数</span>
              <span class="wf-kv__v num">{{ fallbackRouting?.candidateCount ?? '-' }}</span>
            </div>
            <div class="wf-kv">
              <span class="wf-kv__k">请求模型别名</span>
              <span class="wf-kv__v mono">{{ fallbackRouting?.aliasModel || '-' }}</span>
            </div>
            <div class="wf-kv">
              <span class="wf-kv__k">最终目标模型</span>
              <span class="wf-kv__v mono">{{ fallbackRouting?.targetModel || '-' }}</span>
            </div>
            <div class="wf-kv">
              <span class="wf-kv__k">Key 选择策略</span>
              <span class="wf-kv__v">
                {{ keySelectionStrategyLabel(traceDetails?.keySelectionStrategy) }}
                <template v-if="traceDetails?.keySelectionReason"> · {{ traceDetails.keySelectionReason }}</template>
              </span>
            </div>
          </div>
          <div class="wf-legacy-note">该记录产生于升级前版本，仅包含基础路由字段。</div>
        </template>
      </div>
    </section>

    <!-- 3. 候选执行链与耗时瀑布 -->
    <section id="trace-sec-execution" class="wf-card">
      <div class="wf-card__head">
        <span class="wf-step">04</span>
        <h4>{{ isPreview ? '预期执行链路（熔断 / Key 池 / 重试 / Failover）' : '候选执行链路与耗时瀑布' }}</h4>
        <div class="wf-gov-tags">
          <span v-if="totalRetries > 0" class="status-badge status-badge--warn">重试 {{ totalRetries }}</span>
          <span v-if="totalFailovers > 0" class="status-badge status-badge--err">Failover {{ totalFailovers }}</span>
          <span v-if="circuitSkipped > 0" class="status-badge status-badge--warn">熔断跳过 {{ circuitSkipped }}</span>
        </div>
      </div>

      <div class="wf-card__body">
        <div v-if="attempts.length === 0" class="wf-empty">
          无上游候选执行记录（请求在准入或路由阶段即已终止）
        </div>

        <div v-else class="attempt-list">
          <div
            v-for="attempt in attempts"
            :key="attempt.index"
            class="attempt-card"
            :class="'attempt-card--' + attemptClass(attempt.status)"
          >
            <!-- 候选头部 -->
            <div class="attempt-head">
              <div class="attempt-head__left">
                <span class="attempt-idx num">#{{ attempt.index + 1 }}</span>
                <span class="attempt-provider">{{ attempt.providerCode || '-' }}</span>
                <span v-if="attempt.providerType" class="proto-token">{{ providerLabel(attempt.providerType) }}</span>
                <span class="attempt-model mono">{{ attempt.targetModel || '-' }}</span>
              </div>
              <div class="attempt-head__right">
                <span v-if="attempt.simulated" class="wf-sim-badge">假设推演</span>
                <span v-if="attempt.retryCount > 0" class="wf-mini-tag wf-mini-tag--warn">
                  重试 {{ attempt.retryCount }}
                </span>
                <span
                  v-if="(attempt.keyDegradations?.length ?? 0) > 0"
                  class="wf-mini-tag wf-mini-tag--warn"
                >
                  Key 降级 {{ attempt.keyDegradations?.length }}
                </span>
                <span class="status-badge" :class="attemptStatusBadgeClass(attempt.status)">
                  {{ attemptStatusLabel(attempt.status) }}
                </span>
                <span v-if="attempt.durationMs != null" class="attempt-dur num">
                  {{ formatDuration(attempt.durationMs) }}
                </span>
              </div>
            </div>

            <!-- 耗时瀑布条（真实日志有耗时信息时展示） -->
            <div v-if="showWaterfallBar && attempt.durationMs != null" class="waterfall-row">
              <div class="waterfall-track">
                <div
                  class="waterfall-bar"
                  :class="'waterfall-bar--' + attemptClass(attempt.status)"
                  :style="waterfallBarStyle(attempt)"
                />
              </div>
              <span class="waterfall-label num">
                {{ formatWaterfallRange(attempt) }}
              </span>
            </div>

            <!-- 协议转换说明 -->
            <div v-if="attempt.protocolTransform" class="attempt-proto">
              <span
                class="wf-chip"
                :class="attempt.protocolTransform.sameProtocol ? 'wf-chip--ok' : 'wf-chip--primary'"
              >
                {{ attempt.protocolTransform.summary }}
              </span>
              <span
                v-for="(note, nIdx) in (attempt.protocolTransform.notes || []).slice(0, 2)"
                :key="nIdx"
                class="attempt-proto__note"
              >
                {{ note }}
              </span>
            </div>

            <!-- 熔断器诊断块（OPEN / HALF_OPEN 重点高亮，CLOSED 在预览模式下简洁显示） -->
            <div
              v-if="shouldShowCircuitBox(attempt)"
              class="diag-box"
              :class="attempt.circuitBreaker?.state === 'OPEN' ? 'diag-box--err' : 'diag-box--warn'"
            >
              <div class="diag-box__title">
                <span>⚡ 熔断器状态：{{ attempt.circuitBreaker?.state }}</span>
                <span v-if="attempt.circuitBreaker?.simulated" class="wf-sim-badge">模拟注入</span>
                <span
                  v-if="attempt.circuitBreaker?.remainingOpenMs != null && attempt.circuitBreaker.remainingOpenMs > 0"
                  class="num diag-box__meta"
                >
                  距半开探测约 {{ Math.ceil(attempt.circuitBreaker.remainingOpenMs / 1000) }}s
                </span>
              </div>
              <div v-if="attempt.circuitBreaker?.triggerReason" class="diag-box__desc">
                {{ attempt.circuitBreaker.triggerReason }}
              </div>
              <div class="diag-box__metrics num">
                <span v-if="attempt.circuitBreaker?.failureRate != null && attempt.circuitBreaker.failureRate >= 0">
                  失败率 {{ attempt.circuitBreaker.failureRate.toFixed(1) }}% / 阈值 {{ attempt.circuitBreaker.failureRateThreshold ?? '-' }}%
                </span>
                <span v-if="attempt.circuitBreaker?.bufferedCalls != null">
                  窗口样本 {{ attempt.circuitBreaker.bufferedCalls }}（失败 {{ attempt.circuitBreaker.failedCalls ?? 0 }}）
                </span>
                <span v-if="attempt.circuitBreaker?.lastErrorMessage" class="diag-box__err mono">
                  最近错误：{{ attempt.circuitBreaker.lastErrorMessage }}
                </span>
              </div>
            </div>

            <!-- Key 选择与 429 内部降级链 -->
            <div v-if="attempt.selectedKeyMasked || (attempt.keyDegradations?.length ?? 0) > 0 || keyPoolFor(attempt.index)" class="attempt-key-box">
              <div class="attempt-key-head">
                <span class="attempt-key-label">API Key 选择</span>
                <span class="mono attempt-key-val">
                  {{ attempt.selectedKeyRemark ? `${attempt.selectedKeyRemark} (${attempt.selectedKeyMasked || ''})` : (attempt.selectedKeyMasked || '-') }}
                </span>
                <span v-if="attempt.keySelectionStrategy" class="wf-meta-pill">
                  {{ keySelectionStrategyLabel(attempt.keySelectionStrategy) }}
                </span>
                <span v-if="attempt.keySelectionReason" class="attempt-key-reason">
                  {{ attempt.keySelectionReason }}
                </span>
              </div>

              <!-- 预演模式：完整 Key 池与 429 降级顺序 -->
              <div v-if="keyPoolFor(attempt.index)?.keys?.length" class="key-pool-strip">
                <span
                  v-for="k in keyPoolFor(attempt.index)!.keys"
                  :key="k.id"
                  class="key-pool-chip"
                  :class="{ 'is-initial': k.initialSelected }"
                >
                  <span class="mono">{{ k.remark || k.masked }}</span>
                  <span v-if="k.initialSelected" class="key-pool-tag">首选</span>
                  <span v-else-if="k.degradationOrder" class="key-pool-tag key-pool-tag--deg">
                    429降级#{{ k.degradationOrder }}
                  </span>
                  <span v-if="k.weightPercent != null" class="key-pool-wt num">{{ k.weightPercent }}%</span>
                </span>
              </div>
              <div v-if="keyPoolFor(attempt.index)?.degradationOrderNote" class="key-pool-note text-muted">
                {{ keyPoolFor(attempt.index)!.degradationOrderNote }}
              </div>

              <!-- 实际 / 模拟发生的 Key 降级记录 -->
              <div v-if="attempt.keyDegradations?.length" class="sub-events">
                <div class="sub-events__title">同通道 429 Key 降级轨迹</div>
                <div v-for="kd in attempt.keyDegradations" :key="kd.step" class="sub-event-row">
                  <span class="sub-event-step num">降级 #{{ kd.step }}</span>
                  <span class="mono">
                    {{ kd.fromKeyRemark || kd.fromKeyMasked || '?' }}
                    →
                    <strong>{{ kd.toKeyRemark || kd.toKeyMasked || '?' }}</strong>
                  </span>
                  <span v-if="kd.httpStatus" class="wf-mini-tag wf-mini-tag--err">HTTP {{ kd.httpStatus }}</span>
                  <span v-if="kd.durationMs != null" class="num text-muted">{{ kd.durationMs }}ms</span>
                  <span class="sub-event-reason">{{ kd.reason }}</span>
                </div>
              </div>
            </div>

            <!-- 指数退避重试轨迹 -->
            <div v-if="attempt.retryEvents?.length" class="sub-events sub-events--retry">
              <div class="sub-events__title">指数退避重试明细</div>
              <div v-for="re in attempt.retryEvents" :key="re.attempt" class="sub-event-row">
                <span class="sub-event-step num">重试 #{{ re.attempt }}/{{ re.maxRetries }}</span>
                <span v-if="re.httpStatus" class="wf-mini-tag wf-mini-tag--err">HTTP {{ re.httpStatus }}</span>
                <span v-else-if="re.errorCode" class="wf-mini-tag wf-mini-tag--warn mono">{{ re.errorCode }}</span>
                <span
                  v-if="re.baseBackoffMs != null"
                  class="num wf-mini-tag"
                  title="名义退避间隔；实际等待在此基础上带 0.5x~1.5x 随机抖动"
                >退避≈{{ re.baseBackoffMs }}ms</span>
                <span class="sub-event-reason">{{ re.reason }}</span>
              </div>
            </div>

            <!-- 上游错误消息 -->
            <div v-if="attempt.errorMessage && attempt.status !== 'CIRCUIT_OPEN'" class="attempt-error">
              <span v-if="attempt.httpStatus" class="attempt-error__code mono">HTTP {{ attempt.httpStatus }}</span>
              <span v-if="attempt.errorType" class="attempt-error__type mono">{{ attempt.errorType }}</span>
              <span class="attempt-error__msg">{{ attempt.errorMessage }}</span>
            </div>

            <!-- Failover / 终止判定条 -->
            <div
              v-if="attempt.failoverDecision"
              class="failover-banner"
              :class="'failover-banner--' + failoverBannerTone(attempt.failoverDecision.action)"
            >
              <span class="failover-banner__act">{{ failoverActionLabel(attempt.failoverDecision.action) }}</span>
              <span class="failover-banner__reason">{{ attempt.failoverDecision.reason }}</span>
              <span
                v-if="attempt.failoverDecision.nextProviderCode"
                class="failover-banner__next mono"
              >
                → {{ attempt.failoverDecision.nextProviderCode }} / {{ attempt.failoverDecision.nextTargetModel }}
              </span>
            </div>

            <!-- 预演模式快捷假设故障按钮 -->
            <div v-if="allowQuickFault && attempt.providerCode" class="quick-fault-bar">
              <span class="quick-fault-bar__label">快速假设此节点故障：</span>
              <button
                type="button"
                class="qf-btn"
                @click="emitQuickFault(attempt, 'CIRCUIT_OPEN')"
              >
                ⚡ 熔断打开
              </button>
              <button
                type="button"
                class="qf-btn"
                @click="emitQuickFault(attempt, 'RATE_LIMIT_429', 1)"
              >
                429(首Key限流)
              </button>
              <button
                type="button"
                class="qf-btn"
                @click="emitQuickFault(attempt, 'RATE_LIMIT_429', null)"
              >
                429(全Key耗尽)
              </button>
              <button
                type="button"
                class="qf-btn"
                @click="emitQuickFault(attempt, 'SERVER_ERROR_500')"
              >
                500 服务端错误
              </button>
              <button
                type="button"
                class="qf-btn"
                @click="emitQuickFault(attempt, 'AUTH_ERROR_401')"
              >
                401 快速失败
              </button>
              <button
                type="button"
                class="qf-btn"
                @click="emitQuickFault(attempt, 'STREAM_MID_ERROR')"
              >
                流式首Token后中断
              </button>
            </div>
          </div>
        </div>
      </div>
    </section>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import type { CandidateAttempt, TraceDetails } from '../../types/request-log'
import type { CandidateKeyPoolPreview, FaultInjectionReq, FaultType } from '../../types/route-preview'
import {
  failoverActionLabel,
  filterStageLabel,
  formatDuration,
  keySelectionStrategyLabel,
  providerLabel,
  routeBranchLabel,
} from '../../utils/request-log'

const props = defineProps<{
  traceDetails?: TraceDetails | null
  keyPoolPreviews?: CandidateKeyPoolPreview[] | null
  totalDurationMs?: number | null
  fallbackAdmission?: {
    apiKeyPrefix?: string | null
    terminalStage?: string | null
    status?: string | null
    rateLimitTriggered?: boolean | null
  }
  fallbackRouting?: {
    candidateCount?: number | null
    aliasModel?: string | null
    targetModel?: string | null
  }
  isPreview?: boolean
  allowQuickFault?: boolean
}>()

const emit = defineEmits<{
  (e: 'inject-fault', fault: FaultInjectionReq): void
}>()

const showFiltered = ref(true)

const admission = computed(() => props.traceDetails?.admission ?? null)
const routeDecision = computed(() => props.traceDetails?.routeDecision ?? null)
const plannedCandidates = computed(() => routeDecision.value?.selectedCandidates ?? [])
const filteredCandidates = computed(() => routeDecision.value?.filteredCandidates ?? [])
const attempts = computed(() => props.traceDetails?.candidateAttempts ?? [])

const totalRetries = computed(() => props.traceDetails?.totalRetries ?? 0)
const totalFailovers = computed(() => props.traceDetails?.totalFailovers ?? 0)
const circuitSkipped = computed(() => props.traceDetails?.circuitOpenSkippedCount ?? 0)

const admissionSummaryTag = computed(() => {
  const adm = admission.value
  const ts = props.fallbackAdmission?.terminalStage
  if (ts === 'AUTH' || adm?.authStatus === 'FAILED') return '鉴权拒绝'
  if (ts === 'QUOTA' || adm?.quotaStatus === 'EXCEEDED') return '额度超限'
  if (ts === 'RATE_LIMIT' || adm?.rateLimitStatus === 'EXCEEDED') return '限流触发'
  if (adm?.authStatus === 'DISABLED') return '鉴权关闭'
  if (adm?.authStatus === 'SKIPPED') return '跳过预检'
  return '准入通过'
})

const admissionBadgeClass = computed(() => {
  const tag = admissionSummaryTag.value
  if (tag === '鉴权拒绝' || tag === '额度超限' || tag === '限流触发') return 'status-badge--err'
  if (tag === '跳过预检' || tag === '鉴权关闭') return 'status-badge--muted'
  return 'status-badge--ok'
})

const authStatusText = computed(() => {
  const s = admission.value?.authStatus
  if (s === 'PASSED') return '通过'
  if (s === 'FAILED') return '失败'
  if (s === 'DISABLED') return '未启用（全局免鉴权）'
  if (s === 'SKIPPED') return '已跳过（未指定模拟 API Key）'
  if (props.fallbackAdmission?.terminalStage === 'AUTH') return '失败'
  return '通过'
})

const apiKeyDisplay = computed(() => {
  const prefix = admission.value?.apiKeyPrefix || props.fallbackAdmission?.apiKeyPrefix
  const name = admission.value?.apiKeyName
  if (!prefix) return '-'
  return name ? `${name} (${prefix})` : prefix
})

const quotaStatusText = computed(() => {
  const s = admission.value?.quotaStatus
  if (s === 'PASSED') return '通过'
  if (s === 'EXCEEDED') return '已超限'
  if (s === 'NOT_CONFIGURED') return '未配置额度限制'
  if (s === 'SKIPPED') return '跳过'
  return '-'
})

const rateLimitStatusText = computed(() => {
  const s = admission.value?.rateLimitStatus
  if (s === 'PASSED') return '通过'
  if (s === 'EXCEEDED') return '触发限流'
  if (s === 'DISABLED') return '未启用'
  if (s === 'SKIPPED') return '跳过'
  if (props.fallbackAdmission?.rateLimitTriggered) return '触发限流'
  return '正常'
})

// 耗时瀑布计算（基于最小 attemptStartTime 和总跨度）
const timelineSpan = computed(() => {
  const timed = attempts.value.filter((a) => a.attemptStartTime != null && a.durationMs != null)
  if (timed.length === 0) return null
  const minStart = Math.min(...timed.map((a) => a.attemptStartTime as number))
  const maxEnd = Math.max(...timed.map((a) => (a.attemptStartTime as number) + (a.durationMs as number)))
  const span = Math.max(1, props.totalDurationMs ?? 0, maxEnd - minStart)
  return { minStart, span }
})

const showWaterfallBar = computed(() => !props.isPreview && timelineSpan.value != null)

function waterfallBarStyle(attempt: CandidateAttempt) {
  if (!timelineSpan.value || attempt.attemptStartTime == null || attempt.durationMs == null) {
    return { left: '0%', width: '0%' }
  }
  const { minStart, span } = timelineSpan.value
  const leftPct = Math.max(0, Math.min(98, ((attempt.attemptStartTime - minStart) / span) * 100))
  const widthPct = Math.max(2, Math.min(100 - leftPct, (attempt.durationMs / span) * 100))
  return { left: `${leftPct.toFixed(1)}%`, width: `${widthPct.toFixed(1)}%` }
}

function formatWaterfallRange(attempt: CandidateAttempt): string {
  if (!timelineSpan.value || attempt.attemptStartTime == null || attempt.durationMs == null) {
    return attempt.durationMs != null ? formatDuration(attempt.durationMs) : '-'
  }
  const offset = Math.max(0, attempt.attemptStartTime - timelineSpan.value.minStart)
  const end = offset + attempt.durationMs
  return `+${offset}ms ~ +${end}ms`
}

function keyPoolFor(index: number): CandidateKeyPoolPreview | null {
  return props.keyPoolPreviews?.find((k) => k.index === index) ?? null
}

function shouldShowCircuitBox(attempt: CandidateAttempt): boolean {
  const cb = attempt.circuitBreaker
  if (!cb) return false
  if (cb.state === 'OPEN' || cb.state === 'HALF_OPEN') return true
  if (attempt.status === 'CIRCUIT_OPEN') return true
  if (cb.failedCalls && cb.failedCalls > 0) return true
  return false
}

function clampPct(score: number): string {
  const clamped = Math.max(0, Math.min(100, score))
  return `${clamped.toFixed(1)}%`
}

function attemptClass(status: string): string {
  switch (status) {
    case 'SUCCESS':
      return 'ok'
    case 'FAILED':
      return 'err'
    case 'CIRCUIT_OPEN':
    case 'STREAMING':
      return 'warn'
    default:
      return 'muted'
  }
}

function attemptStatusBadgeClass(status: string): string {
  switch (status) {
    case 'SUCCESS':
      return 'status-badge--ok'
    case 'FAILED':
      return 'status-badge--err'
    case 'CIRCUIT_OPEN':
    case 'STREAMING':
      return 'status-badge--warn'
    default:
      return 'status-badge--muted'
  }
}

function attemptStatusLabel(status: string): string {
  switch (status) {
    case 'SUCCESS':
      return props.isPreview ? '预期成功' : '成功'
    case 'FAILED':
      return '失败'
    case 'CIRCUIT_OPEN':
      return '熔断跳过'
    case 'STREAMING':
      return '流式中断'
    case 'SKIPPED':
      return '已跳过'
    case 'STANDBY':
      return '备用（未触发）'
    default:
      return status
  }
}

function failoverBannerTone(action?: string | null): string {
  switch (action) {
    case 'NONE':
      return 'ok'
    case 'SWITCH_NEXT':
      return 'warn'
    case 'FAST_FAIL':
    case 'STREAM_ABORT':
    case 'ALL_FAILED':
      return 'err'
    default:
      return 'muted'
  }
}

function emitQuickFault(attempt: CandidateAttempt, faultType: FaultType, rateLimitFailKeys?: number | null) {
  if (!attempt.providerCode) return
  emit('inject-fault', {
    providerCode: attempt.providerCode,
    targetModel: attempt.targetModel || undefined,
    faultType,
    rateLimitFailKeys: rateLimitFailKeys ?? null,
  })
}
</script>

<style scoped>
.trace-waterfall {
  display: flex;
  flex-direction: column;
  gap: 14px;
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

.wf-meta-pill {
  font-size: 11px;
  color: var(--ink-secondary);
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  padding: 2px 7px;
  border-radius: 999px;
}

.wf-gov-tags {
  margin-left: auto;
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}

.wf-card__body {
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.wf-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px 16px;
}

@media (max-width: 640px) {
  .wf-grid {
    grid-template-columns: 1fr;
  }
}

.wf-kv {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.wf-kv__k {
  font-size: 11px;
  font-weight: 600;
  color: var(--ink-muted);
}

.wf-kv__v {
  font-size: 13px;
  font-weight: 600;
  color: var(--ink-primary);
  word-break: break-all;
}

.wf-callout {
  padding: 8px 12px;
  border-radius: 8px;
  font-size: 12.5px;
  line-height: 1.5;
  border: 1px solid transparent;
}

.wf-callout--info {
  background: var(--status-info-bg);
  border-color: rgba(3, 105, 161, 0.16);
  color: var(--status-info);
}

.wf-callout--warn {
  background: var(--status-warn-bg);
  border-color: rgba(180, 83, 9, 0.2);
  color: var(--status-warn);
}

.wf-callout--err {
  background: var(--status-err-bg);
  border-color: rgba(185, 28, 28, 0.2);
  color: var(--status-err);
}

.wf-decision-summary {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 10px 12px;
  background: var(--bg-subtle);
  border-radius: 8px;
  border: 1px solid var(--border-subtle);
}

.wf-decision-row {
  display: flex;
  align-items: baseline;
  gap: 10px;
  font-size: 12.5px;
}

.wf-decision-label {
  width: 64px;
  flex-shrink: 0;
  color: var(--ink-muted);
  font-weight: 600;
}

.wf-decision-val {
  color: var(--ink-primary);
  font-weight: 500;
  word-break: break-all;
}

.text-err {
  color: var(--status-err);
}

.wf-subbox {
  border: 1px solid var(--border-subtle);
  border-radius: 9px;
  padding: 10px 12px;
  background: var(--bg-surface);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.wf-subbox--warn {
  background: #fffdf7;
  border-color: #fde68a;
}

.wf-subbox__title {
  font-size: 11.5px;
  font-weight: 700;
  color: var(--ink-secondary);
}

.profile-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.wf-chip {
  font-size: 11.5px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 6px;
  background: var(--gray-100);
  color: var(--ink-secondary);
}

.wf-chip--primary {
  background: var(--accent-tint);
  color: var(--color-primary);
}

.wf-chip--accent {
  background: #ecfeff;
  color: #0e7490;
}

.wf-chip--ok {
  background: var(--status-ok-bg);
  color: var(--status-ok);
}

.planned-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.planned-item {
  padding: 8px 10px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
  border-radius: 8px;
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.planned-item__top {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.planned-rank {
  font-family: var(--font-mono);
  font-size: 11.5px;
  font-weight: 800;
  color: var(--color-primary);
}

.planned-provider {
  font-size: 13px;
  font-weight: 700;
  color: var(--ink-primary);
}

.planned-model {
  font-size: 12px;
  color: var(--ink-secondary);
}

.planned-score,
.planned-prio {
  margin-left: auto;
  font-size: 11.5px;
  font-weight: 700;
  color: var(--color-primary);
  background: var(--accent-tint);
  padding: 2px 8px;
  border-radius: 999px;
}

.planned-reason {
  font-size: 12px;
  color: var(--ink-secondary);
}

.score-bars {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 6px 12px;
  margin-top: 2px;
}

@media (max-width: 640px) {
  .score-bars {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

.score-bar-item {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11px;
  color: var(--ink-muted);
}

.score-track {
  flex: 1;
  height: 5px;
  background: var(--gray-200);
  border-radius: 999px;
  overflow: hidden;
}

.score-fill {
  height: 100%;
  background: var(--color-primary-light);
  border-radius: 999px;
}

.wf-collapse-trigger {
  display: flex;
  align-items: center;
  justify-content: space-between;
  border: none;
  background: transparent;
  padding: 0;
  width: 100%;
  cursor: pointer;
  font-size: 12.5px;
  font-weight: 700;
  color: var(--status-warn);
}

.wf-collapse-action {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--color-primary);
}

.filtered-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.filtered-item {
  background: var(--bg-surface);
  border: 1px solid #fde68a;
  border-radius: 7px;
  padding: 8px 10px;
}

.filtered-item__head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 4px;
}

.filtered-provider {
  font-weight: 700;
  font-size: 12.5px;
  color: var(--ink-primary);
}

.filtered-model {
  font-size: 12px;
  color: var(--ink-secondary);
}

.filtered-reason {
  font-size: 12px;
  color: var(--ink-secondary);
  line-height: 1.45;
}

.wf-legacy-note,
.wf-empty {
  font-size: 12.5px;
  color: var(--ink-muted);
  padding: 8px 10px;
  background: var(--bg-subtle);
  border-radius: 8px;
}

/* 候选执行卡片 */
.attempt-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.attempt-card {
  border: 1px solid var(--border-subtle);
  border-left: 3px solid var(--gray-300);
  border-radius: 10px;
  padding: 12px 14px;
  background: var(--bg-surface);
  display: flex;
  flex-direction: column;
  gap: 9px;
}

.attempt-card--ok {
  border-left-color: var(--status-ok);
}

.attempt-card--warn {
  border-left-color: var(--status-warn);
}

.attempt-card--err {
  border-left-color: var(--status-err);
}

.attempt-card--muted {
  border-left-color: var(--gray-400);
  background: var(--bg-subtle);
}

.attempt-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.attempt-head__left,
.attempt-head__right {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}

.attempt-idx {
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 800;
  color: var(--ink-muted);
}

.attempt-provider {
  font-size: 13.5px;
  font-weight: 700;
  color: var(--ink-primary);
}

.attempt-model {
  font-size: 12px;
  color: var(--ink-secondary);
}

.attempt-dur {
  font-size: 12px;
  font-weight: 700;
  color: var(--ink-primary);
}

.wf-sim-badge {
  font-size: 10.5px;
  font-weight: 700;
  color: #6d28d9;
  background: #f5f3ff;
  border: 1px solid #ddd6fe;
  padding: 1px 6px;
  border-radius: 999px;
}

.wf-mini-tag {
  font-size: 11px;
  font-weight: 600;
  padding: 1px 7px;
  border-radius: 5px;
  background: var(--gray-100);
  color: var(--ink-secondary);
}

.wf-mini-tag--warn {
  background: var(--status-warn-bg);
  color: var(--status-warn);
}

.wf-mini-tag--err {
  background: var(--status-err-bg);
  color: var(--status-err);
}

/* 瀑布条 */
.waterfall-row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.waterfall-track {
  flex: 1;
  height: 8px;
  background: var(--gray-100);
  border-radius: 999px;
  position: relative;
  overflow: hidden;
}

.waterfall-bar {
  position: absolute;
  top: 0;
  bottom: 0;
  border-radius: 999px;
}

.waterfall-bar--ok {
  background: var(--status-ok);
}

.waterfall-bar--warn {
  background: var(--status-warn);
}

.waterfall-bar--err {
  background: var(--status-err);
}

.waterfall-bar--muted {
  background: var(--gray-400);
}

.waterfall-label {
  font-size: 11px;
  color: var(--ink-muted);
  white-space: nowrap;
}

.attempt-proto {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.attempt-proto__note {
  font-size: 11.5px;
  color: var(--ink-muted);
}

/* 熔断诊断块 */
.diag-box {
  border-radius: 8px;
  padding: 9px 11px;
  border: 1px solid transparent;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.diag-box--err {
  background: var(--status-err-bg);
  border-color: rgba(185, 28, 28, 0.22);
  color: var(--status-err);
}

.diag-box--warn {
  background: var(--status-warn-bg);
  border-color: rgba(180, 83, 9, 0.22);
  color: var(--status-warn);
}

.diag-box__title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  font-weight: 700;
}

.diag-box__meta {
  margin-left: auto;
  font-size: 11.5px;
}

.diag-box__desc {
  font-size: 12px;
  line-height: 1.45;
}

.diag-box__metrics {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 14px;
  font-size: 11.5px;
  opacity: 0.92;
}

.diag-box__err {
  word-break: break-all;
}

/* Key 选择与降级 */
.attempt-key-box {
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
  border-radius: 8px;
  padding: 8px 10px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.attempt-key-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12px;
}

.attempt-key-label {
  font-weight: 700;
  color: var(--ink-muted);
}

.attempt-key-val {
  font-weight: 600;
  color: var(--ink-primary);
}

.attempt-key-reason {
  color: var(--ink-secondary);
  font-size: 11.5px;
}

.key-pool-strip {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.key-pool-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 3px 8px;
  border-radius: 6px;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  font-size: 11.5px;
  color: var(--ink-secondary);
}

.key-pool-chip.is-initial {
  border-color: var(--accent-border);
  background: var(--accent-tint);
  color: var(--color-primary);
  font-weight: 600;
}

.key-pool-tag {
  font-size: 10px;
  font-weight: 700;
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--color-primary);
  color: #fff;
}

.key-pool-tag--deg {
  background: var(--status-warn-bg);
  color: var(--status-warn);
}

.key-pool-wt {
  font-size: 10.5px;
  color: var(--ink-muted);
}

.key-pool-note {
  font-size: 11px;
  line-height: 1.4;
  margin-top: 2px;
}

.sub-events {
  border-top: 1px dashed var(--border-subtle);
  padding-top: 6px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.sub-events--retry {
  border-top: none;
  background: #fffbeb;
  border: 1px solid #fde68a;
  border-radius: 8px;
  padding: 8px 10px;
}

.sub-events__title {
  font-size: 11px;
  font-weight: 700;
  color: var(--ink-secondary);
}

.sub-event-row {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
  font-size: 11.5px;
  color: var(--ink-primary);
}

.sub-event-step {
  font-weight: 700;
  color: var(--status-warn);
}

.sub-event-reason {
  color: var(--ink-secondary);
  word-break: break-all;
}

/* 错误块 */
.attempt-error {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
  padding: 8px 10px;
  background: var(--status-err-bg);
  border: 1px solid rgba(185, 28, 28, 0.16);
  border-radius: 8px;
  font-size: 12px;
  color: var(--status-err);
}

.attempt-error__code,
.attempt-error__type {
  font-weight: 700;
  font-size: 11px;
  background: rgba(185, 28, 28, 0.1);
  padding: 1px 6px;
  border-radius: 4px;
}

.attempt-error__msg {
  word-break: break-all;
  line-height: 1.45;
}

/* Failover 判定条 */
.failover-banner {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 7px 10px;
  border-radius: 7px;
  font-size: 12px;
}

.failover-banner--ok {
  background: var(--status-ok-bg);
  color: var(--status-ok);
}

.failover-banner--warn {
  background: var(--status-warn-bg);
  color: var(--status-warn);
}

.failover-banner--err {
  background: var(--status-err-bg);
  color: var(--status-err);
}

.failover-banner--muted {
  background: var(--gray-100);
  color: var(--ink-muted);
}

.failover-banner__act {
  font-weight: 700;
}

.failover-banner__reason {
  opacity: 0.92;
}

.failover-banner__next {
  margin-left: auto;
  font-weight: 700;
}

/* 快捷假设故障条 */
.quick-fault-bar {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  padding-top: 6px;
  border-top: 1px dashed var(--border-subtle);
}

.quick-fault-bar__label {
  font-size: 11px;
  font-weight: 600;
  color: var(--ink-muted);
}

.qf-btn {
  border: 1px solid var(--border-strong);
  background: var(--bg-surface);
  color: var(--ink-secondary);
  font-size: 11px;
  font-weight: 600;
  padding: 3px 8px;
  border-radius: 6px;
  cursor: pointer;
  transition: all var(--transition-fast);
}

.qf-btn:hover {
  border-color: var(--color-primary);
  color: var(--color-primary);
  background: var(--accent-tint);
}
</style>
