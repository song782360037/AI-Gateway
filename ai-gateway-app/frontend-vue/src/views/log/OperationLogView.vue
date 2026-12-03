<template>
  <ConsoleLayout>
    <div class="console-view">
      <div class="sheet">
        <div class="filter-strip">
          <div class="filter-strip__controls">
            <el-input
              v-model="query.adminUsername"
              placeholder="管理员（前缀）"
              clearable
              style="width: 150px"
              @keyup.enter="search"
              @clear="search"
            />
            <el-select
              v-model="query.action"
              placeholder="全部对象"
              style="width: 190px"
              clearable
              filterable
              allow-create
              @change="search"
            >
              <el-option
                v-for="action in AUDIT_ACTION_OPTIONS"
                :key="action.value"
                :label="action.label"
                :value="action.value"
              />
            </el-select>
            <div class="segmented" role="tablist" aria-label="按操作结果筛选">
              <button
                type="button"
                class="segmented__item"
                :class="{ 'is-active': query.success === undefined }"
                @click="setSuccessFilter(undefined)"
              >
                全部
              </button>
              <button
                type="button"
                class="segmented__item"
                :class="{ 'is-active': query.success === true }"
                @click="setSuccessFilter(true)"
              >
                成功
              </button>
              <button
                type="button"
                class="segmented__item"
                :class="{ 'is-active': query.success === false }"
                @click="setSuccessFilter(false)"
              >
                失败
              </button>
            </div>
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
          </div>

          <div class="filter-strip__controls">
            <el-button type="primary" size="small" @click="search">查询</el-button>
            <el-button size="small" @click="resetQuery">重置</el-button>
            <el-button size="small" @click="loadData">刷新</el-button>
          </div>
        </div>

        <el-table
          v-loading="loading"
          :data="page.list"
          element-loading-text="正在加载..."
        >
          <el-table-column label="操作时间" width="156">
            <template #default="{ row }">
              <span class="mono" style="font-size: 12px; color: var(--ink-secondary)">
                {{ formatTime(row.createTime) }}
              </span>
            </template>
          </el-table-column>

          <el-table-column label="管理员 / 来源 IP" min-width="150" show-overflow-tooltip>
            <template #default="{ row }">
              <span class="cell-primary mono">{{ row.adminUsername || '-' }}</span>
              <span class="cell-sub mono">{{ row.clientIp || '-' }}</span>
            </template>
          </el-table-column>

          <el-table-column label="操作" min-width="210" show-overflow-tooltip>
            <template #default="{ row }">
              <span class="mono" style="font-size: 12px">{{ row.method }}</span>
              <span class="cell-primary mono">{{ formatAuditAction(row.action) }}</span>
              <span class="cell-sub mono">{{ row.path }}</span>
            </template>
          </el-table-column>

          <el-table-column label="操作对象" min-width="190" show-overflow-tooltip>
            <template #default="{ row }">
              <template v-if="row.targetType || row.targetName || row.targetId">
                <span v-if="row.targetType" class="proto-token">{{ row.targetType }}</span>
                <span class="cell-primary mono">{{ row.targetName || row.targetId || '-' }}</span>
                <span v-if="row.targetName && row.targetId" class="cell-sub mono">#{{ row.targetId }}</span>
              </template>
              <span v-else class="text-muted">-</span>
            </template>
          </el-table-column>

          <el-table-column label="摘要" min-width="200" show-overflow-tooltip>
            <template #default="{ row }">
              <el-tooltip
                v-if="row.errorMessage"
                :content="row.errorMessage"
                placement="top"
              >
                <span class="cell-sub error-detail mono">{{ row.errorMessage }}</span>
              </el-tooltip>
              <span v-else-if="row.summary" class="cell-sub">{{ row.summary }}</span>
              <span v-else class="text-muted">-</span>
            </template>
          </el-table-column>

          <el-table-column label="耗时" width="90" align="right">
            <template #default="{ row }">
              <span class="num" style="font-size: 12.5px">
                {{ row.durationMs != null ? row.durationMs + ' ms' : '-' }}
              </span>
            </template>
          </el-table-column>

          <el-table-column label="结果" width="92">
            <template #default="{ row }">
              <span class="status-badge" :class="row.success ? 'status-badge--ok' : 'status-badge--err'">
                {{ row.success ? '成功' : '失败' }}{{ row.statusCode ? ` ${row.statusCode}` : '' }}
              </span>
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
                <strong>{{ hasActiveFilters ? '没有匹配的操作记录' : '暂无操作记录' }}</strong>
                <p>
                  {{
                    hasActiveFilters
                      ? '尝试重置筛选条件'
                      : '管理员对提供商、路由规则、API Key 等配置的写操作会自动记录在此'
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
  </ConsoleLayout>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import ConsoleLayout from '../../layout/ConsoleLayout.vue'
import { formatTime } from '../../utils/request-log'
import { AUDIT_ACTION_OPTIONS, formatAuditAction } from '../../utils/operation-log'
import { fetchOperationLogPage } from '../../api/operation-log'
import type { PageResult } from '../../types/common'
import type { OperationLogQueryReq, OperationLogRsp } from '../../types/operation-log'

const query = reactive<OperationLogQueryReq>({
  adminUsername: '',
  action: undefined,
  success: undefined,
  startTime: undefined,
  endTime: undefined,
  page: 1,
  pageSize: 20,
})

const page = reactive<PageResult<OperationLogRsp>>({ list: [], total: 0, page: 1, pageSize: 20 })
const loading = ref(false)
const loadError = ref(false)
const dateRange = ref<[string, string] | null>(null)
let latestLoadRequestId = 0

const hasActiveFilters = computed(() =>
  Boolean(
    query.adminUsername ||
      query.action ||
      query.success !== undefined ||
      query.startTime ||
      query.endTime,
  ),
)

function setSuccessFilter(success: boolean | undefined) {
  query.success = success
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
    const result = await fetchOperationLogPage({
      ...query,
      adminUsername: query.adminUsername || undefined,
      action: query.action || undefined,
    })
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

function onPageSizeChange() {
  query.page = 1
  loadData()
}

async function resetQuery() {
  query.adminUsername = ''
  query.action = undefined
  query.success = undefined
  query.startTime = undefined
  query.endTime = undefined
  dateRange.value = null
  await search()
}

onMounted(loadData)
</script>
