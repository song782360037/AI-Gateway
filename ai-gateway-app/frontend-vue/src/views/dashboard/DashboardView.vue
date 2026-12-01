<template>
  <ConsoleLayout>
    <div class="console-view">
      <!-- Top Operational Status & Real-time Telemetry Strip -->
      <div class="sheet telemetry-strip">
        <div class="telemetry-items">
          <span
            class="status-badge"
            :class="systemHealthy ? 'status-badge--ok' : 'status-badge--err'"
          >
            <span class="status-badge__dot" />
            {{ systemHealthy ? '网关运行正常' : '网关状态异常' }}
          </span>
          <span class="telemetry-divider" />

          <div class="telemetry-item">
            <span class="telemetry-item__lbl">实时并发</span>
            <el-popover
              placement="bottom-start"
              :width="340"
              trigger="hover"
              :disabled="(realtime?.activeRequestCount ?? 0) === 0"
            >
              <template #reference>
                <span
                  class="telemetry-item__val num"
                  :class="{ 'telemetry-item__val--active': (realtime?.activeRequestCount ?? 0) > 0 }"
                >
                  {{ realtime?.activeRequestCount ?? 0 }}
                </span>
              </template>
              <div class="active-requests-popover">
                <div class="active-requests-popover__header">
                  当前活跃请求分布（{{ realtime?.activeClientCount ?? 0 }} 个客户端）
                </div>
                <div v-if="realtime?.activeRequestGroups?.length" class="active-requests-popover__list">
                  <div
                    v-for="group in realtime.activeRequestGroups"
                    :key="group.providerCode + group.targetModel"
                    class="active-request-row"
                  >
                    <span class="active-request-row__provider mono">{{ group.providerCode }}</span>
                    <span class="active-request-row__model mono">{{ group.targetModel }}</span>
                    <span class="active-request-row__count num">{{ group.count }}</span>
                  </div>
                </div>
                <div v-else class="active-requests-popover__empty">暂无活跃请求</div>
              </div>
            </el-popover>
          </div>

          <div class="telemetry-item">
            <span class="telemetry-item__lbl">RPM</span>
            <span class="telemetry-item__val num">{{ formatNumber(realtime?.rpm ?? 0) }}</span>
          </div>
          <div class="telemetry-item">
            <span class="telemetry-item__lbl">TPM</span>
            <span class="telemetry-item__val num">{{ formatTokenCount(realtime?.tpm ?? 0) }}</span>
          </div>
          <div class="telemetry-item">
            <span class="telemetry-item__lbl">活跃通道</span>
            <span class="telemetry-item__val num">
              {{ realtime?.activeProviders ?? 0 }} / {{ formatNumber(stats.providerCount) }}
            </span>
          </div>
          <div class="telemetry-item">
            <span class="telemetry-item__lbl">缓存命中</span>
            <span class="telemetry-item__val num">{{ formatTokenCount(stats.cacheTokens.current) }}</span>
          </div>
          <div class="telemetry-item">
            <span class="telemetry-item__lbl">重定向规则</span>
            <span class="telemetry-item__val num">{{ formatNumber(stats.redirectCount) }}</span>
          </div>
        </div>

        <div class="segmented" role="tablist" aria-label="统计时间范围">
          <button
            v-for="opt in periodOptions"
            :key="opt.value"
            type="button"
            class="segmented__item"
            :class="{ 'is-active': activePeriod === opt.value }"
            :disabled="loading"
            @click="switchPeriod(opt.value)"
          >
            {{ opt.label }}
          </button>
        </div>
      </div>

      <!-- Unified 5-KPI Horizontal Strip -->
      <div v-loading="loading" class="sheet kpi-strip">
        <div v-for="card in primaryCards" :key="card.key" class="kpi-cell">
          <div class="kpi-cell__top">
            <span class="kpi-cell__label">{{ card.label }}</span>
            <span
              v-if="!card.hideTrend"
              class="kpi-cell__delta"
              :class="trendClass(card.metric.changePercent)"
            >
              {{ trendText(card.metric.changePercent) }}
            </span>
          </div>
          <div class="kpi-cell__value num">{{ card.displayValue }}</div>
          <div class="kpi-cell__foot">
            <span class="kpi-cell__prev num">{{ card.subLabel }}</span>
            <div v-if="card.sparklineData && card.sparklineData.length > 1" class="kpi-spark">
              <v-chart
                class="sparkline-chart"
                :option="buildSparklineOption(card.sparklineData, card.accent)"
                autoresize
              />
            </div>
          </div>
        </div>
      </div>

      <!-- 2x2 Charts Grid -->
      <div class="grid-2">
        <div class="sheet">
          <div class="panel-head">
            <span class="panel-head__title">请求量与成功率</span>
            <div class="panel-head__meta">
              <span class="legend-dot"><i style="background: #1d4ed8" />请求数</span>
              <span class="legend-dot"><i style="background: #059669" />成功率</span>
            </div>
          </div>
          <div class="chart-wrap">
            <v-chart
              v-if="trend && trend.labels.length"
              class="chart-instance"
              :option="requestTrendOption"
              autoresize
            />
            <div v-else class="chart-empty">暂无数据</div>
          </div>
        </div>

        <div class="sheet">
          <div class="panel-head">
            <span class="panel-head__title">Token 消耗与费用</span>
            <div class="panel-head__meta">
              <span class="legend-dot"><i style="background: #1e293b" />Token</span>
              <span class="legend-dot"><i style="background: #d97706" />费用 (USD)</span>
            </div>
          </div>
          <div class="chart-wrap">
            <v-chart
              v-if="trend && trend.labels.length"
              class="chart-instance"
              :option="tokenCostTrendOption"
              autoresize
            />
            <div v-else class="chart-empty">暂无数据</div>
          </div>
        </div>

        <div class="sheet">
          <div class="panel-head">
            <span class="panel-head__title">提供商调用分布</span>
            <span class="panel-head__meta num">
              共 {{ formatNumber(totalDistCalls) }} 次调用
            </span>
          </div>
          <div class="chart-wrap">
            <v-chart
              v-if="providerDist && providerDist.items.length"
              class="chart-instance"
              :option="providerDistOption"
              autoresize
            />
            <div v-else class="chart-empty">暂无数据</div>
          </div>
        </div>

        <div class="sheet">
          <div class="panel-head">
            <span class="panel-head__title">Prompt 缓存命中率</span>
            <span class="panel-head__meta num">均值 {{ avgCacheHitRate }}%</span>
          </div>
          <div class="chart-wrap">
            <v-chart
              v-if="trend && trend.labels.length"
              class="chart-instance"
              :option="cacheHitRateOption"
              autoresize
            />
            <div v-else class="chart-empty">暂无数据</div>
          </div>
        </div>
      </div>

      <!-- Dual Bottom Tables -->
      <div class="grid-2">
        <div class="sheet">
          <div class="panel-head">
            <span class="panel-head__title">模型调用排行</span>
            <span class="panel-head__meta">按调用次数降序</span>
          </div>
          <el-table :data="modelRank" class="dashboard-table">
            <el-table-column prop="modelName" label="请求模型" min-width="130" show-overflow-tooltip>
              <template #default="{ row }">
                <span class="cell-primary mono">{{ row.modelName }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="targetModel" label="目标模型" min-width="130" show-overflow-tooltip>
              <template #default="{ row }">
                <span class="mono" style="color: var(--ink-secondary)">{{ row.targetModel }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="callCount" label="调用次数" width="90" align="right">
              <template #default="{ row }">
                <span class="num">{{ formatNumber(row.callCount) }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="tokenCount" label="Token" width="84" align="right">
              <template #default="{ row }">
                <span class="num">{{ formatTokenCount(row.tokenCount) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="缓存" width="76" align="right">
              <template #default="{ row }">
                <span v-if="row.cachedTokens > 0" class="cache-highlight num">
                  {{ formatTokenCount(row.cachedTokens) }}
                </span>
                <span v-else class="text-muted">-</span>
              </template>
            </el-table-column>
            <el-table-column prop="cost" label="费用" width="76" align="right">
              <template #default="{ row }">
                <span class="num">${{ row.cost.toFixed(2) }}</span>
              </template>
            </el-table-column>
          </el-table>
        </div>

        <div class="sheet">
          <div class="panel-head">
            <span class="panel-head__title">最近请求</span>
            <router-link to="/request-log" class="panel-head__link">
              查看全部
              <el-icon :size="12"><ArrowRight /></el-icon>
            </router-link>
          </div>
          <el-table :data="recentRequests" class="dashboard-table">
            <el-table-column prop="time" label="时间" width="82">
              <template #default="{ row }">
                <span class="mono" style="color: var(--ink-muted); font-size: 12px">{{ row.time }}</span>
              </template>
            </el-table-column>
            <el-table-column label="模型 / 通道" min-width="150" show-overflow-tooltip>
              <template #default="{ row }">
                <span class="cell-primary mono">{{ row.model }}</span>
                <span class="cell-sub">{{ row.provider }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="tokens" label="Token" width="78" align="right">
              <template #default="{ row }">
                <span class="num">{{ formatTokenCount(row.tokens) }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="duration" label="耗时" width="76" align="right">
              <template #default="{ row }">
                <span class="num" :class="{ 'duration-warn': row.duration > 5000 }">
                  {{ formatMs(row.duration) }}
                </span>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="72" align="right">
              <template #default="{ row }">
                <span
                  class="status-badge"
                  :class="row.status === 'success' ? 'status-badge--ok' : 'status-badge--err'"
                >
                  {{ row.status === 'success' ? '成功' : '失败' }}
                </span>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </div>

      <!-- Collapsible Error Summary -->
      <div v-if="errorSummary && errorSummary.totalErrors > 0" class="sheet error-section">
        <el-collapse>
          <el-collapse-item>
            <template #title>
              <div class="error-section__title">
                <el-icon :size="16" color="#b91c1c"><Warning /></el-icon>
                <span>错误分析</span>
                <span class="status-badge status-badge--err">
                  {{ errorSummary.totalErrors }} 次错误
                </span>
              </div>
            </template>
            <div class="error-section__body">
              <div class="error-chart-wrapper">
                <v-chart class="error-chart" :option="errorSummaryOption" autoresize />
              </div>
              <el-table :data="errorSummary.items" size="small">
                <el-table-column prop="errorCode" label="错误码" min-width="140">
                  <template #default="{ row }">
                    <span class="mono">{{ row.errorCode }}</span>
                  </template>
                </el-table-column>
                <el-table-column prop="errorCount" label="次数" width="90" align="right">
                  <template #default="{ row }">
                    <span class="num">{{ formatNumber(row.errorCount) }}</span>
                  </template>
                </el-table-column>
                <el-table-column prop="percent" label="占比" width="90" align="right">
                  <template #default="{ row }">
                    <span class="num">{{ row.percent.toFixed(1) }}%</span>
                  </template>
                </el-table-column>
              </el-table>
            </div>
          </el-collapse-item>
        </el-collapse>
      </div>
    </div>
  </ConsoleLayout>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { ArrowRight, Warning } from '@element-plus/icons-vue'
import { use } from 'echarts/core'
import { CanvasRenderer } from 'echarts/renderers'
import { BarChart, LineChart, PieChart } from 'echarts/charts'
import {
  DataZoomComponent,
  GridComponent,
  LegendComponent,
  TooltipComponent,
} from 'echarts/components'
import VChart from 'vue-echarts'
import ConsoleLayout from '../../layout/ConsoleLayout.vue'
import {
  fetchDashboardStats,
  fetchDashboardTrend,
  fetchErrorSummary,
  fetchModelUsageRank,
  fetchProviderDistribution,
  fetchRealtimeMetrics,
  fetchRecentRequests,
  fetchSystemHealth,
} from '../../api/dashboard'
import type {
  DashboardPeriod,
  DashboardStats,
  DashboardTrend,
  ErrorSummary,
  ModelUsageRank,
  ProviderDistribution,
  RealtimeMetrics,
  RecentRequest,
} from '../../types/dashboard'

use([
  CanvasRenderer,
  LineChart,
  BarChart,
  PieChart,
  GridComponent,
  TooltipComponent,
  LegendComponent,
  DataZoomComponent,
])

const activePeriod = ref<DashboardPeriod>('7d')
const systemHealthy = ref(true)
const loading = ref(false)
let latestLoadRequestId = 0

const stats = reactive<DashboardStats>({
  requests: { current: 0, previous: 0, changePercent: 0 },
  cost: { current: 0, previous: 0, changePercent: 0 },
  tokens: { current: 0, previous: 0, changePercent: 0 },
  cacheTokens: { current: 0, previous: 0, changePercent: 0 },
  avgResponseMs: { current: 0, previous: 0, changePercent: 0 },
  successRate: { current: 100, previous: 100, changePercent: 0 },
  providerCount: 0,
  redirectCount: 0,
})
const modelRank = ref<ModelUsageRank[]>([])
const recentRequests = ref<RecentRequest[]>([])
const trend = ref<DashboardTrend | null>(null)
const providerDist = ref<ProviderDistribution | null>(null)
const errorSummary = ref<ErrorSummary | null>(null)
const realtime = ref<RealtimeMetrics | null>(null)

const periodOptions: { label: string; value: DashboardPeriod }[] = [
  { label: '今天', value: 'today' },
  { label: '近 7 天', value: '7d' },
  { label: '近 30 天', value: '30d' },
]

let realtimeTimer: ReturnType<typeof setInterval> | null = null

function onVisibilityChange() {
  if (document.hidden) {
    if (realtimeTimer) {
      clearInterval(realtimeTimer)
      realtimeTimer = null
    }
  } else {
    loadRealtime()
    if (!realtimeTimer) {
      realtimeTimer = setInterval(loadRealtime, 15000)
    }
  }
}

function formatNumber(n: number): string {
  return n.toLocaleString()
}

function formatTokenCount(n: number): string {
  if (n >= 1_000_000) return (n / 1_000_000).toFixed(1) + 'M'
  if (n >= 1_000) return (n / 1_000).toFixed(1) + 'K'
  return String(n)
}

function formatCost(n: number): string {
  return '$' + n.toFixed(2)
}

function formatMs(ms: number): string {
  if (ms >= 1000) return (ms / 1000).toFixed(2) + 's'
  return Math.round(ms) + 'ms'
}

function trendText(pct: number): string {
  if (pct > 0) return '+' + pct.toFixed(1) + '%'
  if (pct < 0) return pct.toFixed(1) + '%'
  return '0%'
}

function trendClass(pct: number): string {
  if (pct > 0) return 'kpi-cell__delta--up'
  if (pct < 0) return 'kpi-cell__delta--down'
  return 'kpi-cell__delta--flat'
}

const periodPrevLabel = computed(() => {
  if (activePeriod.value === 'today') return '昨日'
  if (activePeriod.value === '7d') return '前 7 天'
  return '前 30 天'
})

const totalDistCalls = computed(
  () => providerDist.value?.items.reduce((sum, item) => sum + item.requestCount, 0) ?? 0,
)

const avgCacheHitRate = computed(() => {
  const rates = trend.value?.cacheHitRates ?? []
  if (!rates.length) return '0.0'
  return (rates.reduce((a, b) => a + b, 0) / rates.length).toFixed(1)
})

const primaryCards = computed(() => [
  {
    key: 'requests',
    label: '请求总数',
    displayValue: formatNumber(stats.requests.current),
    subLabel: `${periodPrevLabel.value} ${formatNumber(stats.requests.previous)}`,
    metric: stats.requests,
    accent: '#1d4ed8',
    sparklineData: trend.value?.requestCounts ?? [],
    hideTrend: false,
  },
  {
    key: 'cost',
    label: '消费金额',
    displayValue: formatCost(stats.cost.current),
    subLabel: `${periodPrevLabel.value} ${formatCost(stats.cost.previous)}`,
    metric: stats.cost,
    accent: '#d97706',
    sparklineData: trend.value?.costs ?? [],
    hideTrend: false,
  },
  {
    key: 'tokens',
    label: 'Token 消耗',
    displayValue: formatTokenCount(stats.tokens.current),
    subLabel: `${periodPrevLabel.value} ${formatTokenCount(stats.tokens.previous)}`,
    metric: stats.tokens,
    accent: '#0f131a',
    sparklineData: trend.value?.tokenCounts ?? [],
    hideTrend: false,
  },
  {
    key: 'duration',
    label: '平均响应耗时',
    displayValue: formatMs(stats.avgResponseMs.current),
    subLabel: `${periodPrevLabel.value} ${formatMs(stats.avgResponseMs.previous)}`,
    metric: stats.avgResponseMs,
    accent: '#0369a1',
    sparklineData: [],
    hideTrend: true,
  },
  {
    key: 'successRate',
    label: '请求成功率',
    displayValue: stats.successRate.current.toFixed(1) + '%',
    subLabel: `${periodPrevLabel.value} ${stats.successRate.previous.toFixed(1)}%`,
    metric: stats.successRate,
    accent: '#059669',
    sparklineData: trend.value?.successRates ?? [],
    hideTrend: false,
  },
])

function buildSparklineOption(data: number[], color: string) {
  return {
    grid: { left: 2, right: 2, top: 2, bottom: 2 },
    xAxis: { type: 'category', show: false, data: data.map((_, i) => i) },
    yAxis: { type: 'value', show: false },
    tooltip: { show: false },
    series: [
      {
        type: 'line',
        data,
        smooth: true,
        symbol: 'none',
        lineStyle: { width: 1.8, color },
        areaStyle: {
          color: {
            type: 'linear',
            x: 0,
            y: 0,
            x2: 0,
            y2: 1,
            colorStops: [
              { offset: 0, color: color + '28' },
              { offset: 1, color: color + '04' },
            ],
          },
        },
      },
    ],
  }
}

const requestTrendOption = computed(() => {
  if (!trend.value) return {}
  const t = trend.value
  return {
    tooltip: { trigger: 'axis', axisPointer: { type: 'cross' } },
    grid: { left: 12, right: 16, top: 24, bottom: 16, containLabel: true },
    xAxis: {
      type: 'category',
      data: t.labels,
      axisLine: { lineStyle: { color: '#e4e7ec' } },
      axisTick: { show: false },
      axisLabel: { color: '#667085', fontSize: 11 },
    },
    yAxis: [
      {
        type: 'value',
        axisLine: { show: false },
        splitLine: { lineStyle: { color: '#eceef2' } },
        axisLabel: { color: '#667085', fontSize: 11 },
      },
      {
        type: 'value',
        min: 0,
        max: 100,
        axisLine: { show: false },
        splitLine: { show: false },
        axisLabel: { color: '#667085', fontSize: 11, formatter: '{value}%' },
      },
    ],
    series: [
      {
        name: '请求数',
        type: 'bar',
        data: t.requestCounts,
        itemStyle: { color: '#1d4ed8', borderRadius: [3, 3, 0, 0] },
        barMaxWidth: 22,
      },
      {
        name: '成功率',
        type: 'line',
        yAxisIndex: 1,
        data: t.successRates,
        smooth: true,
        symbol: 'circle',
        symbolSize: 6,
        itemStyle: { color: '#059669' },
        lineStyle: { width: 2.2 },
      },
    ],
  }
})

const tokenCostTrendOption = computed(() => {
  if (!trend.value) return {}
  const t = trend.value
  return {
    tooltip: { trigger: 'axis', axisPointer: { type: 'cross' } },
    grid: { left: 12, right: 16, top: 24, bottom: 16, containLabel: true },
    xAxis: {
      type: 'category',
      data: t.labels,
      axisLine: { lineStyle: { color: '#e4e7ec' } },
      axisTick: { show: false },
      axisLabel: { color: '#667085', fontSize: 11 },
    },
    yAxis: [
      {
        type: 'value',
        axisLine: { show: false },
        splitLine: { lineStyle: { color: '#eceef2' } },
        axisLabel: { color: '#667085', fontSize: 11 },
      },
      {
        type: 'value',
        axisLine: { show: false },
        splitLine: { show: false },
        axisLabel: { color: '#667085', fontSize: 11, formatter: '${value}' },
      },
    ],
    series: [
      {
        name: 'Token',
        type: 'bar',
        data: t.tokenCounts,
        itemStyle: { color: '#1e293b', borderRadius: [3, 3, 0, 0] },
        barMaxWidth: 22,
      },
      {
        name: '费用',
        type: 'line',
        yAxisIndex: 1,
        data: t.costs,
        smooth: true,
        symbol: 'circle',
        symbolSize: 6,
        itemStyle: { color: '#d97706' },
        lineStyle: { width: 2.2 },
      },
    ],
  }
})

const providerDistOption = computed(() => {
  if (!providerDist.value) return {}
  const items = providerDist.value.items
  const colors = ['#1d4ed8', '#0f131a', '#059669', '#d97706', '#0369a1', '#64748b']
  return {
    tooltip: { trigger: 'item', formatter: '{b}: {c} 次 ({d}%)' },
    legend: {
      orient: 'vertical',
      right: 12,
      top: 'center',
      icon: 'roundRect',
      itemWidth: 9,
      itemHeight: 9,
      textStyle: { fontSize: 12, color: '#475467' },
    },
    series: [
      {
        type: 'pie',
        radius: ['52%', '74%'],
        center: ['32%', '50%'],
        avoidLabelOverlap: false,
        itemStyle: { borderRadius: 4, borderColor: '#ffffff', borderWidth: 2 },
        label: { show: false },
        emphasis: { label: { show: true, fontSize: 13, fontWeight: 'bold' } },
        data: items.map((item, idx) => ({
          name: item.providerCode,
          value: item.requestCount,
          itemStyle: { color: colors[idx % colors.length] },
        })),
      },
    ],
  }
})

const cacheHitRateOption = computed(() => {
  if (!trend.value) return {}
  const t = trend.value
  return {
    tooltip: {
      trigger: 'axis',
      formatter: (params: unknown) => {
        const p = params as Array<{ name: string; value: number }>
        return `${p[0].name}<br/>缓存命中率: ${p[0].value.toFixed(1)}%`
      },
    },
    grid: { left: 12, right: 24, top: 20, bottom: 16, containLabel: true },
    xAxis: {
      type: 'category',
      data: t.labels,
      axisLine: { lineStyle: { color: '#e4e7ec' } },
      axisTick: { show: false },
      axisLabel: { color: '#667085', fontSize: 11 },
    },
    yAxis: {
      type: 'value',
      min: 0,
      max: 100,
      axisLine: { show: false },
      splitLine: { lineStyle: { color: '#eceef2' } },
      axisLabel: { color: '#667085', fontSize: 11, formatter: '{value}%' },
    },
    series: [
      {
        type: 'line',
        data: t.cacheHitRates,
        smooth: true,
        symbol: 'circle',
        symbolSize: 5,
        itemStyle: { color: '#1d4ed8' },
        lineStyle: { width: 2.2, color: '#1d4ed8' },
        areaStyle: {
          color: {
            type: 'linear',
            x: 0,
            y: 0,
            x2: 0,
            y2: 1,
            colorStops: [
              { offset: 0, color: 'rgba(29, 78, 216, 0.16)' },
              { offset: 1, color: 'rgba(29, 78, 216, 0.01)' },
            ],
          },
        },
      },
    ],
  }
})

const errorSummaryOption = computed(() => {
  if (!errorSummary.value) return {}
  const items = errorSummary.value.items
  const colors = ['#b91c1c', '#d97706', '#0369a1', '#475467']
  return {
    tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' } },
    grid: { left: 10, right: 30, top: 10, bottom: 10, containLabel: true },
    xAxis: {
      type: 'value',
      axisLine: { show: false },
      splitLine: { lineStyle: { color: '#eceef2' } },
      axisLabel: { color: '#667085', fontSize: 11 },
    },
    yAxis: {
      type: 'category',
      data: [...items].reverse().map((i) => i.errorCode),
      axisLine: { lineStyle: { color: '#e4e7ec' } },
      axisLabel: { color: '#475467', fontSize: 12 },
    },
    series: [
      {
        type: 'bar',
        data: [...items].reverse().map((item, idx) => ({
          value: item.errorCount,
          itemStyle: { color: colors[idx % colors.length], borderRadius: [0, 4, 4, 0] },
        })),
        barMaxWidth: 18,
        label: { show: true, position: 'right', formatter: '{c}', color: '#475467', fontSize: 11 },
      },
    ],
  }
})

async function loadAll() {
  const requestId = ++latestLoadRequestId
  loading.value = true
  try {
    const period = activePeriod.value
    const [s, rank, recent, tr, pd, es] = await Promise.all([
      fetchDashboardStats(period),
      fetchModelUsageRank(period),
      fetchRecentRequests(period),
      fetchDashboardTrend(period),
      fetchProviderDistribution(period),
      fetchErrorSummary(period),
    ])
    if (requestId !== latestLoadRequestId) return
    Object.assign(stats, s)
    modelRank.value = rank
    recentRequests.value = recent
    trend.value = tr
    providerDist.value = pd
    errorSummary.value = es
  } catch {
    if (requestId === latestLoadRequestId) {
      ElMessage.error('仪表盘数据加载失败，请稍后重试')
    }
  } finally {
    if (requestId === latestLoadRequestId) {
      loading.value = false
    }
  }
}

async function loadHealth() {
  try {
    const res = await fetchSystemHealth()
    systemHealthy.value = res.status === 'UP'
  } catch {
    systemHealthy.value = false
  }
}

async function loadRealtime() {
  try {
    realtime.value = await fetchRealtimeMetrics()
  } catch {
    // 静默失败
  }
}

function switchPeriod(p: DashboardPeriod) {
  if (activePeriod.value === p || loading.value) return
  activePeriod.value = p
  loadAll()
}

onMounted(() => {
  loadAll()
  loadHealth()
  loadRealtime()
  realtimeTimer = setInterval(loadRealtime, 15000)
  document.addEventListener('visibilitychange', onVisibilityChange)
})

onUnmounted(() => {
  if (realtimeTimer) clearInterval(realtimeTimer)
  document.removeEventListener('visibilitychange', onVisibilityChange)
})
</script>

<style scoped>
.telemetry-strip {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 14px;
  padding: 12px 18px;
}

.telemetry-items {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 20px;
}

.telemetry-divider {
  width: 1px;
  height: 18px;
  background: var(--border-subtle);
}

.telemetry-item {
  display: flex;
  align-items: baseline;
  gap: 8px;
}

.telemetry-item__lbl {
  font-size: 13px;
  color: var(--ink-muted);
}

.telemetry-item__val {
  font-size: 15px;
  font-weight: 700;
  color: var(--ink-primary);
}

.telemetry-item__val--active {
  color: var(--accent);
  cursor: pointer;
  border-bottom: 1px dashed var(--accent);
}

/* Unified 5-KPI Horizontal Strip */
.kpi-strip {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  overflow: hidden;
}

.kpi-cell {
  padding: 18px 20px;
  border-right: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 8px;
  transition: background-color var(--transition-fast);
}

.kpi-cell:last-child {
  border-right: none;
}

.kpi-cell:hover {
  background: var(--bg-subtle);
}

.kpi-cell__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.kpi-cell__label {
  font-size: 13px;
  font-weight: 600;
  color: var(--ink-secondary);
}

.kpi-cell__delta {
  font-size: 12px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  padding: 1px 6px;
  border-radius: 4px;
}

.kpi-cell__delta--up {
  background: var(--status-ok-bg);
  color: var(--status-ok);
}

.kpi-cell__delta--down {
  background: var(--status-err-bg);
  color: var(--status-err);
}

.kpi-cell__delta--flat {
  background: var(--bg-inset);
  color: var(--ink-muted);
}

.kpi-cell__value {
  font-size: 26px;
  font-weight: 800;
  letter-spacing: -0.025em;
  line-height: 1.15;
  color: var(--ink-primary);
}

.kpi-cell__foot {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 10px;
  margin-top: 2px;
}

.kpi-cell__prev {
  font-size: 12px;
  color: var(--ink-muted);
}

.kpi-spark {
  width: 82px;
  height: 28px;
  flex-shrink: 0;
}

.sparkline-chart {
  width: 100%;
  height: 100%;
}

/* 2x2 Grids */
.grid-2 {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 18px;
}

.grid-2 > * {
  min-width: 0;
}

.legend-dot {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.legend-dot i {
  display: inline-block;
  width: 8px;
  height: 8px;
  border-radius: 2px;
}

.chart-wrap {
  padding: 12px 16px 14px;
  height: 244px;
}

.chart-instance {
  width: 100%;
  height: 100%;
}

.chart-empty {
  display: flex;
  align-items: center;
  justify-content: center;
  height: 100%;
  color: var(--ink-muted);
  font-size: 13px;
}

.dashboard-table {
  width: 100%;
}

.cache-highlight {
  color: var(--accent);
  font-weight: 600;
}

.text-muted {
  color: var(--ink-muted);
}

.duration-warn {
  color: var(--status-err);
  font-weight: 600;
}

/* Active Requests Popover */
.active-requests-popover__header {
  font-size: 13px;
  font-weight: 700;
  color: var(--ink-primary);
  margin-bottom: 10px;
  padding-bottom: 8px;
  border-bottom: 1px solid var(--border-subtle);
}

.active-requests-popover__list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.active-request-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 5px 0;
  font-size: 12.5px;
}

.active-request-row__provider {
  font-weight: 600;
  color: var(--ink-primary);
}

.active-request-row__model {
  flex: 1;
  color: var(--ink-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.active-request-row__count {
  font-weight: 700;
  color: var(--accent);
}

.active-requests-popover__empty {
  font-size: 12.5px;
  color: var(--ink-muted);
  text-align: center;
  padding: 10px 0;
}

/* Error Summary */
.error-section {
  overflow: hidden;
}

.error-section :deep(.el-collapse) {
  border: none;
}

.error-section :deep(.el-collapse-item__header) {
  padding: 0 20px;
  height: 50px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-surface);
}

.error-section :deep(.el-collapse-item__wrap) {
  border-bottom: none;
}

.error-section :deep(.el-collapse-item__content) {
  padding: 0;
}

.error-section__title {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 14px;
  font-weight: 700;
  color: var(--ink-primary);
}

.error-section__body {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 20px;
  padding: 18px 20px;
}

.error-chart {
  width: 100%;
  height: 200px;
}

@media (max-width: 1180px) {
  .kpi-strip {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }

  .kpi-cell {
    border-bottom: 1px solid var(--border-subtle);
  }
}

@media (max-width: 960px) {
  .grid-2,
  .error-section__body {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 640px) {
  .kpi-strip {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .kpi-cell:nth-child(2n) {
    border-right: none;
  }

  .kpi-cell:last-child:nth-child(odd) {
    grid-column: 1 / -1;
    border-right: none;
  }
}
</style>
