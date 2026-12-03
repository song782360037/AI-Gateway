<template>
  <ConsoleLayout>
    <div class="console-view">
      <div class="sheet">
        <div class="filter-strip">
          <div class="filter-strip__controls">
            <el-input
              v-model="query.aliasModel"
              placeholder="模型别名（模糊）"
              clearable
              style="width: 165px"
              @keyup.enter="search"
              @clear="search"
            />
            <el-input
              v-model="query.requestId"
              placeholder="请求 ID（精确）"
              clearable
              style="width: 185px"
              @keyup.enter="search"
              @clear="search"
            />
            <el-select
              v-model="query.providerType"
              placeholder="全部协议"
              style="width: 150px"
              clearable
              @change="search"
            >
              <el-option
                v-for="provider in PROVIDER_OPTIONS"
                :key="provider.value"
                :label="provider.label"
                :value="provider.value"
              />
            </el-select>
            <div class="segmented" role="tablist" aria-label="按请求状态筛选">
              <button
                type="button"
                class="segmented__item"
                :class="{ 'is-active': !query.status }"
                @click="setStatusFilter(undefined)"
              >
                全部
              </button>
              <button
                type="button"
                class="segmented__item"
                :class="{ 'is-active': query.status === 'SUCCESS' }"
                @click="setStatusFilter('SUCCESS')"
              >
                成功
              </button>
              <button
                type="button"
                class="segmented__item"
                :class="{ 'is-active': query.status === 'ERROR' }"
                @click="setStatusFilter('ERROR')"
              >
                失败
              </button>
              <button
                type="button"
                class="segmented__item"
                :class="{ 'is-active': query.status === 'REJECTED' }"
                @click="setStatusFilter('REJECTED')"
              >
                已拒绝
              </button>
            </div>
          </div>

          <div class="filter-strip__controls">
            <el-button size="small" @click="showMoreFilters = !showMoreFilters">
              {{ showMoreFilters ? '收起筛选' : '更多筛选' }}
              <span v-if="extraFilterCount > 0" class="extra-count num">({{ extraFilterCount }})</span>
            </el-button>
            <el-button type="primary" size="small" @click="search">查询</el-button>
            <el-button size="small" @click="resetQuery">重置</el-button>
            <el-button size="small" @click="loadData">刷新</el-button>
          </div>

          <div v-show="showMoreFilters" class="filter-extra">
            <el-date-picker
              v-model="dateRange"
              type="datetimerange"
              range-separator="至"
              start-placeholder="开始时间"
              end-placeholder="结束时间"
              style="width: 340px"
              value-format="YYYY-MM-DDTHH:mm:ss"
              @change="onDateRangeChange"
            />
            <el-input
              v-model="query.providerCode"
              placeholder="提供商 code"
              clearable
              style="width: 145px"
              @keyup.enter="search"
            />
            <el-select v-model="query.status" placeholder="全部状态" style="width: 115px" clearable>
              <el-option label="成功" value="SUCCESS" />
              <el-option label="失败" value="ERROR" />
              <el-option label="已取消" value="CANCELLED" />
              <el-option label="已拒绝" value="REJECTED" />
            </el-select>
            <el-select v-model="query.isStream" placeholder="流式：全部" style="width: 115px" clearable>
              <el-option label="流式" :value="true" />
              <el-option label="非流式" :value="false" />
            </el-select>
            <el-select v-model="query.hasRetry" placeholder="重试：全部" style="width: 115px" clearable>
              <el-option label="有重试" :value="true" />
              <el-option label="无重试" :value="false" />
            </el-select>
            <el-select
              v-model="query.hasFailover"
              placeholder="Failover：全部"
              style="width: 130px"
              clearable
            >
              <el-option label="有 Failover" :value="true" />
              <el-option label="无 Failover" :value="false" />
            </el-select>
          </div>
        </div>

        <el-table
          v-loading="loading"
          :data="page.list"
          element-loading-text="正在加载..."
          row-class-name="clickable-log-row"
          @row-click="(row: RequestLogRsp) => openDetail(row.id)"
        >
          <el-table-column label="请求时间" width="156">
            <template #default="{ row }">
              <span class="mono" style="font-size: 12px; color: var(--ink-secondary)">
                {{ formatTime(row.createTime) }}
              </span>
            </template>
          </el-table-column>

          <el-table-column label="模型路由" min-width="190" show-overflow-tooltip>
            <template #default="{ row }">
              <span class="cell-primary mono">{{ row.aliasModel || '-' }}</span>
              <span v-if="row.targetModel" class="cell-sub mono">{{ row.targetModel }}</span>
            </template>
          </el-table-column>

          <el-table-column label="通道与协议" min-width="200" show-overflow-tooltip>
            <template #default="{ row }">
              <div class="provider-cell">
                <span class="cell-primary">{{ row.providerCode || '-' }}</span>
                <span class="proto-token">{{ providerLabel(row.providerType) }}</span>
              </div>
              <span class="cell-sub">
                <span v-if="row.providerApiKeyRemark || row.providerApiKeyMasked" class="mono">
                  {{ row.providerApiKeyRemark || row.providerApiKeyMasked }}
                </span>
                <span v-if="row.isStream"> · SSE</span>
                <span v-if="row.thinkingEnabled === true">
                  · 思考{{ row.thinkingDepth ? `(${formatThinkingDepth(row.thinkingDepth)})` : '' }}
                  {{ row.thinkingMapped ? '[映射]' : '' }}
                </span>
              </span>
            </template>
          </el-table-column>

          <el-table-column label="Token (入 / 出)" width="175" align="right">
            <template #default="{ row }">
              <template v-if="row.totalTokens != null">
                <span class="cell-primary num">{{ row.totalTokens.toLocaleString() }}</span>
                <span class="cell-sub num">
                  {{ row.promptTokens ?? 0 }} / {{ row.completionTokens ?? 0 }}
                  <span v-if="(row.cachedInputTokens ?? 0) > 0" class="cache-inline">
                    · 缓存 {{ row.cachedInputTokens?.toLocaleString() }}
                  </span>
                </span>
              </template>
              <span v-else class="text-muted">-</span>
            </template>
          </el-table-column>

          <el-table-column label="首 Token / 总耗时" width="136" align="right">
            <template #default="{ row }">
              <template v-if="row.durationMs != null">
                <span class="cell-primary num">{{ formatDuration(row.durationMs) }}</span>
                <span class="cell-sub num">
                  {{
                    row.firstTokenLatencyMs != null
                      ? '首T ' + formatDuration(row.firstTokenLatencyMs)
                      : row.isStream
                        ? '流式'
                        : '非流式'
                  }}
                </span>
              </template>
              <span v-else class="text-muted">-</span>
            </template>
          </el-table-column>

          <el-table-column label="治理与终止" min-width="150" show-overflow-tooltip>
            <template #default="{ row }">
              <div class="gov-list">
                <span v-if="row.retryCount && row.retryCount > 0" class="status-badge status-badge--warn">
                  重试 {{ row.retryCount }}
                </span>
                <span v-if="row.failoverCount && row.failoverCount > 0" class="status-badge status-badge--err">
                  Failover {{ row.failoverCount }}
                </span>
                <span
                  v-if="row.circuitOpenSkippedCount && row.circuitOpenSkippedCount > 0"
                  class="status-badge status-badge--warn"
                >
                  熔断跳过 {{ row.circuitOpenSkippedCount }}
                </span>
                <span v-if="row.rateLimitTriggered" class="status-badge status-badge--muted">限流</span>
                <span
                  v-if="!hasGovernanceSignals(row) && !row.rateLimitTriggered"
                  style="font-size: 12.5px; color: var(--ink-secondary)"
                >
                  {{ row.terminalStage ? terminalStageLabel(row.terminalStage) : '-' }}
                </span>
              </div>
              <el-tooltip
                v-if="row.errorCode || row.errorMessage"
                :content="row.errorMessage || row.errorCode || ''"
                placement="top"
              >
                <span class="cell-sub error-detail mono">
                  {{ row.errorCode || row.errorMessage }}
                </span>
              </el-tooltip>
            </template>
          </el-table-column>

          <el-table-column label="状态" width="84">
            <template #default="{ row }">
              <span class="status-badge" :class="statusBadgeClass(row.status)">
                {{ statusLabel(row.status) }}
              </span>
            </template>
          </el-table-column>

          <el-table-column label="链路" width="76" fixed="right" align="right">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click.stop="openDetail(row.id)">
                详情
              </el-button>
            </template>
          </el-table-column>

          <template #empty>
            <div class="table-empty-state">
              <template v-if="loadError">
                <strong>加载失败</strong>
                <p>请检查后端服务后重试</p>
                <div class="table-empty-state__actions">
                  <el-button type="primary" size="small" @click="loadData">重新加载</el-button>
                </div>
              </template>
              <template v-else>
                <strong>{{ hasActiveFilters ? '没有匹配的请求日志' : '暂无请求日志' }}</strong>
                <p>
                  {{
                    hasActiveFilters
                      ? '尝试重置筛选条件'
                      : '当有 API 请求经过网关时，日志将自动记录在此'
                  }}
                </p>
                <div class="table-empty-state__actions">
                  <el-button v-if="hasActiveFilters" size="small" @click="resetQuery">
                    重置筛选
                  </el-button>
                </div>
              </template>
            </div>
          </template>
        </el-table>

        <div class="pager-bar">
          <el-pagination
            v-model:current-page="query.page"
            v-model:page-size="query.pageSize"
            layout="total, sizes, prev, pager, next"
            :page-sizes="[10, 20, 50, 100]"
            :total="page.total"
            @current-change="loadData"
            @size-change="onPageSizeChange"
          />
        </div>
      </div>
    </div>

    <TraceTimelineDrawer
      v-model="detailVisible"
      :loading="detailLoading"
      :data="detailData"
    />
  </ConsoleLayout>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import ConsoleLayout from '../../layout/ConsoleLayout.vue'
import TraceTimelineDrawer from './TraceTimelineDrawer.vue'
import {
  formatDuration,
  formatThinkingDepth,
  formatTime,
  hasGovernanceSignals,
  providerLabel,
  statusLabel,
  terminalStageLabel,
} from '../../utils/request-log'
import { fetchRequestLogDetail, fetchRequestLogPage } from '../../api/request-log'
import type { PageResult } from '../../types/common'
import type { RequestLogQueryReq, RequestLogRsp } from '../../types/request-log'

const PROVIDER_OPTIONS = [
  { label: 'OpenAI Chat', value: 'OPENAI' },
  { label: 'OpenAI Responses', value: 'OPENAI_RESPONSES' },
  { label: 'Anthropic', value: 'ANTHROPIC' },
  { label: 'Gemini', value: 'GEMINI' },
] as const

const showMoreFilters = ref(false)

const query = reactive<RequestLogQueryReq>({
  startTime: undefined,
  endTime: undefined,
  providerType: undefined,
  providerCode: '',
  status: undefined,
  aliasModel: '',
  requestId: '',
  isStream: undefined,
  hasRetry: undefined,
  hasFailover: undefined,
  page: 1,
  pageSize: 20,
})

const page = reactive<PageResult<RequestLogRsp>>({ list: [], total: 0, page: 1, pageSize: 20 })
const loading = ref(false)
const loadError = ref(false)
const dateRange = ref<[string, string] | null>(null)
const detailVisible = ref(false)
const detailLoading = ref(false)
const detailData = ref<RequestLogRsp | null>(null)
let latestLoadRequestId = 0

const extraFilterCount = computed(() => {
  let count = 0
  if (query.startTime || query.endTime) count++
  if (query.providerCode) count++
  if (query.isStream !== undefined) count++
  if (query.hasRetry !== undefined) count++
  if (query.hasFailover !== undefined) count++
  return count
})

const hasActiveFilters = computed(() =>
  Boolean(
    query.startTime ||
      query.endTime ||
      query.providerType ||
      query.providerCode ||
      query.status ||
      query.aliasModel ||
      query.requestId ||
      query.isStream !== undefined ||
      query.hasRetry !== undefined ||
      query.hasFailover !== undefined,
  ),
)

function statusBadgeClass(status?: string | null): string {
  switch (status) {
    case 'SUCCESS':
      return 'status-badge--ok'
    case 'ERROR':
      return 'status-badge--err'
    case 'REJECTED':
      return 'status-badge--warn'
    default:
      return 'status-badge--muted'
  }
}

function setStatusFilter(st: string | undefined) {
  query.status = st
  search()
}

function onDateRangeChange(val: [string, string] | null) {
  if (val) {
    query.startTime = val[0]
    query.endTime = val[1]
    return
  }
  query.startTime = undefined
  query.endTime = undefined
}

async function loadData() {
  const requestId = ++latestLoadRequestId
  loading.value = true
  loadError.value = false
  try {
    const result = await fetchRequestLogPage(query)
    if (requestId !== latestLoadRequestId) return
    Object.assign(page, result)
  } catch {
    if (requestId !== latestLoadRequestId) return
    loadError.value = true
    Object.assign(page, { list: [], total: 0, page: query.page, pageSize: query.pageSize })
  } finally {
    if (requestId === latestLoadRequestId) {
      loading.value = false
    }
  }
}

async function search() {
  query.page = 1
  await loadData()
}

async function resetQuery() {
  dateRange.value = null
  query.startTime = undefined
  query.endTime = undefined
  query.providerType = undefined
  query.providerCode = ''
  query.status = undefined
  query.aliasModel = ''
  query.requestId = ''
  query.isStream = undefined
  query.hasRetry = undefined
  query.hasFailover = undefined
  query.page = 1
  await loadData()
}

async function onPageSizeChange() {
  query.page = 1
  await loadData()
}

async function openDetail(id: number) {
  detailVisible.value = true
  detailLoading.value = true
  detailData.value = null
  try {
    detailData.value = await fetchRequestLogDetail(id)
  } catch {
    ElMessage.error('加载详情失败')
  } finally {
    detailLoading.value = false
  }
}

onMounted(loadData)
</script>

<style scoped>
.extra-count {
  margin-left: 3px;
  color: var(--accent);
}

.provider-cell {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.gov-list {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
}

.cache-inline {
  color: var(--accent);
  font-weight: 600;
}

.error-detail {
  color: var(--status-err);
}

.text-muted {
  color: var(--ink-muted);
}

:deep(.clickable-log-row) {
  cursor: pointer;
}
</style>
