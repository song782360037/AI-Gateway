<template>
  <ConsoleLayout>
    <div class="console-view">
      <div class="page-toolbar">
        <div class="page-toolbar__summary">
          <p class="page-toolbar__desc">
            集中管理应用访问凭证、RPM 限流与 Token / 成本配额，新建密钥仅展示一次。
          </p>
          <div class="inline-stats">
            <span>总数<strong>{{ page.total }}</strong></span>
            <span class="stat-ok">本页启用<strong>{{ activeCount }}</strong></span>
          </div>
        </div>
        <div class="page-toolbar__actions">
          <el-button @click="loadData">刷新</el-button>
          <el-button type="primary" @click="openCreate">+ 新增 API Key</el-button>
        </div>
      </div>

      <div class="sheet">
        <div class="filter-strip">
          <div class="filter-strip__controls">
            <el-input
              v-model="query.name"
              placeholder="按名称搜索..."
              clearable
              style="width: 220px"
              @keyup.enter="search"
              @clear="search"
            />
            <div class="segmented" role="tablist" aria-label="按密钥状态筛选">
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
                :class="{ 'is-active': query.status === 'ACTIVE' }"
                @click="setStatusFilter('ACTIVE')"
              >
                启用
              </button>
              <button
                type="button"
                class="segmented__item"
                :class="{ 'is-active': query.status === 'DISABLED' }"
                @click="setStatusFilter('DISABLED')"
              >
                禁用
              </button>
            </div>
          </div>
          <div class="filter-strip__controls">
            <el-button type="primary" size="small" @click="search">查询</el-button>
            <el-button size="small" @click="resetQuery">重置</el-button>
          </div>
        </div>

        <el-table v-loading="loading" :data="page.list" element-loading-text="正在加载...">
          <el-table-column label="名称与前缀" min-width="190" show-overflow-tooltip>
            <template #default="{ row }">
              <span class="cell-primary">{{ row.name }}</span>
              <span class="cell-sub mono">{{ row.keyPrefix }}••••••••</span>
            </template>
          </el-table-column>

          <el-table-column label="状态" width="84">
            <template #default="{ row }">
              <span
                class="status-badge"
                :class="row.status === 'ACTIVE' ? 'status-badge--ok' : 'status-badge--muted'"
              >
                {{ row.status === 'ACTIVE' ? '启用' : '禁用' }}
              </span>
            </template>
          </el-table-column>

          <el-table-column label="RPM / 日限" width="128" align="right">
            <template #default="{ row }">
              <span class="num">{{ row.rpmLimit ? `${row.rpmLimit} RPM` : '默认 RPM' }}</span>
              <span class="cell-sub num">
                日限 {{ row.dailyLimit ? row.dailyLimit.toLocaleString() : '不限' }}
              </span>
            </template>
          </el-table-column>

          <el-table-column label="请求用量" width="124" align="right">
            <template #default="{ row }">
              <span class="num cell-primary">{{ (row.usedCount ?? 0).toLocaleString() }}</span>
              <span class="cell-sub num">
                / {{ row.totalLimit ? row.totalLimit.toLocaleString() : '不限' }}
              </span>
            </template>
          </el-table-column>

          <el-table-column label="Token 用量" min-width="165">
            <template #default="{ row }">
              <div class="quota-cell">
                <div class="num quota-text">
                  <strong>{{ formatCompact(row.usedTokenCount ?? 0) }}</strong>
                  <span class="quota-limit">
                    / {{ row.totalTokenLimit ? formatCompact(row.totalTokenLimit) : '不限' }}
                  </span>
                </div>
                <div v-if="row.totalTokenLimit" class="quota-bar">
                  <div
                    class="quota-bar__fill"
                    :class="quotaBarClass(row.usedTokenCount ?? 0, row.totalTokenLimit)"
                    :style="{ width: quotaPercent(row.usedTokenCount ?? 0, row.totalTokenLimit) + '%' }"
                  />
                </div>
                <span v-if="row.dailyTokenLimit" class="cell-sub num">
                  日限 {{ formatCompact(row.dailyTokenLimit) }}
                </span>
              </div>
            </template>
          </el-table-column>

          <el-table-column label="成本用量 (USD)" min-width="165">
            <template #default="{ row }">
              <div class="quota-cell">
                <div class="num quota-text">
                  <strong>${{ formatUsd(row.usedCost ?? 0) }}</strong>
                  <span class="quota-limit">
                    / {{ row.totalCostLimit != null ? '$' + formatUsd(row.totalCostLimit) : '不限' }}
                  </span>
                </div>
                <div v-if="row.totalCostLimit" class="quota-bar">
                  <div
                    class="quota-bar__fill"
                    :class="quotaBarClass(row.usedCost ?? 0, row.totalCostLimit, true)"
                    :style="{ width: quotaPercent(row.usedCost ?? 0, row.totalCostLimit) + '%' }"
                  />
                </div>
                <span v-if="row.dailyCostLimit != null" class="cell-sub num">
                  日限 ${{ formatUsd(row.dailyCostLimit) }}
                </span>
              </div>
            </template>
          </el-table-column>

          <el-table-column label="过期时间" min-width="148">
            <template #default="{ row }">
              <span class="mono" style="font-size: 12px; color: var(--ink-secondary)">
                {{ row.expireTime ?? '永不过期' }}
              </span>
            </template>
          </el-table-column>

          <el-table-column label="操作" fixed="right" width="120" align="right">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
              <el-button link type="danger" size="small" @click="removeItem(row.id)">删除</el-button>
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
                <strong>{{ hasActiveFilters ? '没有匹配的 API Key' : '暂无 API Key' }}</strong>
                <p>{{ hasActiveFilters ? '尝试重置筛选条件' : '请点击“新增 API Key”创建凭证' }}</p>
                <div class="table-empty-state__actions">
                  <el-button v-if="hasActiveFilters" size="small" @click="resetQuery">重置筛选</el-button>
                  <el-button type="primary" size="small" @click="openCreate">新增 API Key</el-button>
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
      </div>
    </div>

    <!-- Create / Edit Dialog -->
    <el-dialog
      v-model="dialogVisible"
      :title="isEdit ? '编辑 API Key' : '新增 API Key'"
      width="560px"
      class="admin-dialog"
      destroy-on-close
      @closed="resetForm"
    >
      <el-form ref="formRef" :model="form" :rules="formRules" label-position="top">
        <div class="form-grid">
          <el-form-item label="备注名称" prop="name">
            <el-input v-model="form.name" placeholder="如：生产环境推荐服务" maxlength="128" />
          </el-form-item>
          <el-form-item label="状态" prop="status">
            <el-select v-model="form.status" style="width: 100%">
              <el-option label="启用" value="ACTIVE" />
              <el-option label="禁用" value="DISABLED" />
            </el-select>
          </el-form-item>
        </div>

        <div class="form-grid">
          <el-form-item label="RPM 限流">
            <el-input-number
              v-model="form.rpmLimit"
              :min="1"
              :precision="0"
              placeholder="使用全局默认"
              style="width: 100%"
            />
          </el-form-item>
          <el-form-item label="小时限流">
            <el-input-number
              v-model="form.hourlyLimit"
              :min="1"
              :precision="0"
              placeholder="使用全局默认"
              style="width: 100%"
            />
          </el-form-item>
        </div>

        <div class="form-grid">
          <el-form-item label="每日请求限额">
            <el-input-number
              v-model="form.dailyLimit"
              :min="1"
              :precision="0"
              placeholder="不限"
              style="width: 100%"
            />
          </el-form-item>
          <el-form-item label="累计请求限额">
            <el-input-number
              v-model="form.totalLimit"
              :min="1"
              :precision="0"
              placeholder="不限"
              style="width: 100%"
            />
          </el-form-item>
        </div>

        <div class="form-grid">
          <el-form-item label="每日 Token 限额">
            <el-input-number
              v-model="form.dailyTokenLimit"
              :min="1"
              :precision="0"
              placeholder="不限"
              style="width: 100%"
            />
          </el-form-item>
          <el-form-item label="累计 Token 限额">
            <el-input-number
              v-model="form.totalTokenLimit"
              :min="1"
              :precision="0"
              placeholder="不限"
              style="width: 100%"
            />
          </el-form-item>
        </div>

        <div class="form-grid">
          <el-form-item label="每日成本限额 (USD)">
            <el-input-number
              v-model="form.dailyCostLimit"
              :min="0"
              :precision="4"
              :step="0.01"
              placeholder="不限"
              style="width: 100%"
            />
          </el-form-item>
          <el-form-item label="累计成本限额 (USD)">
            <el-input-number
              v-model="form.totalCostLimit"
              :min="0"
              :precision="4"
              :step="0.01"
              placeholder="不限"
              style="width: 100%"
            />
          </el-form-item>
        </div>

        <el-form-item label="过期时间">
          <el-date-picker
            v-model="form.expireTime"
            type="datetime"
            placeholder="留空表示永不过期"
            style="width: 100%"
            value-format="YYYY-MM-DDTHH:mm:ss"
          />
        </el-form-item>
      </el-form>

      <template #footer>
        <div class="dialog-footer">
          <el-button @click="dialogVisible = false">取消</el-button>
          <el-button type="primary" :loading="submitting" @click="handleSubmit">
            {{ isEdit ? '保存' : '创建并生成密钥' }}
          </el-button>
        </div>
      </template>
    </el-dialog>

    <!-- One-time Key Reveal Dialog -->
    <el-dialog
      v-model="keyRevealVisible"
      title="API Key 创建成功"
      width="500px"
      class="admin-dialog"
      :close-on-click-modal="false"
    >
      <div class="key-reveal-warn">
        完整密钥仅在当前窗口显示一次，关闭后无法再次查看，请立即复制并安全保存。
      </div>
      <div class="key-reveal-box">
        <code class="key-reveal-value">{{ revealedKey }}</code>
        <el-button type="primary" size="small" @click="copyKey">复制密钥</el-button>
      </div>
      <template #footer>
        <el-button type="primary" @click="keyRevealVisible = false">我已妥善保存</el-button>
      </template>
    </el-dialog>
  </ConsoleLayout>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import type { FormInstance, FormRules } from 'element-plus'
import ConsoleLayout from '../../layout/ConsoleLayout.vue'
import { addApiKey, deleteApiKey, fetchApiKeyPage, updateApiKey } from '../../api/api-key-config'
import type { PageResult } from '../../types/common'
import type {
  ApiKeyConfigAddReq,
  ApiKeyConfigQueryReq,
  ApiKeyConfigRsp,
  ApiKeyConfigUpdateReq,
} from '../../types/api-key-config'

const query = reactive<ApiKeyConfigQueryReq>({ name: '', status: undefined, page: 1, pageSize: 20 })
const page = reactive<PageResult<ApiKeyConfigRsp>>({ list: [], total: 0, page: 1, pageSize: 20 })
const loading = ref(false)
const loadError = ref(false)

const dialogVisible = ref(false)
const isEdit = ref(false)
const editingId = ref<number>(0)
const editingVersion = ref<number>(0)
const submitting = ref(false)
const formRef = ref<FormInstance>()

const form = reactive({
  name: '',
  status: 'ACTIVE' as string,
  dailyLimit: undefined as number | undefined,
  rpmLimit: undefined as number | undefined,
  hourlyLimit: undefined as number | undefined,
  totalLimit: undefined as number | undefined,
  totalTokenLimit: undefined as number | undefined,
  dailyTokenLimit: undefined as number | undefined,
  totalCostLimit: undefined as number | undefined,
  dailyCostLimit: undefined as number | undefined,
  expireTime: undefined as string | undefined,
})

const formRules: FormRules = {
  name: [{ required: true, message: '请输入名称', trigger: 'blur' }],
  status: [{ required: true, message: '请选择状态', trigger: 'change' }],
}

const keyRevealVisible = ref(false)
const revealedKey = ref('')

const hasActiveFilters = computed(() => Boolean(query.name || query.status))
const activeCount = computed(() => page.list.filter((k) => k.status === 'ACTIVE').length)

function formatCompact(n: number): string {
  if (n >= 1_000_000) return (n / 1_000_000).toFixed(1) + 'M'
  if (n >= 1_000) return (n / 1_000).toFixed(1) + 'K'
  return n.toLocaleString()
}

function formatUsd(n: number): string {
  return n.toLocaleString(undefined, { maximumFractionDigits: 4 })
}

function quotaPercent(used: number, limit: number): number {
  if (!limit || limit <= 0) return 0
  return Math.min(100, Math.round((used / limit) * 100))
}

function quotaBarClass(used: number, limit: number, greenDefault = false): string {
  const pct = quotaPercent(used, limit)
  if (pct >= 90) return 'quota-bar__fill--err'
  if (pct >= 75) return 'quota-bar__fill--warn'
  return greenDefault ? 'quota-bar__fill--ok' : ''
}

function setStatusFilter(st: string | undefined) {
  query.status = st
  search()
}

async function loadData() {
  loading.value = true
  loadError.value = false
  try {
    const result = await fetchApiKeyPage(query)
    Object.assign(page, result)
  } catch {
    loadError.value = true
    Object.assign(page, { list: [], total: 0, page: query.page, pageSize: query.pageSize })
  } finally {
    loading.value = false
  }
}

async function search() {
  query.page = 1
  await loadData()
}

async function resetQuery() {
  query.name = ''
  query.status = undefined
  query.page = 1
  await loadData()
}

function openCreate() {
  isEdit.value = false
  dialogVisible.value = true
}

function openEdit(row: ApiKeyConfigRsp) {
  isEdit.value = true
  editingId.value = row.id
  editingVersion.value = row.versionNo
  form.name = row.name
  form.status = row.status
  form.dailyLimit = row.dailyLimit ?? undefined
  form.rpmLimit = row.rpmLimit ?? undefined
  form.hourlyLimit = row.hourlyLimit ?? undefined
  form.totalLimit = row.totalLimit ?? undefined
  form.totalTokenLimit = row.totalTokenLimit ?? undefined
  form.dailyTokenLimit = row.dailyTokenLimit ?? undefined
  form.totalCostLimit = row.totalCostLimit ?? undefined
  form.dailyCostLimit = row.dailyCostLimit ?? undefined
  form.expireTime = row.expireTime ?? undefined
  dialogVisible.value = true
}

function resetForm() {
  form.name = ''
  form.status = 'ACTIVE'
  form.dailyLimit = undefined
  form.rpmLimit = undefined
  form.hourlyLimit = undefined
  form.totalLimit = undefined
  form.totalTokenLimit = undefined
  form.dailyTokenLimit = undefined
  form.totalCostLimit = undefined
  form.dailyCostLimit = undefined
  form.expireTime = undefined
  formRef.value?.resetFields()
}

async function handleSubmit() {
  if (!formRef.value) return
  await formRef.value.validate(async (valid) => {
    if (!valid) return
    submitting.value = true
    try {
      if (isEdit.value) {
        const payload: ApiKeyConfigUpdateReq = {
          id: editingId.value,
          versionNo: editingVersion.value,
          name: form.name,
          status: form.status,
          dailyLimit: form.dailyLimit ?? null,
          rpmLimit: form.rpmLimit ?? null,
          hourlyLimit: form.hourlyLimit ?? null,
          totalLimit: form.totalLimit ?? null,
          totalTokenLimit: form.totalTokenLimit ?? null,
          dailyTokenLimit: form.dailyTokenLimit ?? null,
          totalCostLimit: form.totalCostLimit ?? null,
          dailyCostLimit: form.dailyCostLimit ?? null,
          expireTime: form.expireTime ?? null,
        }
        await updateApiKey(payload)
        ElMessage.success('API Key 更新成功')
      } else {
        const payload: ApiKeyConfigAddReq = {
          name: form.name,
          status: form.status,
          dailyLimit: form.dailyLimit ?? null,
          rpmLimit: form.rpmLimit ?? null,
          hourlyLimit: form.hourlyLimit ?? null,
          totalLimit: form.totalLimit ?? null,
          totalTokenLimit: form.totalTokenLimit ?? null,
          dailyTokenLimit: form.dailyTokenLimit ?? null,
          totalCostLimit: form.totalCostLimit ?? null,
          dailyCostLimit: form.dailyCostLimit ?? null,
          expireTime: form.expireTime ?? null,
        }
        const created = await addApiKey(payload)
        ElMessage.success('API Key 创建成功')
        if (created?.apiKey) {
          revealedKey.value = created.apiKey
          keyRevealVisible.value = true
        }
      }
      dialogVisible.value = false
      await loadData()
    } catch {
      // 错误已由拦截器处理
    } finally {
      submitting.value = false
    }
  })
}

async function removeItem(id: number) {
  try {
    await ElMessageBox.confirm('删除后将不可恢复，是否继续？', '删除 API Key', { type: 'warning' })
    await deleteApiKey(id)
    ElMessage.success('API Key 删除成功')
    await loadData()
  } catch (error) {
    if (error === 'cancel' || error === 'close') return
  }
}

async function copyKey() {
  try {
    await navigator.clipboard.writeText(revealedKey.value)
    ElMessage.success('已复制到剪贴板')
  } catch {
    const textarea = document.createElement('textarea')
    textarea.value = revealedKey.value
    document.body.appendChild(textarea)
    textarea.select()
    document.execCommand('copy')
    document.body.removeChild(textarea)
    ElMessage.success('已复制到剪贴板')
  }
}

onMounted(loadData)
</script>

<style scoped>
.quota-cell {
  min-width: 132px;
}

.quota-text {
  font-size: 12.5px;
  color: var(--ink-primary);
}

.quota-limit {
  color: var(--ink-muted);
}

.key-reveal-warn {
  margin-bottom: 14px;
  padding: 12px 15px;
  border-radius: var(--radius-sm);
  background: var(--status-warn-bg);
  border-left: 3px solid var(--status-warn);
  font-size: 13px;
  color: var(--ink-primary);
  line-height: 1.55;
}

.key-reveal-box {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 12px 14px;
  background: var(--bg-subtle);
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-subtle);
}

.key-reveal-value {
  flex: 1;
  font-family: var(--font-mono);
  font-size: 13px;
  color: var(--ink-primary);
  word-break: break-all;
  font-weight: 600;
}
</style>
