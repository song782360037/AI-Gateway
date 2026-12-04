<template>
  <ConsoleLayout>
    <div class="console-view">
      <!-- Compact Page Toolbar -->
      <div class="page-toolbar">
        <div class="page-toolbar__summary">
          <p class="page-toolbar__desc">
            统一维护接入通道与模型映射规则，展开行即可查看或管理该通道的重定向规则。
          </p>
          <div class="inline-stats">
            <span>总数<strong>{{ providerPage.total }}</strong></span>
            <span class="stat-ok">已启用<strong>{{ enabledCount }}</strong></span>
            <span class="stat-muted">已禁用<strong>{{ disabledCount }}</strong></span>
          </div>
        </div>
        <div class="page-toolbar__actions">
          <el-button @click="globalHeadersDialogVisible = true">
            <el-icon style="margin-right: 4px"><Setting /></el-icon>全局请求头
          </el-button>
          <el-button @click="loadProviders">
            <el-icon style="margin-right: 4px"><RefreshRight /></el-icon>刷新
          </el-button>
          <el-button type="primary" @click="openCreateProvider">
            <el-icon style="margin-right: 4px"><Plus /></el-icon>新增提供商
          </el-button>
        </div>
      </div>

      <!-- Unified Sheet: Filter Strip + Table + Pager -->
      <div class="sheet">
        <div class="filter-strip">
          <div class="filter-strip__controls">
            <el-input
              v-model="providerQuery.providerCode"
              placeholder="搜索提供商名称..."
              clearable
              style="width: 210px"
              @keyup.enter="searchProviders"
              @clear="searchProviders"
            />
            <el-select
              v-model="providerQuery.providerType"
              placeholder="全部协议类型"
              clearable
              style="width: 170px"
              @change="searchProviders"
            >
              <el-option label="OpenAI Chat" value="OPENAI" />
              <el-option label="OpenAI Responses" value="OPENAI_RESPONSES" />
              <el-option label="Anthropic" value="ANTHROPIC" />
              <el-option label="Gemini" value="GEMINI" />
            </el-select>
            <div class="segmented" role="tablist" aria-label="按启用状态筛选">
              <button
                type="button"
                class="segmented__item"
                :class="{ 'is-active': enabledFilter === 'all' }"
                @click="setEnabledFilter('all')"
              >
                全部
              </button>
              <button
                type="button"
                class="segmented__item"
                :class="{ 'is-active': enabledFilter === 'true' }"
                @click="setEnabledFilter('true')"
              >
                已启用
              </button>
              <button
                type="button"
                class="segmented__item"
                :class="{ 'is-active': enabledFilter === 'false' }"
                @click="setEnabledFilter('false')"
              >
                已禁用
              </button>
            </div>
          </div>
          <div class="filter-strip__controls">
            <el-button type="primary" size="small" @click="searchProviders">查询</el-button>
            <el-button size="small" @click="resetProviderQuery">重置</el-button>
          </div>
        </div>

        <el-table
          ref="providerTableRef"
          v-loading="providerLoading"
          :data="providerPage.list"
          row-key="id"
          element-loading-text="正在加载..."
          @expand-change="handleExpandChange"
        >
          <el-table-column width="38" align="center" class-name="drag-handle-col">
            <template #default>
              <el-icon class="drag-handle"><Rank /></el-icon>
            </template>
          </el-table-column>

          <el-table-column type="expand" width="38">
            <template #default="{ row }">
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
            </template>
          </el-table-column>

          <el-table-column prop="providerCode" label="提供商" min-width="170" show-overflow-tooltip>
            <template #default="{ row }">
              <span class="cell-primary mono">{{ row.providerCode }}</span>
              <span v-if="row.baseUrl" class="cell-sub mono">{{ row.baseUrl }}</span>
            </template>
          </el-table-column>

          <el-table-column label="默认协议" min-width="138">
            <template #default="{ row }">
              <span class="proto-token">{{ providerLabel(row.providerType) }}</span>
            </template>
          </el-table-column>

          <el-table-column label="支持协议" min-width="210">
            <template #default="{ row }">
              <div
                v-if="row.supportedProtocols && row.supportedProtocols.length > 0"
                class="proto-list"
              >
                <span
                  v-for="protocol in row.supportedProtocols"
                  :key="protocol"
                  class="proto-token"
                >
                  {{ providerLabel(protocol) }}
                </span>
              </div>
              <span v-else class="status-badge status-badge--ok">全部协议</span>
            </template>
          </el-table-column>

          <el-table-column prop="priority" label="优先级" width="76" align="right">
            <template #default="{ row }">
              <span class="num">{{ row.priority }}</span>
            </template>
          </el-table-column>

          <el-table-column label="上游 Key" width="84" align="right">
            <template #default="{ row }">
              <!-- 无需 Key 的 Provider 不使用 Key，不以红色的 0 误导为"未配置" -->
              <el-tooltip v-if="row.authMode === 'NONE'" content="无需 API Key（请求不携带认证头）" placement="top">
                <span class="status-badge status-badge--muted" role="button" @click="openEditProvider(row)">
                  无Key
                </span>
              </el-tooltip>
              <el-tooltip v-else content="管理 API Key" placement="top">
                <span
                  class="status-badge num status-badge--link"
                  :class="(row.apiKeyCount ?? 0) > 0 ? 'status-badge--ok' : 'status-badge--err'"
                  role="button"
                  @click="openEditProvider(row)"
                >
                  {{ row.apiKeyCount ?? 0 }}
                </span>
              </el-tooltip>
            </template>
          </el-table-column>

          <el-table-column label="路由规则" width="88" align="right">
            <template #default="{ row }">
              <span v-if="redirectCountLoading" class="redirect-count-loading">...</span>
              <button
                v-else
                type="button"
                class="redirect-count-link num"
                :class="{ 'redirect-count-link--active': (redirectCountMap[row.id] ?? 0) > 0 }"
                @click="toggleRowExpand(row)"
              >
                {{ redirectDisplay(row.id) }}
              </button>
            </template>
          </el-table-column>

          <el-table-column label="状态" width="72" align="center">
            <template #default="{ row }">
              <el-switch
                :model-value="row.enabled"
                size="small"
                :loading="togglingIds.has(row.id)"
                @change="(val: boolean) => handleToggleSwitch(row, val)"
              />
            </template>
          </el-table-column>

          <el-table-column label="操作" fixed="right" width="140" align="right">
            <template #default="{ row }">
              <el-tooltip content="编辑" placement="top">
                <el-button
                  class="action-icon-btn"
                  aria-label="编辑提供商"
                  @click="openEditProvider(row)"
                >
                  <el-icon :size="16"><Edit /></el-icon>
                </el-button>
              </el-tooltip>
              <el-tooltip :content="testResultTooltip(row.id)" placement="top">
                <el-button
                  class="action-icon-btn"
                  :aria-label="testingIds.has(row.id) ? '测试中' : '测试连接'"
                  :type="testResultBtnType(row.id)"
                  :loading="testingIds.has(row.id)"
                  @click="handleTestConnection(row)"
                >
                  <el-icon :size="16"><Link /></el-icon>
                </el-button>
              </el-tooltip>
              <el-tooltip content="删除" placement="top">
                <el-button
                  class="action-icon-btn action-icon-btn--danger"
                  aria-label="删除提供商"
                  @click="removeProvider(row)"
                >
                  <el-icon :size="16"><Delete /></el-icon>
                </el-button>
              </el-tooltip>
            </template>
          </el-table-column>

          <template #empty>
            <div class="table-empty-state">
              <template v-if="providerLoadError">
                <strong>加载失败</strong>
                <p>请检查后端服务后重试</p>
                <div class="table-empty-state__actions">
                  <el-button type="primary" size="small" @click="loadProviders">重新加载</el-button>
                </div>
              </template>
              <template v-else>
                <strong>{{ hasActiveFilters ? '没有匹配的提供商' : '暂无提供商' }}</strong>
                <p>{{ hasActiveFilters ? '尝试重置筛选条件' : '点击“新增提供商”开始配置上游通道' }}</p>
                <div class="table-empty-state__actions">
                  <el-button v-if="hasActiveFilters" size="small" @click="resetProviderQuery">
                    重置筛选
                  </el-button>
                  <el-button type="primary" size="small" @click="openCreateProvider">
                    新增提供商
                  </el-button>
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
    </div>

    <ProviderFormDialog
      v-if="providerDialogVisible"
      :visible="providerDialogVisible"
      :model-value="currentProvider"
      @close="closeProviderDialog"
      @submit="submitProviderForm"
    />

    <ModelRedirectFormDialog
      v-if="redirectDialogVisible"
      :visible="redirectDialogVisible"
      :model-value="currentRedirect"
      :provider-code-locked="true"
      :locked-provider-code="lockedProviderCode"
      @close="closeRedirectDialog"
      @submit="submitRedirectForm"
    />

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
import { Delete, Edit, Link, Plus, Rank, RefreshRight, Setting } from '@element-plus/icons-vue'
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

const enabledCount = computed(() => providerPage.list.filter((p) => p.enabled).length)
const disabledCount = computed(() => providerPage.list.filter((p) => !p.enabled).length)

const globalHeadersDialogVisible = ref(false)

const hasActiveFilters = computed(() =>
  Boolean(
    providerQuery.providerCode || providerQuery.providerType || enabledFilter.value !== 'all',
  ),
)

function setEnabledFilter(val: 'all' | 'true' | 'false') {
  enabledFilter.value = val
  searchProviders()
}

async function loadProviders() {
  providerLoading.value = true
  providerLoadError.value = false

  try {
    const result = await fetchProviderPage({
      ...providerQuery,
      enabled: enabledFilter.value === 'all' ? undefined : enabledFilter.value === 'true',
    })
    Object.assign(providerPage, result)
    prefetchRedirectCounts().catch(() => {})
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

function onRoutesLoaded(providerId: number, count: number) {
  redirectCountMap.value[providerId] = count
}

async function prefetchRedirectCounts() {
  redirectCountLoading.value = true
  try {
    const allItems: ModelRedirectConfigRsp[] = []
    let page = 1
    while (true) {
      const result = await fetchModelRedirectPage({ page, pageSize: 100 })
      allItems.push(...result.list)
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
    // 非阻塞
  } finally {
    redirectCountLoading.value = false
  }
}

function redirectDisplay(providerId: number): string {
  const val = redirectCountMap.value[providerId]
  if (val === undefined) return '-'
  if (val === 0) return '透传'
  return `${val} 条`
}

function toggleRowExpand(row: ProviderConfigRsp) {
  const table = providerTableRef.value
  if (!table) return
  table.toggleRowExpansion(row, !expandedRows.value.has(row.id))
}

function refreshExpandRow(providerId: number) {
  expandRowRefs[providerId]?.refresh()
}

function refreshExpandRowByProviderCode(providerCode: string) {
  const provider = providerPage.list.find((p) => p.providerCode === providerCode)
  if (provider) refreshExpandRow(provider.id)
}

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
    // 请求层已统一处理
  }
}

async function removeProvider(row: ProviderConfigRsp) {
  // 物理删除：提供商及其 API Key 会被永久删除；默认级联删除该提供商下的路由规则与 Auto 路由候选
  const ruleCount = redirectCountMap.value[row.id]
  const rulesText =
    ruleCount === undefined
      ? '其下的路由规则'
      : `其下的 ${ruleCount} 条路由规则`
  const message =
    `将永久删除提供商「${row.providerCode}」及其全部 API Key` +
    (ruleCount === 0
      ? '，该操作不可恢复，是否继续？'
      : `，并一并删除${rulesText}与 Auto 路由候选。该操作不可恢复，是否继续？`)
  try {
    await ElMessageBox.confirm(message, '删除提供商', {
      type: 'warning',
      confirmButtonText: '永久删除',
      confirmButtonClass: 'el-button--danger',
    })
    await deleteProvider(row.id, true)
    ElMessage.success('提供商删除成功')
    await loadProviders()
    prefetchRedirectCounts().catch(() => {})
  } catch (error) {
    if (error === 'cancel' || error === 'close') return
  }
}

const togglingIds = reactive(new Set<number>())

async function handleToggleSwitch(item: ProviderConfigRsp, newVal: boolean) {
  const action = newVal ? '启用' : '禁用'
  if (!newVal) {
    try {
      await ElMessageBox.confirm(
        `确定要${action}提供商「${item.providerCode}」吗？`,
        `${action}提供商`,
        { type: 'warning' },
      )
    } catch {
      return
    }
  }

  togglingIds.add(item.id)
  try {
    await toggleProvider(item.id, item.versionNo)
    ElMessage.success(`提供商已${action}`)
    await loadProviders()
  } catch {
    // 请求层已处理
  } finally {
    togglingIds.delete(item.id)
  }
}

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
    setTimeout(() => {
      testResults.delete(item.id)
    }, 6000)
  } catch {
    // 请求层已处理
  } finally {
    testingIds.delete(item.id)
  }
}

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
    // 请求层已处理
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

const providerLabelMap: Record<string, string> = {
  OPENAI: 'OpenAI Chat',
  OPENAI_RESPONSES: 'OpenAI Responses',
  ANTHROPIC: 'Anthropic',
  GEMINI: 'Gemini',
}

function providerLabel(type: string): string {
  return providerLabelMap[type] ?? type
}

onMounted(loadProviders)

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
    animation: 180,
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

      // 基准取当前页最大优先级与行数的较大值：新增提供商默认 priority=0，
      // 全为 0 时若以第一行为基准会算出负数，被后端 @Min(0) 拒绝导致排序失效
      const maxPriority = Math.max(...list.map((item) => item.priority), list.length)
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
.action-icon-btn {
  padding: 5px;
  border: none;
  background: transparent;
  color: var(--ink-muted);
  transition: background-color var(--transition-fast), color var(--transition-fast);
}

.action-icon-btn:hover {
  color: var(--accent);
  background: var(--accent-tint);
}

.action-icon-btn--danger:hover {
  color: var(--status-err);
  background: var(--status-err-bg);
}

.redirect-count-loading {
  color: var(--ink-muted);
  font-size: 13px;
}

.redirect-count-link {
  cursor: pointer;
  border: none;
  background: transparent;
  color: var(--ink-muted);
  font-size: 13px;
  font-weight: 500;
  padding: 3px 8px;
  border-radius: 5px;
  transition: background-color var(--transition-fast), color var(--transition-fast);
}

.redirect-count-link:hover {
  background: var(--accent-tint);
  color: var(--accent);
}

.redirect-count-link--active {
  color: var(--accent);
  font-weight: 600;
}

.status-badge--link {
  cursor: pointer;
  transition: transform 0.15s ease;
}

.status-badge--link:hover {
  transform: scale(1.08);
}
</style>
