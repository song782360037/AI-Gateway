<template>
  <div>
    <div class="syntax-note">
      <span>
        路由调用约定：请求模型名为 <code>auto</code> 时命中 <code>default</code>，请求
        <code>auto:coding</code> 时命中 <code>coding</code> 策略。
      </span>
    </div>

    <div class="filter-strip">
      <div class="filter-strip__controls">
        <el-input
          v-model.trim="query.routeKey"
          placeholder="路由键（default / coding）"
          clearable
          style="width: 185px"
          @keyup.enter="search"
          @clear="search"
        />
        <el-input
          v-model.trim="query.displayName"
          placeholder="按配置名称搜索"
          clearable
          style="width: 185px"
          @keyup.enter="search"
          @clear="search"
        />
        <el-select
          v-model="query.enabled"
          placeholder="状态：全部"
          style="width: 130px"
          clearable
          @change="search"
        >
          <el-option label="启用" :value="true" />
          <el-option label="禁用" :value="false" />
        </el-select>
        <el-button type="primary" size="small" @click="search">查询</el-button>
        <el-button size="small" @click="resetQuery">重置</el-button>
      </div>
      <div class="filter-strip__controls">
        <el-button size="small" @click="loadData">刷新</el-button>
        <el-button type="primary" size="small" @click="openCreate">+ 新增 Auto 配置</el-button>
      </div>
    </div>

    <el-table v-loading="loading" :data="page.list" element-loading-text="正在加载...">
      <el-table-column prop="routeKey" label="路由键" min-width="130">
        <template #default="{ row }">
          <span class="cell-primary mono">{{ row.routeKey }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="displayName" label="配置名称" min-width="160" />
      <el-table-column label="调度策略" min-width="110">
        <template #default="{ row }">{{ formatStrategy(row.selectionStrategy) }}</template>
      </el-table-column>
      <el-table-column prop="candidateCount" label="候选模型数" width="100" align="right">
        <template #default="{ row }">
          <span class="num">{{ row.candidateCount }}</span>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="90">
        <template #default="{ row }">
          <span class="status-badge" :class="row.enabled ? 'status-badge--ok' : 'status-badge--muted'">
            {{ row.enabled ? '启用' : '禁用' }}
          </span>
        </template>
      </el-table-column>
      <el-table-column prop="updateTime" label="更新时间" min-width="165">
        <template #default="{ row }">
          <span class="mono" style="font-size: 12px; color: var(--ink-muted)">
            {{ row.updateTime ?? '-' }}
          </span>
        </template>
      </el-table-column>
      <el-table-column label="操作" fixed="right" width="230" align="right">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="openCandidates(row)">
            候选模型
          </el-button>
          <el-button link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
          <el-button
            link
            :type="row.enabled ? 'warning' : 'success'"
            size="small"
            @click="toggleConfig(row)"
          >
            {{ row.enabled ? '禁用' : '启用' }}
          </el-button>
          <el-button link type="danger" size="small" @click="removeConfig(row)">删除</el-button>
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
            <strong>{{ hasActiveFilters ? '没有匹配的 Auto 配置' : '暂无 Auto 配置' }}</strong>
            <p>{{ hasActiveFilters ? '尝试重置筛选条件' : '请点击“新增 Auto 配置”创建' }}</p>
            <div class="table-empty-state__actions">
              <el-button v-if="hasActiveFilters" size="small" @click="resetQuery">重置筛选</el-button>
              <el-button type="primary" size="small" @click="openCreate">新增 Auto 配置</el-button>
            </div>
          </template>
        </div>
      </template>
    </el-table>

    <div class="pager-bar">
      <el-pagination
        v-model:current-page="query.page"
        v-model:page-size="query.pageSize"
        layout="total, prev, pager, next"
        :total="page.total"
        @current-change="loadData"
      />
    </div>

    <ConfigFormDialog
      v-model:visible="configDialogVisible"
      :is-edit="isConfigEdit"
      :edit-data="editingConfig"
      @submit="loadData"
    />

    <CandidateDrawer
      v-model:visible="candidateDrawerVisible"
      :config-data="selectedConfig"
      @data-changed="loadData"
    />
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import ConfigFormDialog from './ConfigFormDialog.vue'
import CandidateDrawer from './CandidateDrawer.vue'
import {
  deleteAutoRouteConfig,
  fetchAutoRoutePage,
  toggleAutoRouteConfig,
} from '../../api/auto-route-config'
import type { PageResult } from '../../types/common'
import type { AutoRouteConfigQueryReq, AutoRouteConfigRsp } from '../../types/auto-route'

const query = reactive<AutoRouteConfigQueryReq>({
  routeKey: '',
  displayName: '',
  enabled: undefined,
  page: 1,
  pageSize: 20,
})
const page = reactive<PageResult<AutoRouteConfigRsp>>({ list: [], total: 0, page: 1, pageSize: 20 })
const loading = ref(false)
const loadError = ref(false)

const configDialogVisible = ref(false)
const isConfigEdit = ref(false)
const editingConfig = ref<AutoRouteConfigRsp>()

const candidateDrawerVisible = ref(false)
const selectedConfig = ref<AutoRouteConfigRsp>()

const hasActiveFilters = computed(() =>
  Boolean(query.routeKey || query.displayName || query.enabled !== undefined),
)

async function loadData() {
  loading.value = true
  loadError.value = false
  try {
    const result = await fetchAutoRoutePage(query)
    Object.assign(page, result)
  } catch {
    loadError.value = true
    Object.assign(page, { list: [], total: 0, page: query.page, pageSize: query.pageSize })
  } finally {
    loading.value = false
  }
}

function search() {
  query.page = 1
  loadData()
}

function resetQuery() {
  query.routeKey = ''
  query.displayName = ''
  query.enabled = undefined
  query.page = 1
  loadData()
}

function openCreate() {
  isConfigEdit.value = false
  editingConfig.value = undefined
  configDialogVisible.value = true
}

function openEdit(row: AutoRouteConfigRsp) {
  isConfigEdit.value = true
  editingConfig.value = row
  configDialogVisible.value = true
}

function openCandidates(row: AutoRouteConfigRsp) {
  selectedConfig.value = row
  candidateDrawerVisible.value = true
}

async function toggleConfig(row: AutoRouteConfigRsp) {
  const action = row.enabled ? '禁用' : '启用'
  try {
    await ElMessageBox.confirm(
      `${action}后运行时路由会立即刷新，是否继续？`,
      `${action} Auto 配置`,
      { type: 'warning' },
    )
    await toggleAutoRouteConfig({ id: row.id, versionNo: row.versionNo })
    ElMessage.success(`Auto 配置已${action}`)
    await loadData()
  } catch (error) {
    if (error === 'cancel' || error === 'close') return
  }
}

async function removeConfig(row: AutoRouteConfigRsp) {
  try {
    await ElMessageBox.confirm(
      '删除后将同步删除候选模型并刷新运行时配置，是否继续？',
      '删除 Auto 配置',
      { type: 'warning' },
    )
    await deleteAutoRouteConfig({ id: row.id, versionNo: row.versionNo })
    ElMessage.success('Auto 配置删除成功')
    await loadData()
  } catch (error) {
    if (error === 'cancel' || error === 'close') return
  }
}

function formatStrategy(strategy: string) {
  if (strategy === 'SMART_SCORE' || strategy === 'PRIORITY') {
    return '智能评分'
  }
  return strategy
}

onMounted(loadData)
</script>
