<template>
  <ConsoleLayout>
    <!-- 页面摘要区 — hero 卡片（增强版：3个统计卡片） -->
    <div class="provider-page-hero">
      <div class="provider-page-hero__main">
        <p class="provider-page-hero__eyebrow">Provider Console</p>
        <h3 class="provider-page-hero__title">提供商管理</h3>
        <p class="provider-page-hero__desc">
          统一维护接入通道与模型路由。编辑提供商可管理 API Key，展开行查看路由规则。
        </p>
      </div>
      <div class="provider-page-hero__meta">
        <div class="provider-page-hero__stat-strip">
          <div class="provider-page-hero__stat">
            <span class="provider-page-hero__stat-label">总数</span>
            <strong class="provider-page-hero__stat-value">{{ providerPage.total }}</strong>
          </div>
          <div class="provider-page-hero__stat">
            <span class="provider-page-hero__stat-label">已启用</span>
            <strong class="provider-page-hero__stat-value provider-page-hero__stat-value--success">{{ enabledCount }}</strong>
          </div>
          <div class="provider-page-hero__stat">
            <span class="provider-page-hero__stat-label">已禁用</span>
            <strong class="provider-page-hero__stat-value provider-page-hero__stat-value--muted">{{ disabledCount }}</strong>
          </div>
        </div>
        <div class="provider-page-hero__actions">
          <el-button type="primary" @click="openCreateProvider">
            <el-icon style="margin-right: 4px"><Plus /></el-icon>新增提供商
          </el-button>
          <el-button plain @click="globalHeadersDialogVisible = true">
            <el-icon style="margin-right: 4px"><Setting /></el-icon>全局请求头
          </el-button>
          <el-button plain @click="loadProviders">
            <el-icon style="margin-right: 4px"><RefreshRight /></el-icon>刷新
          </el-button>
        </div>
      </div>
    </div>

    <!-- 筛选卡片 -->
    <div class="provider-card">
      <div class="provider-toolbar">
        <el-form :inline="true" :model="providerQuery" class="filter-bar">
          <el-form-item label="提供商名称">
            <el-input
              v-model="providerQuery.providerCode"
              placeholder="openai-main"
              clearable
              size="default"
            />
          </el-form-item>
          <el-form-item label="提供商类型">
            <el-select
              v-model="providerQuery.providerType"
              placeholder="全部"
              clearable
              style="width: 160px"
              size="default"
            >
              <el-option label="OpenAI Chat" value="OPENAI" />
              <el-option label="Response" value="OPENAI_RESPONSES" />
              <el-option label="Anthropic" value="ANTHROPIC" />
              <el-option label="Gemini" value="GEMINI" />
            </el-select>
          </el-form-item>
          <el-form-item label="启用状态">
            <el-select
              v-model="enabledFilter"
              placeholder="全部"
              style="width: 120px"
              size="default"
            >
              <el-option label="全部" value="all" />
              <el-option label="启用" value="true" />
              <el-option label="禁用" value="false" />
            </el-select>
          </el-form-item>
          <el-form-item>
            <el-button type="primary" size="default" @click="searchProviders">查询</el-button>
            <el-button size="default" @click="resetProviderQuery">重置</el-button>
          </el-form-item>
        </el-form>
      </div>
    </div>

    <!-- 表卡片 -->
    <div class="provider-card">
      <div class="provider-card-header">
        <div class="provider-card-header__main">
          <span class="provider-card-header__title">提供商列表</span>
          <p class="provider-card-header__desc">展开任意行查看该提供商下的模型路由规则。</p>
        </div>
      </div>

      <el-table
        ref="providerTableRef"
        v-loading="providerLoading"
        :data="providerPage.list"
        stripe
        row-key="id"
        element-loading-text="正在加载..."
        @expand-change="handleExpandChange"
      >
        <!-- 拖拽排序手柄列 -->
        <el-table-column width="40" align="center" class-name="drag-handle-col">
          <template #default>
            <el-icon class="drag-handle"><Rank /></el-icon>
          </template>
        </el-table-column>

        <!-- 展开列：路由规则 -->
        <el-table-column type="expand">
          <template #default="{ row }">
            <div :class="`expand-row-border expand-row-border--${row.providerType}`">
              <ProviderRedirectExpandRow
                v-if="expandedRows.has(row.id)"
                :ref="(el) => setExpandRowRef(row.id, el as ExpandRowExpose | null)"
                :provider-code="row.providerCode"
                :provider-type="row.providerType"
                @add-redirect="openCreateRedirect"
                @edit-redirect="openEditRedirect"
                @toggle-redirect="toggleRedirect"
                @delete-redirect="removeRedirect"
                @routes-loaded="(count) => onRoutesLoaded(row.id, count)"
              />
            </div>
          </template>
        </el-table-column>

        <el-table-column prop="providerCode" label="提供商" min-width="140" align="center" />
        <el-table-column label="类型" min-width="80" align="center">
          <template #default="{ row }">
            <el-tag size="small" :type="providerTagType(row.providerType)">
              {{ providerLabel(row.providerType) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" min-width="65" align="center">
          <template #default="{ row }">
            <el-switch
              :model-value="row.enabled"
              size="small"
              :loading="togglingIds.has(row.id)"
              @change="(val: boolean) => handleToggleSwitch(row, val)"
            />
          </template>
        </el-table-column>
        <el-table-column prop="priority" label="优先级" min-width="60" align="center" />
        <el-table-column label="支持协议" min-width="200" align="center">
          <template #default="{ row }">
            <template v-if="row.supportedProtocols && row.supportedProtocols.length > 0">
              <el-tag
                v-for="protocol in row.supportedProtocols"
                :key="protocol"
                size="small"
                :type="providerTagType(protocol)"
                style="margin: 2px"
              >
                {{ providerLabel(protocol) }}
              </el-tag>
            </template>
            <el-tag v-else size="small" type="success">全部</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="Key 数量" min-width="60" align="center">
          <template #default="{ row }">
            <el-tag
              size="small"
              :type="(row.apiKeyCount ?? 0) > 0 ? 'success' : 'danger'"
            >
              {{ row.apiKeyCount ?? 0 }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="路由规则" min-width="65" align="center">
          <template #default="{ row }">
            <span
              v-if="redirectCountLoading"
              class="redirect-count-loading"
            >...</span>
            <span
              v-else
              class="redirect-count-link"
              :class="{ 'redirect-count-link--active': redirectCountMap[row.id] > 0 }"
              @click="toggleRowExpand(row)"
            >
              {{ redirectDisplay(row.id) }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="操作" fixed="right" width="130" align="center">
          <template #default="{ row }">
            <el-tooltip content="编辑" placement="top">
              <el-button
                class="action-icon-btn"
                aria-label="编辑提供商"
                @click="openEditProvider(row)"
              >
                <el-icon :size="17"><Edit /></el-icon>
              </el-button>
            </el-tooltip>
            <el-tooltip
              :content="testResultTooltip(row.id)"
              placement="top"
            >
              <el-button
                class="action-icon-btn"
                :aria-label="testingIds.has(row.id) ? '测试中' : '测试连接'"
                :type="testResultBtnType(row.id)"
                :loading="testingIds.has(row.id)"
                @click="handleTestConnection(row)"
              >
                <el-icon :size="17"><Link /></el-icon>
              </el-button>
            </el-tooltip>
            <el-tooltip content="删除" placement="top">
              <el-button
                class="action-icon-btn action-icon-btn--danger"
                aria-label="删除提供商"
                @click="removeProvider(row.id)"
              >
                <el-icon :size="17"><Delete /></el-icon>
              </el-button>
            </el-tooltip>
          </template>
        </el-table-column>

        <template #empty>
          <div class="table-empty-state provider-empty-state">
            <template v-if="providerLoadError">
              <div class="provider-empty-state__icon provider-empty-state__icon--error">!</div>
              <strong>加载失败</strong>
              <p>请检查后端服务后重试</p>
              <div class="table-empty-state__actions">
                <el-button type="primary" size="small" @click="loadProviders">重新加载</el-button>
              </div>
            </template>
            <template v-else>
              <div class="provider-empty-state__icon">P</div>
              <strong>{{ hasActiveFilters ? '没有匹配的提供商' : '暂无提供商' }}</strong>
              <p>{{ hasActiveFilters ? '尝试重置筛选条件' : '点击"新增提供商"开始配置' }}</p>
              <div class="table-empty-state__actions">
                <el-button v-if="hasActiveFilters" size="small" @click="resetProviderQuery"
                  >重置筛选</el-button
                >
                <el-button type="primary" size="small" @click="openCreateProvider"
                  >新增提供商</el-button
                >
              </div>
            </template>
          </div>
        </template>
      </el-table>

      <div class="pager-bar">
        <el-pagination
          v-model:current-page="providerQuery.page"
          v-model:page-size="providerQuery.pageSize"
          layout="total, sizes, prev, pager, next"
          :page-sizes="[5, 10, 20, 50]"
          :total="providerPage.total"
          @current-change="loadProviders"
          @size-change="loadProviders"
        />
      </div>
    </div>

    <!-- Provider 新增/编辑弹窗 -->
    <ProviderFormDialog
      v-if="providerDialogVisible"
      :visible="providerDialogVisible"
      :model-value="currentProvider"
      @close="closeProviderDialog"
      @submit="submitProviderForm"
    />

    <!-- 路由规则 新增/编辑弹窗（providerCode 锁定） -->
    <ModelRedirectFormDialog
      v-if="redirectDialogVisible"
      :visible="redirectDialogVisible"
      :model-value="currentRedirect"
      :provider-code-locked="true"
      :locked-provider-code="lockedProviderCode"
      @close="closeRedirectDialog"
      @submit="submitRedirectForm"
    />

    <!-- 全局自定义请求头弹窗 -->
    <GlobalHeadersDialog
      v-if="globalHeadersDialogVisible"
      :visible="globalHeadersDialogVisible"
      @close="globalHeadersDialogVisible = false"
    />
  </ConsoleLayout>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Delete, Edit, Link, Plus, RefreshRight, Rank, Setting } from '@element-plus/icons-vue'
import Sortable from 'sortablejs'
import ConsoleLayout from '../../layout/ConsoleLayout.vue'
import ProviderFormDialog from '../../components/provider/ProviderFormDialog.vue'
import GlobalHeadersDialog from '../../components/provider/GlobalHeadersDialog.vue'
import ProviderRedirectExpandRow from '../../components/provider/ProviderRedirectExpandRow.vue'
import ModelRedirectFormDialog from '../../components/model/ModelRedirectFormDialog.vue'
import {
  addProvider,
  batchUpdatePriority,
  deleteProvider,
  fetchProviderPage,
  testConnection,
  toggleProvider,
  updateProvider,
} from '../../api/provider-config'
import {
  addModelRedirect,
  deleteModelRedirect,
  fetchModelRedirectPage,
  toggleModelRedirect,
  updateModelRedirect,
} from '../../api/model-redirect-config'
import type { PageResult } from '../../types/common'
import type {
  ConnectionTestResult,
  ProviderConfigAddReq,
  ProviderConfigQueryReq,
  ProviderConfigRsp,
  ProviderConfigUpdateReq,
} from '../../types/provider'
import type {
  ModelRedirectConfigAddReq,
  ModelRedirectConfigRsp,
  ModelRedirectConfigUpdateReq,
} from '../../types/model'

type ExpandRowExpose = {
  refresh: () => Promise<void> | void
}

/* ==================== Provider 列表 ==================== */

const providerQuery = reactive<ProviderConfigQueryReq>({
  providerCode: '',
  providerType: '',
  page: 1,
  pageSize: 10,
})

const enabledFilter = ref<'all' | 'true' | 'false'>('all')
const providerPage = reactive<PageResult<ProviderConfigRsp>>({
  list: [],
  total: 0,
  page: 1,
  pageSize: 10,
})
const providerLoading = ref(false)
const providerLoadError = ref(false)

/** Hero 区统计 */
const enabledCount = computed(() => providerPage.list.filter((p) => p.enabled).length)
const disabledCount = computed(() => providerPage.list.filter((p) => !p.enabled).length)

/* ==================== 全局请求头弹窗 ==================== */

const globalHeadersDialogVisible = ref(false)

const hasActiveFilters = computed(() =>
  Boolean(
    providerQuery.providerCode || providerQuery.providerType || enabledFilter.value !== 'all',
  ),
)

async function loadProviders() {
  providerLoading.value = true
  providerLoadError.value = false

  try {
    const result = await fetchProviderPage({
      ...providerQuery,
      enabled: enabledFilter.value === 'all' ? undefined : enabledFilter.value === 'true',
    })
    Object.assign(providerPage, result)
    // 预加载所有路由规则计数（异步，不阻塞表格渲染）
    prefetchRedirectCounts().catch(() => { /* 非阻塞 */ })
  } catch {
    providerLoadError.value = true
    Object.assign(providerPage, {
      list: [],
      total: 0,
      page: providerQuery.page,
      pageSize: providerQuery.pageSize,
    })
  } finally {
    providerLoading.value = false
    nextTick(() => {
      if (!sortSaving.value) initSortable()
    })
  }
}

function searchProviders() {
  providerQuery.page = 1
  loadProviders()
}

function resetProviderQuery() {
  providerQuery.providerCode = ''
  providerQuery.providerType = ''
  providerQuery.page = 1
  enabledFilter.value = 'all'
  loadProviders()
}

/* ==================== 展开行管理 ==================== */

const expandedRows = ref(new Set<number>())
const expandRowRefs = reactive<Record<number, ExpandRowExpose | undefined>>({})
const redirectCountMap = ref<Record<number, number>>({})
const redirectCountLoading = ref(false)

function setExpandRowRef(providerId: number, el: ExpandRowExpose | null) {
  if (el) {
    expandRowRefs[providerId] = el
    return
  }
  delete expandRowRefs[providerId]
}

function handleExpandChange(row: ProviderConfigRsp, expandedRowsList: ProviderConfigRsp[]) {
  const isExpanded = expandedRowsList.some((r) => r.id === row.id)
  if (isExpanded) {
    expandedRows.value.add(row.id)
  } else {
    expandedRows.value.delete(row.id)
    delete expandRowRefs[row.id]
  }
}

/** 展开行路由规则加载完成回调，缓存数量到 redirectCountMap */
function onRoutesLoaded(providerId: number, count: number) {
  redirectCountMap.value[providerId] = count
}

/** 预加载所有 Provider 的路由规则计数（分页拉取，不阻塞 UI） */
async function prefetchRedirectCounts() {
  redirectCountLoading.value = true
  try {
    const allItems: ModelRedirectConfigRsp[] = []
    let page = 1
    // 循环分页，直到拉完所有数据
    while (true) {
      const result = await fetchModelRedirectPage({ page, pageSize: 100 })
      allItems.push(...result.list)
      // 已拉取数 >= 总数则终止
      if (allItems.length >= result.total) break
      page++
    }
    const countByProvider = new Map<string, number>()
    for (const item of allItems) {
      countByProvider.set(item.providerCode, (countByProvider.get(item.providerCode) ?? 0) + 1)
    }
    for (const p of providerPage.list) {
      redirectCountMap.value[p.id] = countByProvider.get(p.providerCode) ?? 0
    }
  } catch {
    // 预加载失败不阻塞页面
  } finally {
    redirectCountLoading.value = false
  }
}

/** 路由规则列显示：未加载 → &mdash; / 0条 → 透传 / 有数据 → 数字 */
function redirectDisplay(providerId: number): string {
  const val = redirectCountMap.value[providerId]
  if (val === undefined) return '\u2014'
  if (val === 0) return '透传'
  return String(val)
}

/** 点击路由规则数时，展开/收起对应行 */
function toggleRowExpand(row: ProviderConfigRsp) {
  const table = providerTableRef.value
  if (!table) return
  if (expandedRows.value.has(row.id)) {
    // 已展开 → 收起
    table.toggleRowExpansion(row, false)
  } else {
    // 未展开 → 展开
    table.toggleRowExpansion(row, true)
  }
}

function refreshExpandRow(providerId: number) {
  expandRowRefs[providerId]?.refresh()
}

function refreshExpandRowByProviderCode(providerCode: string) {
  const provider = providerPage.list.find((p) => p.providerCode === providerCode)
  if (provider) {
    refreshExpandRow(provider.id)
  }
}

/* ==================== Provider 弹窗 ==================== */

const providerDialogVisible = ref(false)
const currentProvider = ref<ProviderConfigRsp | null>(null)

function openCreateProvider() {
  currentProvider.value = null
  providerDialogVisible.value = true
}

function openEditProvider(item: ProviderConfigRsp) {
  currentProvider.value = item
  providerDialogVisible.value = true
}

function closeProviderDialog() {
  providerDialogVisible.value = false
}

async function submitProviderForm(payload: ProviderConfigAddReq | ProviderConfigUpdateReq) {
  try {
    if ('id' in payload) {
      await updateProvider(payload as ProviderConfigUpdateReq)
      ElMessage.success('提供商更新成功')
    } else {
      await addProvider(payload as ProviderConfigAddReq)
      ElMessage.success('提供商新增成功')
    }
    providerDialogVisible.value = false
    await loadProviders()
  } catch {
    // 请求层已统一处理错误提示
  }
}

async function removeProvider(id: number) {
  try {
    await ElMessageBox.confirm('删除后将不可恢复，是否继续？', '删除提供商', { type: 'warning' })
    await deleteProvider(id)
    ElMessage.success('提供商删除成功')
    await loadProviders()
  } catch (error) {
    if (error === 'cancel' || error === 'close') return
  }
}

/* ==================== Switch 切换启用/禁用 ==================== */

const togglingIds = reactive(new Set<number>())

async function handleToggleSwitch(item: ProviderConfigRsp, newVal: boolean) {
  const action = newVal ? '启用' : '禁用'
  // 禁用操作需要二次确认
  if (!newVal) {
    try {
      await ElMessageBox.confirm(
        `确定要${action}提供商「${item.displayName || item.providerCode}」吗？`,
        `${action}提供商`,
        { type: 'warning' },
      )
    } catch {
      return // 用户取消
    }
  }

  togglingIds.add(item.id)
  try {
    await toggleProvider(item.id, item.versionNo)
    ElMessage.success(`提供商已${action}`)
    await loadProviders()
  } catch {
    // 请求层已统一处理错误提示
  } finally {
    togglingIds.delete(item.id)
  }
}

/* ==================== 测试连接（内联结果） ==================== */

const testingIds = reactive(new Set<number>())
const testResults = reactive(new Map<number, ConnectionTestResult>())

function testResultTooltip(providerId: number): string {
  const r = testResults.get(providerId)
  if (!r) return '测试连接'
  if (r.success) return `连接正常，延迟 ${r.latencyMs}ms`
  return `测试失败：${r.errorMessage ?? '未知错误'}`
}

function testResultBtnType(providerId: number): '' | 'success' | 'danger' | 'primary' {
  const r = testResults.get(providerId)
  if (!r) return ''
  return r.success ? 'success' : 'danger'
}

async function handleTestConnection(item: ProviderConfigRsp) {
  if (testingIds.has(item.id)) return
  testingIds.add(item.id)

  try {
    const result = await testConnection(item.id)
    testResults.set(item.id, result)
    // 6 秒后清除结果标记（颜色恢复到默认）
    setTimeout(() => {
      testResults.delete(item.id)
    }, 6000)
  } catch {
    // 请求层已统一处理错误提示
  } finally {
    testingIds.delete(item.id)
  }
}

/* ==================== 路由规则弹窗 ==================== */

const redirectDialogVisible = ref(false)
const currentRedirect = ref<ModelRedirectConfigRsp | null>(null)
const lockedProviderCode = ref('')
const activeProviderId = ref<number | null>(null)

function openCreateRedirect(providerCode: string) {
  const provider = providerPage.list.find((p) => p.providerCode === providerCode)
  activeProviderId.value = provider?.id ?? null

  currentRedirect.value = null
  lockedProviderCode.value = providerCode
  redirectDialogVisible.value = true
}

function openEditRedirect(item: ModelRedirectConfigRsp) {
  const provider = providerPage.list.find((p) => p.providerCode === item.providerCode)
  activeProviderId.value = provider?.id ?? null

  currentRedirect.value = item
  lockedProviderCode.value = item.providerCode
  redirectDialogVisible.value = true
}

function closeRedirectDialog() {
  redirectDialogVisible.value = false
}

async function submitRedirectForm(
  payload: ModelRedirectConfigAddReq | ModelRedirectConfigUpdateReq,
) {
  try {
    if ('id' in payload) {
      await updateModelRedirect(payload)
      ElMessage.success('路由规则更新成功')
    } else {
      await addModelRedirect(payload)
      ElMessage.success('路由规则新增成功')
    }
    redirectDialogVisible.value = false
    if (activeProviderId.value !== null) {
      refreshExpandRow(activeProviderId.value)
    }
    prefetchRedirectCounts()
  } catch {
    // 请求层已统一处理错误提示
  }
}

async function toggleRedirect(item: ModelRedirectConfigRsp) {
  const action = item.enabled ? '禁用' : '启用'
  try {
    await ElMessageBox.confirm(
      `确定要${action}路由规则「${item.aliasName}」吗？`,
      `${action}路由规则`,
      { type: 'warning' },
    )
    await toggleModelRedirect(item.id, item.versionNo)
    ElMessage.success(`路由规则已${action}`)
    const provider = providerPage.list.find((p) => p.providerCode === item.providerCode)
    if (provider) refreshExpandRow(provider.id)
    prefetchRedirectCounts()
  } catch (error) {
    if (error === 'cancel' || error === 'close') return
  }
}

async function removeRedirect(item: ModelRedirectConfigRsp) {
  try {
    await ElMessageBox.confirm('删除后将不可恢复，是否继续？', '删除路由规则', { type: 'warning' })
    await deleteModelRedirect(item.id)
    ElMessage.success('路由规则删除成功')
    refreshExpandRowByProviderCode(item.providerCode)
    prefetchRedirectCounts()
  } catch (error) {
    if (error === 'cancel' || error === 'close') return
  }
}

/* ==================== 类型标签映射 ==================== */

const providerLabelMap: Record<string, string> = {
  OPENAI: 'OpenAI Chat',
  OPENAI_RESPONSES: 'Response',
  ANTHROPIC: 'Anthropic',
  GEMINI: 'Gemini',
}

const providerTagTypeMap: Record<string, string> = {
  OPENAI: 'primary',
  OPENAI_RESPONSES: 'primary',
  ANTHROPIC: 'warning',
  GEMINI: 'success',
}

function providerLabel(type: string): string {
  return providerLabelMap[type] ?? type
}

function providerTagType(type: string): string {
  return providerTagTypeMap[type] ?? 'info'
}

/* ==================== 初始化 ==================== */

onMounted(loadProviders)

/* ==================== 拖拽排序 ==================== */

const providerTableRef = ref<InstanceType<(typeof import('element-plus'))['ElTable']>>()
let sortableInstance: Sortable | null = null
const sortSaving = ref(false)

function initSortable() {
  const table = providerTableRef.value
  if (!table) return

  const el = table.$el as HTMLElement
  const tbody = el.querySelector('.el-table__body-wrapper tbody') as HTMLElement
  if (!tbody) return

  sortableInstance?.destroy()

  sortableInstance = Sortable.create(tbody, {
    handle: '.drag-handle',
    draggable: '.el-table__row',
    animation: 200,
    ghostClass: 'sortable-ghost',
    chosenClass: 'sortable-chosen',
    dragClass: 'sortable-drag',
    onEnd: async (evt) => {
      const { oldIndex, newIndex } = evt
      if (oldIndex === undefined || newIndex === undefined || oldIndex === newIndex) return
      if (sortSaving.value) return

      const list = [...providerPage.list]
      const [moved] = list.splice(oldIndex, 1)
      list.splice(newIndex, 0, moved)

      const maxPriority = providerPage.list[0]?.priority ?? list.length
      const priorityItems = list.map((item, idx) => ({
        id: item.id,
        versionNo: item.versionNo,
        priority: maxPriority - idx,
      }))

      providerPage.list.splice(0, providerPage.list.length, ...list)

      sortSaving.value = true
      try {
        await batchUpdatePriority(priorityItems)
        await loadProviders()
        ElMessage.success('优先级排序已更新')
      } catch {
        await loadProviders()
      } finally {
        sortSaving.value = false
        nextTick(() => initSortable())
      }
    },
  })
}

onUnmounted(() => {
  sortableInstance?.destroy()
  sortableInstance = null
})
</script>

<style scoped>
/* ==================== 操作列图标按钮 ==================== */
.action-icon-btn {
  padding: 4px;
  border: none;
  background: transparent;
  color: var(--text-secondary);
  transition: color var(--transition-fast);
}

.action-icon-btn:hover {
  color: var(--color-primary);
  background: rgba(var(--color-primary-rgb), 0.06);
}

.action-icon-btn:focus-visible {
  box-shadow: 0 0 0 2px rgba(var(--color-primary-rgb), 0.2);
}

.action-icon-btn--danger:hover {
  color: #dc2626;
  background: rgba(239, 68, 68, 0.08);
}

/* ==================== 路由规则数链接 ==================== */
.redirect-count-loading {
  color: var(--text-muted);
  font-size: 13px;
  letter-spacing: 2px;
}

.redirect-count-link {
  cursor: pointer;
  color: var(--text-secondary);
  font-size: 13px;
  font-weight: 500;
  padding: 2px 10px;
  border-radius: var(--radius-full);
  transition: all var(--transition-fast);
  border: 1px solid transparent;
}

.redirect-count-link:hover {
  color: var(--color-primary);
  border-color: rgba(var(--color-primary-rgb), 0.2);
  background: rgba(var(--color-primary-rgb), 0.04);
}

.redirect-count-link--active {
  color: var(--color-primary);
  font-weight: 600;
}

/* ==================== 展开行左侧彩色边条 ==================== */
.expand-row-border {
  position: relative;
}

.expand-row-border::before {
  content: '';
  position: absolute;
  top: 0;
  left: 0;
  bottom: 0;
  width: 3px;
  border-radius: 0 2px 2px 0;
  opacity: 0.6;
}

.expand-row-border--OPENAI::before,
.expand-row-border--OPENAI_RESPONSES::before {
  background: var(--color-primary);
}

.expand-row-border--ANTHROPIC::before {
  background: #f59e0b;
}

.expand-row-border--GEMINI::before {
  background: var(--color-accent);
}

/* ==================== Hero 区统计卡片行 ==================== */
.provider-page-hero__stat-strip {
  display: flex;
  gap: 12px;
}

.provider-page-hero__stat-value--success {
  color: #059669;
}

.provider-page-hero__stat-value--muted {
  color: #64748b;
}
</style>
