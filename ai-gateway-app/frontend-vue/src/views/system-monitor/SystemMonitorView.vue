<template>
  <ConsoleLayout>
    <div class="console-view">
      <div class="page-toolbar">
        <div class="page-toolbar__summary">
          <p class="page-toolbar__desc">
            实时观测网关宿主 CPU、物理内存、JVM 堆与上游 HTTP 连接池负载。
          </p>
        </div>
        <div class="page-toolbar__actions">
          <div class="segmented" role="tablist" aria-label="控制实时采样">
            <button
              type="button"
              class="segmented__item"
              :class="{ 'is-active': autoRefresh }"
              @click="setAutoRefresh(true)"
            >
              自动刷新 (3s)
            </button>
            <button
              type="button"
              class="segmented__item"
              :class="{ 'is-active': !autoRefresh }"
              @click="setAutoRefresh(false)"
            >
              暂停采样
            </button>
          </div>
        </div>
      </div>

      <!-- Unified 6-Metric Hardware/JVM Strip -->
      <div class="sheet monitor-kpi">
        <div class="kpi-cell">
          <span class="kpi-cell__label">系统 CPU</span>
          <div class="kpi-cell__value num">
            {{ overview?.systemCpuUsage?.toFixed(1) ?? '0.0' }}%
          </div>
          <span class="kpi-cell__prev num">
            进程 {{ overview?.processCpuUsage?.toFixed(1) ?? '0.0' }}%
          </span>
        </div>

        <div class="kpi-cell">
          <span class="kpi-cell__label">物理内存</span>
          <div class="kpi-cell__value num">
            {{ formatBytes(overview?.usedPhysicalMemory ?? 0) }}
          </div>
          <span class="kpi-cell__prev num">
            共 {{ formatBytes(overview?.totalPhysicalMemory ?? 0) }}
          </span>
        </div>

        <div class="kpi-cell">
          <span class="kpi-cell__label">JVM 堆内存</span>
          <div class="kpi-cell__value num">
            {{ formatBytes(overview?.jvmUsedHeap ?? 0) }}
          </div>
          <span class="kpi-cell__prev num">
            最大 {{ formatBytes(overview?.jvmMaxHeap ?? 0) }}
          </span>
        </div>

        <div class="kpi-cell">
          <span class="kpi-cell__label">活跃线程</span>
          <div class="kpi-cell__value num">
            {{ overview?.activeThreadCount ?? 0 }}
          </div>
          <span class="kpi-cell__prev num">峰值 {{ overview?.peakThreadCount ?? 0 }}</span>
        </div>

        <div class="kpi-cell">
          <span class="kpi-cell__label">HTTP 连接池</span>
          <div class="kpi-cell__value num">
            {{ overview?.connectionPool?.activeConnections ?? 0 }}
          </div>
          <span class="kpi-cell__prev num">
            最大 {{ overview?.connectionPool?.maxConnections ?? 0 }}
          </span>
        </div>

        <div class="kpi-cell">
          <span class="kpi-cell__label">运行时长</span>
          <div class="kpi-cell__value num">
            {{ formatUptime(overview?.uptimeSeconds ?? 0) }}
          </div>
          <span class="kpi-cell__prev num">
            {{ formatStartupTimeBrief(overview?.startupTime ?? 0) }}
          </span>
        </div>
      </div>

      <!-- 2x2 Real-time Trend Charts -->
      <div class="grid-2">
        <div class="sheet">
          <div class="panel-head">
            <span class="panel-head__title">CPU 使用率</span>
            <div class="panel-head__meta">
              <span class="legend-dot"><i style="background: #1d4ed8" />系统</span>
              <span class="legend-dot"><i style="background: #059669" />进程</span>
            </div>
          </div>
          <div class="chart-wrap">
            <v-chart class="chart-instance" :option="cpuTrendOption" autoresize />
          </div>
        </div>

        <div class="sheet">
          <div class="panel-head">
            <span class="panel-head__title">JVM 堆内存使用率</span>
            <span class="panel-head__meta num">
              已用 {{ formatBytes(overview?.jvmUsedHeap ?? 0) }} / 最大
              {{ formatBytes(overview?.jvmMaxHeap ?? 0) }}
            </span>
          </div>
          <div class="chart-wrap">
            <v-chart class="chart-instance" :option="heapTrendOption" autoresize />
          </div>
        </div>

        <div class="sheet">
          <div class="panel-head">
            <span class="panel-head__title">活跃线程趋势</span>
            <span class="panel-head__meta num">
              当前 {{ overview?.activeThreadCount ?? 0 }} · 峰值 {{ overview?.peakThreadCount ?? 0 }}
            </span>
          </div>
          <div class="chart-wrap">
            <v-chart class="chart-instance" :option="threadTrendOption" autoresize />
          </div>
        </div>

        <div class="sheet">
          <div class="panel-head">
            <span class="panel-head__title">HTTP 上游连接池</span>
            <span class="panel-head__meta num">
              活跃 {{ overview?.connectionPool?.activeConnections ?? 0 }} / 最大
              {{ overview?.connectionPool?.maxConnections ?? 0 }}
            </span>
          </div>
          <div class="chart-wrap">
            <v-chart class="chart-instance" :option="connectionTrendOption" autoresize />
          </div>
        </div>
      </div>

      <!-- Structured JVM Runtime Details -->
      <div v-if="jvmInfo" class="sheet">
        <div class="panel-head">
          <span class="panel-head__title">JVM 运行时详情</span>
          <span class="panel-head__meta mono">{{ jvmInfo.jvmName }} · {{ jvmInfo.jvmVersion }}</span>
        </div>

        <div class="jvm-grid">
          <div class="jvm-block">
            <div class="jvm-block__title">内存分区</div>
            <div class="kv-row">
              <span class="kv-row__k">堆内存</span>
              <span class="kv-row__v num">
                {{ formatBytes(jvmInfo.heapMemory.used) }} / {{ formatBytes(jvmInfo.heapMemory.max) }}
                ({{ jvmInfo.heapMemory.usagePercent.toFixed(1) }}%)
              </span>
            </div>
            <div class="quota-bar" style="margin: 2px 0 12px">
              <div
                class="quota-bar__fill"
                :class="barLevelClass(jvmInfo.heapMemory.usagePercent)"
                :style="{ width: Math.min(100, jvmInfo.heapMemory.usagePercent) + '%' }"
              />
            </div>
            <div class="kv-row">
              <span class="kv-row__k">非堆内存</span>
              <span class="kv-row__v num">
                {{ formatBytes(jvmInfo.nonHeapMemory.used) }} /
                {{ formatBytes(jvmInfo.nonHeapMemory.committed) }}
                ({{ jvmInfo.nonHeapMemory.usagePercent.toFixed(1) }}%)
              </span>
            </div>
            <div class="quota-bar" style="margin-top: 2px">
              <div
                class="quota-bar__fill quota-bar__fill--ok"
                :class="barLevelClass(jvmInfo.nonHeapMemory.usagePercent)"
                :style="{ width: Math.min(100, jvmInfo.nonHeapMemory.usagePercent) + '%' }"
              />
            </div>
          </div>

          <div class="jvm-block">
            <div class="jvm-block__title">垃圾回收 (GC)</div>
            <div v-for="gc in jvmInfo.gcInfos" :key="gc.name" class="kv-row">
              <span class="kv-row__k" :title="gc.name">{{ gc.name }}</span>
              <span class="kv-row__v num">
                {{ gc.count }} 次 · {{ formatDuration(gc.totalTimeMs) }}
              </span>
            </div>
            <div v-if="!jvmInfo.gcInfos?.length" class="detail-empty">暂无 GC 数据</div>
          </div>

          <div class="jvm-block">
            <div class="jvm-block__title">线程统计</div>
            <div class="kv-row">
              <span class="kv-row__k">活跃线程</span>
              <span class="kv-row__v num">{{ jvmInfo.threadDetail.activeCount }}</span>
            </div>
            <div class="kv-row">
              <span class="kv-row__k">守护线程</span>
              <span class="kv-row__v num">{{ jvmInfo.threadDetail.daemonCount }}</span>
            </div>
            <div class="kv-row">
              <span class="kv-row__k">历史峰值</span>
              <span class="kv-row__v num">{{ jvmInfo.threadDetail.peakCount }}</span>
            </div>
            <div class="kv-row">
              <span class="kv-row__k">累计创建</span>
              <span class="kv-row__v num">{{ jvmInfo.threadDetail.totalCount }}</span>
            </div>
            <div class="kv-row">
              <span class="kv-row__k">死锁检测</span>
              <span
                class="kv-row__v num"
                :style="{
                  color: jvmInfo.threadDetail.deadlockedCount > 0 ? 'var(--status-err)' : 'var(--status-ok)',
                }"
              >
                {{ jvmInfo.threadDetail.deadlockedCount }}
              </span>
            </div>
          </div>

          <div class="jvm-block">
            <div class="jvm-block__title">类加载器</div>
            <div class="kv-row">
              <span class="kv-row__k">当前已加载</span>
              <span class="kv-row__v num">{{ jvmInfo.loadedClassCount.toLocaleString() }}</span>
            </div>
            <div class="kv-row">
              <span class="kv-row__k">累计加载</span>
              <span class="kv-row__v num">{{ jvmInfo.totalLoadedClassCount.toLocaleString() }}</span>
            </div>
            <div class="kv-row">
              <span class="kv-row__k">已卸载</span>
              <span class="kv-row__v num">{{ jvmInfo.unloadedClassCount.toLocaleString() }}</span>
            </div>
          </div>

          <div class="jvm-block jvm-block--span2">
            <div class="jvm-block__title">JVM 实例与启动参数</div>
            <div class="kv-row">
              <span class="kv-row__k">运行时名称</span>
              <span class="kv-row__v">{{ jvmInfo.jvmName }}</span>
            </div>
            <div class="kv-row">
              <span class="kv-row__k">版本号</span>
              <span class="kv-row__v mono">{{ jvmInfo.jvmVersion }}</span>
            </div>
            <div class="kv-row">
              <span class="kv-row__k">供应商</span>
              <span class="kv-row__v">{{ jvmInfo.jvmVendor }}</span>
            </div>
            <div v-if="jvmInfo.vmArguments" class="kv-row">
              <span class="kv-row__k">启动参数</span>
              <span class="kv-row__v mono" style="font-size: 12px">{{ jvmInfo.vmArguments }}</span>
            </div>
          </div>
        </div>
      </div>
    </div>
  </ConsoleLayout>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref } from 'vue'
import { use } from 'echarts/core'
import { CanvasRenderer } from 'echarts/renderers'
import { LineChart } from 'echarts/charts'
import { GridComponent, LegendComponent, TooltipComponent } from 'echarts/components'
import VChart from 'vue-echarts'
import ConsoleLayout from '../../layout/ConsoleLayout.vue'
import { fetchJvmInfo, fetchSystemOverview, fetchSystemRealtime } from '../../api/system-monitor'
import type { JvmInfo, SystemOverview, SystemRealtime } from '../../types/system-monitor'

use([CanvasRenderer, LineChart, GridComponent, TooltipComponent, LegendComponent])

const overview = ref<SystemOverview | null>(null)
const jvmInfo = ref<JvmInfo | null>(null)
const autoRefresh = ref(true)

const MAX_HISTORY = 60
const realtimeHistory = reactive<{
  timestamps: number[]
  systemCpu: number[]
  processCpu: number[]
  jvmHeapUsage: number[]
  jvmUsedHeap: number[]
  activeThreads: number[]
  activeConnections: number[]
}>({
  timestamps: [],
  systemCpu: [],
  processCpu: [],
  jvmHeapUsage: [],
  jvmUsedHeap: [],
  activeThreads: [],
  activeConnections: [],
})

let realtimeTimer: ReturnType<typeof setInterval> | null = null

function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 B'
  const units = ['B', 'KB', 'MB', 'GB', 'TB']
  const i = Math.min(Math.floor(Math.log(bytes) / Math.log(1024)), units.length - 1)
  return (bytes / Math.pow(1024, i)).toFixed(i === 0 ? 0 : 1) + ' ' + units[i]
}

function formatUptime(seconds: number): string {
  if (seconds <= 0) return '-'
  const d = Math.floor(seconds / 86400)
  const h = Math.floor((seconds % 86400) / 3600)
  const m = Math.floor((seconds % 3600) / 60)
  if (d > 0) return `${d}d ${h}h`
  if (h > 0) return `${h}h ${m}m`
  return `${m}m`
}

function formatStartupTimeBrief(ms: number): string {
  if (!ms) return '-'
  const d = new Date(ms)
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')} 启动`
}

function formatDuration(ms: number): string {
  if (ms < 1000) return ms + 'ms'
  return (ms / 1000).toFixed(2) + 's'
}

function barLevelClass(percent: number): string {
  if (percent >= 90) return 'quota-bar__fill--err'
  if (percent >= 75) return 'quota-bar__fill--warn'
  return ''
}

function buildTrendOption(
  labels: string[],
  series: Array<{ name: string; data: number[]; color: string; area?: boolean }>,
  yUnit: string = '',
) {
  return {
    tooltip: { trigger: 'axis', axisPointer: { type: 'cross' } },
    grid: { left: 12, right: 20, top: 20, bottom: 16, containLabel: true },
    xAxis: {
      type: 'category',
      data: labels,
      axisLine: { lineStyle: { color: '#e4e7ec' } },
      axisTick: { show: false },
      axisLabel: { color: '#667085', fontSize: 11, formatter: (v: string) => v.slice(-5) },
    },
    yAxis: {
      type: 'value',
      axisLine: { show: false },
      splitLine: { lineStyle: { color: '#eceef2' } },
      axisLabel: { color: '#667085', fontSize: 11, formatter: `{value}${yUnit}` },
    },
    series: series.map((s) => ({
      name: s.name,
      type: 'line',
      data: s.data,
      smooth: true,
      symbol: 'none',
      lineStyle: { width: 2.2, color: s.color },
      ...(s.area
        ? {
            areaStyle: {
              color: {
                type: 'linear',
                x: 0,
                y: 0,
                x2: 0,
                y2: 1,
                colorStops: [
                  { offset: 0, color: s.color + '24' },
                  { offset: 1, color: s.color + '03' },
                ],
              },
            },
          }
        : {}),
    })),
  }
}

const cpuTrendOption = computed(() => {
  const labels = realtimeHistory.timestamps.map((t) => new Date(t).toLocaleTimeString('zh-CN'))
  return buildTrendOption(
    labels,
    [
      { name: '系统 CPU', data: realtimeHistory.systemCpu, color: '#1d4ed8', area: true },
      { name: '进程 CPU', data: realtimeHistory.processCpu, color: '#059669' },
    ],
    '%',
  )
})

const heapTrendOption = computed(() => {
  const labels = realtimeHistory.timestamps.map((t) => new Date(t).toLocaleTimeString('zh-CN'))
  return buildTrendOption(
    labels,
    [{ name: '堆使用率', data: realtimeHistory.jvmHeapUsage, color: '#1e293b', area: true }],
    '%',
  )
})

const threadTrendOption = computed(() => {
  const labels = realtimeHistory.timestamps.map((t) => new Date(t).toLocaleTimeString('zh-CN'))
  return buildTrendOption(labels, [
    { name: '活跃线程', data: realtimeHistory.activeThreads, color: '#0369a1', area: true },
  ])
})

const connectionTrendOption = computed(() => {
  const labels = realtimeHistory.timestamps.map((t) => new Date(t).toLocaleTimeString('zh-CN'))
  return buildTrendOption(labels, [
    { name: '活跃连接', data: realtimeHistory.activeConnections, color: '#d97706', area: true },
  ])
})

async function loadOverview() {
  try {
    overview.value = await fetchSystemOverview()
  } catch {
    // 拦截器处理
  }
}

async function loadJvmInfo() {
  try {
    jvmInfo.value = await fetchJvmInfo()
  } catch {
    // 拦截器处理
  }
}

async function loadRealtime() {
  try {
    const data: SystemRealtime = await fetchSystemRealtime()
    realtimeHistory.timestamps.push(data.timestamp)
    realtimeHistory.systemCpu.push(data.systemCpuUsage)
    realtimeHistory.processCpu.push(data.processCpuUsage)
    realtimeHistory.jvmHeapUsage.push(data.jvmHeapUsage)
    realtimeHistory.jvmUsedHeap.push(data.jvmUsedHeap)
    realtimeHistory.activeThreads.push(data.activeThreadCount)
    realtimeHistory.activeConnections.push(data.activeConnections)
    if (realtimeHistory.timestamps.length > MAX_HISTORY) {
      const keys = [
        'timestamps',
        'systemCpu',
        'processCpu',
        'jvmHeapUsage',
        'jvmUsedHeap',
        'activeThreads',
        'activeConnections',
      ] as const
      keys.forEach((k) => realtimeHistory[k].shift())
    }
  } catch {
    // 静默失败
  }
}

function startTimer() {
  if (!realtimeTimer && autoRefresh.value) {
    realtimeTimer = setInterval(loadRealtime, 3000)
  }
}

function stopTimer() {
  if (realtimeTimer) {
    clearInterval(realtimeTimer)
    realtimeTimer = null
  }
}

function setAutoRefresh(enabled: boolean) {
  autoRefresh.value = enabled
  if (enabled) {
    loadRealtime()
    startTimer()
  } else {
    stopTimer()
  }
}

function onVisibilityChange() {
  if (document.hidden) {
    stopTimer()
  } else {
    loadOverview()
    loadJvmInfo()
    if (autoRefresh.value) {
      loadRealtime()
      startTimer()
    }
  }
}

onMounted(() => {
  loadOverview()
  loadJvmInfo()
  loadRealtime()
  startTimer()
  document.addEventListener('visibilitychange', onVisibilityChange)
})

onUnmounted(() => {
  stopTimer()
  document.removeEventListener('visibilitychange', onVisibilityChange)
})
</script>

<style scoped>
.monitor-kpi {
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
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

.kpi-cell__label {
  font-size: 13px;
  font-weight: 600;
  color: var(--ink-secondary);
}

.kpi-cell__value {
  font-size: 23px;
  font-weight: 800;
  letter-spacing: -0.02em;
  line-height: 1.15;
  color: var(--ink-primary);
}

.kpi-cell__prev {
  font-size: 12px;
  color: var(--ink-muted);
}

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
  height: 236px;
}

.chart-instance {
  width: 100%;
  height: 100%;
}

.jvm-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
}

.jvm-block {
  padding: 18px 20px;
  border-right: 1px solid var(--border-subtle);
  border-bottom: 1px solid var(--border-subtle);
}

.jvm-block:nth-child(3n) {
  border-right: none;
}

.jvm-block--span2 {
  grid-column: span 2;
  border-right: none;
}

.jvm-block__title {
  font-size: 13px;
  font-weight: 700;
  color: var(--ink-primary);
  margin-bottom: 12px;
}

.kv-row {
  display: flex;
  justify-content: space-between;
  align-items: baseline;
  gap: 12px;
  padding: 7px 0;
  border-bottom: 1px solid #f1f3f6;
  font-size: 13px;
}

.kv-row:last-child {
  border-bottom: none;
}

.kv-row__k {
  color: var(--ink-muted);
  flex-shrink: 0;
}

.kv-row__v {
  color: var(--ink-primary);
  font-weight: 600;
  text-align: right;
  word-break: break-all;
}

.detail-empty {
  font-size: 13px;
  color: var(--ink-muted);
  padding: 8px 0;
}

@media (max-width: 1180px) {
  .monitor-kpi {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }

  .kpi-cell {
    border-bottom: 1px solid var(--border-subtle);
  }

  .jvm-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 960px) {
  .grid-2 {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 640px) {
  .monitor-kpi {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .kpi-cell:nth-child(2n) {
    border-right: none;
  }

  .jvm-grid {
    grid-template-columns: 1fr;
  }

  .jvm-block {
    border-right: none;
  }

  .jvm-block--span2 {
    grid-column: span 1;
  }
}
</style>
