<template>
  <div class="expand-table-wrapper">
    <div class="expand-panel">
      <div class="expand-panel__head">
        <div class="expand-panel__title-wrap">
          <span class="expand-panel__title">模型路由规则</span>
          <span class="expand-panel__provider">{{ providerCode }}</span>
          <span v-if="!loading" class="expand-table-header__count">· {{ routes.length }} 条</span>
        </div>
        <div class="expand-panel__actions">
          <el-button size="small" :loading="syncing" @click="handleSyncExact">
            <el-icon style="margin-right: 4px"><MagicStick /></el-icon>一键精确配置
          </el-button>
          <el-button size="small" @click="emit('addRedirect', providerCode)">
            <el-icon style="margin-right: 4px"><Plus /></el-icon>添加路由规则
          </el-button>
        </div>
      </div>

      <div class="expand-panel__body">
        <el-table
          v-loading="loading"
          :data="routes"
          size="small"
          max-height="420"
          element-loading-text="加载中..."
        >
          <el-table-column prop="aliasName" label="对外模型别名" min-width="150">
            <template #default="{ row }">
              <span class="cell-primary mono">{{ row.aliasName }}</span>
            </template>
          </el-table-column>
          <el-table-column label="匹配类型" width="100">
            <template #default="{ row }">
              <span class="status-badge" :class="matchTypeBadgeClass(row.matchType)">
                {{ matchTypeLabel(row.matchType) }}
              </span>
            </template>
          </el-table-column>
          <el-table-column prop="targetModel" label="上游实际模型" min-width="200">
            <template #default="{ row }">
              <span class="mono">{{ row.targetModel }}</span>
            </template>
          </el-table-column>
          <el-table-column label="启用" width="76" align="center">
            <template #default="{ row }">
              <el-switch
                :model-value="row.enabled"
                size="small"
                :loading="togglingIds.has(row.id)"
                @change="(val: boolean) => handleToggleSwitch(row, val)"
              />
            </template>
          </el-table-column>
          <el-table-column label="操作" fixed="right" width="90" align="right">
            <template #default="{ row }">
              <el-tooltip content="编辑" placement="top">
                <el-button
                  class="action-icon-btn"
                  aria-label="编辑路由规则"
                  @click="emit('editRedirect', row)"
                >
                  <el-icon :size="15"><Edit /></el-icon>
                </el-button>
              </el-tooltip>
              <el-tooltip content="删除" placement="top">
                <el-button
                  class="action-icon-btn action-icon-btn--danger"
                  aria-label="删除路由规则"
                  @click="emit('deleteRedirect', row)"
                >
                  <el-icon :size="15"><Delete /></el-icon>
                </el-button>
              </el-tooltip>
            </template>
          </el-table-column>

          <template #empty>
            <div class="table-empty-state expand-empty-state">
              <strong>暂无路由规则</strong>
              <p>点击右上角“添加路由规则”为该提供商配置模型映射</p>
            </div>
          </template>
        </el-table>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Delete, Edit, MagicStick, Plus } from '@element-plus/icons-vue'
import { fetchModelRedirectsByProvider, syncExactRoutes } from '../../api/model-redirect-config'
import type { MatchType, ModelRedirectConfigRsp } from '../../types/model'

const props = defineProps<{
  providerCode: string
  providerType: string
}>()

const emit = defineEmits<{
  addRedirect: [providerCode: string]
  editRedirect: [item: ModelRedirectConfigRsp]
  toggleRedirect: [item: ModelRedirectConfigRsp]
  deleteRedirect: [item: ModelRedirectConfigRsp]
  routesLoaded: [count: number]
}>()

const routes = ref<ModelRedirectConfigRsp[]>([])
const loading = ref(false)
const togglingIds = reactive(new Set<number>())

function matchTypeLabel(matchType?: MatchType): string {
  switch (matchType) {
    case 'GLOB':
      return '通配符'
    case 'REGEX':
      return '正则'
    default:
      return '精确'
  }
}

function matchTypeBadgeClass(matchType?: MatchType): string {
  switch (matchType) {
    case 'GLOB':
      return 'status-badge--warn'
    case 'REGEX':
      return 'status-badge--err'
    default:
      return 'status-badge--info'
  }
}

function handleToggleSwitch(item: ModelRedirectConfigRsp, _newVal: boolean) {
  togglingIds.add(item.id)
  emit('toggleRedirect', item)
}

async function loadRoutes(): Promise<void> {
  loading.value = true
  try {
    const result = await fetchModelRedirectsByProvider(props.providerCode)
    routes.value = result.list
    emit('routesLoaded', result.list.length)
  } catch {
    routes.value = []
    emit('routesLoaded', 0)
  } finally {
    loading.value = false
  }
}

function refresh() {
  return loadRoutes()
}

const syncing = ref(false)

/** 拉取上游全部模型，为每个模型创建「别名 = 模型名」的精确规则，已存在的跳过 */
async function handleSyncExact() {
  try {
    await ElMessageBox.confirm(
      `将从上游获取「${props.providerCode}」的全部模型，并为每个模型创建精确匹配规则（别名 = 模型名），已存在的规则会跳过。是否继续？`,
      '一键精确配置',
      { type: 'info', confirmButtonText: '开始同步' },
    )
  } catch {
    return
  }

  syncing.value = true
  try {
    const result = await syncExactRoutes(props.providerCode)
    ElMessage.success(
      `同步完成：新增 ${result.created} 条，跳过 ${result.skipped} 条`,
    )
    await loadRoutes()
  } catch {
    // 请求层已统一提示
  } finally {
    syncing.value = false
  }
}

watch(
  () => props.providerCode,
  () => {
    loadRoutes()
  },
  { immediate: true },
)

defineExpose({ refresh })
</script>

<style scoped>
.expand-panel__actions {
  display: flex;
  gap: 8px;
  flex-shrink: 0;
}

.action-icon-btn {
  padding: 4px;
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
</style>
