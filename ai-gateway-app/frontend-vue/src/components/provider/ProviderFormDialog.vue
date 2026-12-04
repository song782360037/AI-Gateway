<template>
  <el-dialog
    :model-value="visible"
    :title="isEdit ? '编辑提供商' : '新增提供商'"
    width="860px"
    class="admin-dialog"
    modal-class="admin-dialog-overlay"
    @close="emit('close')"
  >
    <div class="dialog-intro">
      <p class="eyebrow">提供商配置</p>
      <p>维护提供商的基础连接信息、认证方式和运行时调度配置。API Key 在下方「API Key 管理」中直接填写，随本表单一起保存。</p>
    </div>

    <el-form ref="formRef" :model="form" :rules="rules" label-position="top">
      <!-- 基础信息 -->
      <section class="dialog-section">
        <div class="dialog-section__head">
          <h4>基础信息</h4>
          <p>定义提供商的唯一标识、类型、接口地址和认证方式。</p>
        </div>
        <div class="form-grid">
          <el-form-item label="提供商唯一标识" prop="providerCode">
            <el-input v-model="form.providerCode" placeholder="如 openai-main" />
          </el-form-item>
          <el-form-item label="提供商类型" prop="providerType">
            <el-select
              v-model="form.providerType"
              placeholder="请选择提供商类型"
              style="width: 100%"
            >
              <el-option
                v-for="item in providerTypeOptions"
                :key="item.value"
                :label="item.label"
                :value="item.value"
              />
            </el-select>
          </el-form-item>
          <el-form-item label="接口地址" prop="baseUrl" style="grid-column: 1 / -1">
            <el-input v-model="form.baseUrl" placeholder="https://api.openai.com" />
          </el-form-item>
          <el-form-item label="认证方式" prop="authMode" style="grid-column: 1 / -1">
            <el-radio-group v-model="form.authMode">
              <el-radio-button value="API_KEY">API Key</el-radio-button>
              <el-radio-button value="NONE">无需 Key</el-radio-button>
            </el-radio-group>
            <div class="form-item-hint">
              <template v-if="isNoAuth">
                该提供商无需 Key 即可调用（如本地 Ollama、内网自建服务），请求不会携带认证头，已配置的 Key
                不参与调用。
              </template>
              <template v-else>需要至少一个启用的 API Key，否则该提供商不参与路由。</template>
            </div>
          </el-form-item>
        </div>
      </section>

      <!-- API Key 管理：新增/编辑均内联维护，随表单一起保存 -->
      <section v-if="!isNoAuth" class="dialog-section">
        <div class="dialog-section__head">
          <div class="key-section__head">
            <div>
              <h4>
                API Key 管理
                <span v-if="!apiKeyLoading" class="key-section__count">{{ keyRows.length }}</span>
              </h4>
              <p>在此直接添加或调整 Key，点击「保存」后统一生效；至少保留一个启用的 Key。</p>
            </div>
            <el-button
              type="primary"
              size="small"
              :icon="Plus"
              :disabled="apiKeysLoadFailed"
              @click="addKeyRow"
            >
              添加 Key
            </el-button>
          </div>
        </div>
        <el-table
          v-loading="apiKeyLoading"
          :data="keyRows"
          row-key="localId"
          size="small"
          style="width: 100%"
          :empty-text="apiKeysLoadFailed ? 'API Key 列表加载失败，请关闭后重试' : '暂无 API Key，请点击「添加 Key」'"
        >
          <el-table-column label="API Key" min-width="210">
            <template #default="{ row }">
              <el-input
                v-if="row.id === undefined"
                v-model="row.apiKey"
                type="password"
                show-password
                placeholder="输入 API Key 明文"
              />
              <span v-else class="mono">{{ row.apiKeyMasked }}</span>
            </template>
          </el-table-column>
          <el-table-column label="备注" min-width="150">
            <template #default="{ row }">
              <el-input v-model="row.remark" placeholder="如：生产主 Key" />
            </template>
          </el-table-column>
          <el-table-column label="权重" width="110">
            <template #default="{ row }">
              <el-input-number
                v-model="row.weight"
                :min="1"
                :step="10"
                :controls="false"
                size="small"
                style="width: 100%"
              />
            </template>
          </el-table-column>
          <el-table-column label="排序" width="96">
            <template #default="{ row }">
              <el-input-number
                v-model="row.sortOrder"
                :min="0"
                :step="1"
                :controls="false"
                size="small"
                style="width: 100%"
              />
            </template>
          </el-table-column>
          <el-table-column label="启用" width="60" align="center">
            <template #default="{ row }">
              <el-switch v-model="row.enabled" size="small" />
            </template>
          </el-table-column>
          <el-table-column label="操作" width="52" align="center">
            <template #default="{ row }">
              <el-tooltip content="移除此 Key">
                <el-button link type="danger" :icon="Delete" @click="removeKeyRow(row)" />
              </el-tooltip>
            </template>
          </el-table-column>
        </el-table>
      </section>
      <!-- 调度配置 -->
      <section class="dialog-section">
        <div class="dialog-section__head">
          <h4>调度配置</h4>
          <p>配置请求超时和优先级，决定实际调用行为；使用 API Key 时还可配置 Key 选择策略。</p>
        </div>
        <div class="form-grid">
          <el-form-item v-if="!isNoAuth" label="Key 选择策略" prop="keySelectionStrategy">
            <el-select v-model="form.keySelectionStrategy" style="width: 100%">
              <el-option
                v-for="item in keySelectionStrategyOptions"
                :key="item.value"
                :label="item.label"
                :value="item.value"
              />
            </el-select>
          </el-form-item>
          <el-form-item label="超时（秒）" prop="timeoutSeconds">
            <el-input-number
              v-model="form.timeoutSeconds"
              :min="1"
              :step="10"
              style="width: 100%"
            />
          </el-form-item>
          <el-form-item label="优先级" prop="priority">
            <el-input-number v-model="form.priority" :step="1" style="width: 100%" />
          </el-form-item>
          <el-form-item label="启用状态">
            <el-switch v-model="form.enabled" inline-prompt active-text="开" inactive-text="关" />
          </el-form-item>
        </div>
      </section>

      <!-- 支持协议 -->
      <section class="dialog-section">
        <div class="dialog-section__head">
          <h4>支持协议</h4>
          <p>选择该提供商支持的下游请求协议。不勾选表示支持所有协议。</p>
        </div>
        <div class="protocol-card-grid">
          <div
            v-for="item in protocolOptions"
            :key="item.value"
            class="protocol-card"
            :class="{ 'protocol-card--active': form.supportedProtocols.includes(item.value) }"
            tabindex="0"
            role="checkbox"
            :aria-checked="form.supportedProtocols.includes(item.value)"
            @click="toggleProtocol(item.value)"
            @keyup.enter="toggleProtocol(item.value)"
            @keyup.space.prevent="toggleProtocol(item.value)"
          >
            <div class="protocol-card__check">
              <div
                class="protocol-checkbox"
                :class="{ 'protocol-checkbox--checked': form.supportedProtocols.includes(item.value) }"
              >
                <el-icon v-if="form.supportedProtocols.includes(item.value)" :size="12">
                  <Check />
                </el-icon>
              </div>
            </div>
            <div class="protocol-card__body">
              <span class="protocol-card__label">{{ item.label }}</span>
              <span class="protocol-card__desc">{{ item.desc }}</span>
            </div>
          </div>
        </div>
      </section>

      <!-- 自定义请求头 -->
      <section class="dialog-section">
        <div class="dialog-section__head">
          <h4>自定义请求头</h4>
          <p>
            针对此提供商单独设置请求头，会覆盖全局同名头。
            不允许设置认证相关头（Authorization、x-api-key、x-goog-api-key、anthropic-version）。
          </p>
        </div>
        <div v-if="form.customHeadersList.length === 0" class="custom-header-empty">
          <el-icon :size="32" color="var(--el-text-color-placeholder)">
            <Link />
          </el-icon>
          <p>暂无自定义请求头，点击下方按钮添加</p>
        </div>
        <div
          v-for="(item, index) in form.customHeadersList"
          :key="index"
          class="custom-header-row"
        >
          <div class="custom-header-card">
            <el-input
              v-model="item.key"
              placeholder="Header 名称"
              class="custom-header-input"
              @change="validateHeaderKey(index)"
            />
            <span class="custom-header-divider">:</span>
            <el-input
              v-model="item.value"
              placeholder="Header 值"
              class="custom-header-input"
              @blur="validateHeaderKey(index)"
            />
            <el-tooltip content="删除此行">
              <el-button type="danger" link :icon="Delete" @click="removeHeader(index)" />
            </el-tooltip>
          </div>
        </div>
        <el-button type="primary" plain size="small" :icon="Plus" @click="addHeader">
          添加请求头
        </el-button>
      </section>

      <!-- Thinking 兼容模式 -->
      <section class="dialog-section">
        <div class="dialog-section__head">
          <h4>Thinking 兼容模式</h4>
          <p>
            控制发送给上游的 thinking 参数格式。第三方 API（如 MiMo）不支持扩展字段，需选择「简化模式」避免 400 错误。
          </p>
        </div>
        <div class="thinking-card-grid">
          <div
            v-for="item in thinkingCompatOptions"
            :key="item.value"
            class="thinking-card"
            :class="{ 'thinking-card--active': form.thinkingCompatMode === item.value }"
            tabindex="0"
            role="radio"
            :aria-checked="form.thinkingCompatMode === item.value"
            @click="form.thinkingCompatMode = item.value"
            @keyup.enter="form.thinkingCompatMode = item.value"
            @keyup.space.prevent="form.thinkingCompatMode = item.value"
          >
            <div class="thinking-card__check">
              <div class="thinking-check-circle">
                <div v-if="form.thinkingCompatMode === item.value" class="thinking-check-dot" />
              </div>
            </div>
            <div class="thinking-card__body">
              <strong>{{ item.label.split(' — ')[0] }}</strong>
              <p>{{ item.label.split(' — ')[1] }}</p>
            </div>
          </div>
        </div>
      </section>

    </el-form>

    <template #footer>
      <div class="dialog-footer">
        <el-button @click="emit('close')">取消</el-button>
        <el-button type="warning" plain @click="resetForm">重置</el-button>
        <el-button type="primary" @click="submit">保存</el-button>
      </div>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import type { FormInstance, FormRules } from 'element-plus'
import { ElMessage } from 'element-plus'
import { Plus, Delete, Check, Link } from '@element-plus/icons-vue'
import type {
  ProviderConfigAddReq,
  ProviderConfigRsp,
  ProviderConfigUpdateReq,
  ThinkingCompatMode,
  KeySelectionStrategy,
  ProviderAuthMode,
  ProviderApiKeyRsp,
  ProviderApiKeyAddReq,
  ProviderApiKeyItemReq,
} from '../../types/provider'
import { PROTECTED_HEADERS, VALID_HEADER_NAME_REGEX, hasCrlf } from '../../constants/customHeaders'
import { fetchApiKeys } from '../../api/provider-api-key'

/** 自定义请求头列表项 */
interface HeaderItem {
  key: string
  value: string
}

interface ProviderFormModel {
  id?: number
  versionNo?: number
  providerCode: string
  providerType: string
  enabled: boolean
  baseUrl: string
  keySelectionStrategy: KeySelectionStrategy
  authMode: ProviderAuthMode
  timeoutSeconds: number
  priority: number
  supportedProtocols: string[]
  customHeadersList: HeaderItem[]
  thinkingCompatMode: ThinkingCompatMode
}

const providerTypeOptions = [
  { value: 'OPENAI', label: 'OpenAI Chat Completions' },
  { value: 'OPENAI_RESPONSES', label: 'OpenAI Responses API' },
  { value: 'ANTHROPIC', label: 'Anthropic (Claude)' },
  { value: 'GEMINI', label: 'Google Gemini' },
] as const

/** 下游协议选项 */
const protocolOptions = [
  { value: 'OPENAI_CHAT', label: 'OpenAI Chat', desc: '/v1/chat/completions' },
  { value: 'OPENAI_RESPONSES', label: 'OpenAI Responses', desc: '/v1/responses' },
  { value: 'ANTHROPIC', label: 'Anthropic', desc: '/v1/messages' },
  { value: 'GEMINI', label: 'Gemini', desc: '/v1beta/models/:generateContent' },
  { value: 'OPENAI_EMBEDDING', label: 'OpenAI Embedding', desc: '/v1/embeddings' },
  { value: 'RERANK', label: 'Rerank', desc: '/v1/rerank' },
] as const

/** thinking 兼容模式选项 */
const thinkingCompatOptions = [
  { value: 'full', label: '完整模式 — 输出 budget_tokens、summary 等官方字段（适用于 Claude、DeepSeek）' },
  { value: 'simplified', label: '简化模式 — 仅输出 type 字段（适用于 MiMo 等第三方兼容 API）' },
] as const

/** Key 选择策略选项 */
const keySelectionStrategyOptions = [
  { value: 'ROUND_ROBIN', label: '轮询 — 依次选择' },
  { value: 'RANDOM', label: '加权随机 — 按权重随机选择' },
  { value: 'FALLBACK', label: '降级 — 按排序号优先，失败后切换下一个' },
] as const

const props = defineProps<{
  visible: boolean
  modelValue?: ProviderConfigRsp | null
}>()

const emit = defineEmits<{
  close: []
  submit: [payload: ProviderConfigAddReq | ProviderConfigUpdateReq]
}>()

const formRef = ref<FormInstance>()
const form = reactive<ProviderFormModel>(createEmptyForm())
const initialSnapshot = ref<ProviderFormModel>(createEmptyForm())
const isEdit = ref(false)
/** 当前表单是否为「无需 Key」认证方式 */
const isNoAuth = computed(() => form.authMode === 'NONE')

const rules: FormRules<ProviderFormModel> = {
  providerCode: [{ required: true, message: '请输入提供商唯一标识', trigger: 'blur' }],
  providerType: [{ required: true, message: '请选择提供商类型', trigger: 'change' }],
  baseUrl: [{ required: true, message: '请输入接口地址', trigger: 'blur' }],
  thinkingCompatMode: [{ required: true, message: '请选择 Thinking 兼容模式', trigger: 'change' }],
}

function syncFormState(value?: ProviderConfigRsp | null) {
  isEdit.value = !!value
  const nextForm = buildFormState(value)

  // 保留一份初始快照，编辑态点击"重置"时可以回到原始值
  initialSnapshot.value = nextForm
  Object.assign(form, nextForm)

  // 编辑模式加载已有 Key；新增模式 Key 行为空，由用户内联添加
  if (value?.providerCode) {
    loadApiKeys(value.providerCode)
  } else {
    keyRows.value = []
    initialKeyRows.value = []
  }
}

onMounted(() => syncFormState(props.modelValue))

watch(() => props.modelValue, syncFormState)

function buildFormState(value?: ProviderConfigRsp | null): ProviderFormModel {
  if (!value) return createEmptyForm()

  return {
    id: value.id,
    versionNo: value.versionNo,
    providerCode: value.providerCode,
    providerType: value.providerType,
    enabled: value.enabled,
    baseUrl: value.baseUrl,
    keySelectionStrategy: (value.keySelectionStrategy as KeySelectionStrategy) || 'ROUND_ROBIN',
    // 存量数据没有 authMode，按需要 Key 处理
    authMode: value.authMode === 'NONE' ? 'NONE' : 'API_KEY',
    timeoutSeconds: value.timeoutSeconds,
    priority: value.priority,
    supportedProtocols: value.supportedProtocols ?? [],
    customHeadersList: mapToHeadersList(value.customHeaders),
    thinkingCompatMode: value.thinkingCompatMode || 'full',
  }
}

function createEmptyForm(): ProviderFormModel {
  return {
    providerCode: '',
    providerType: 'OPENAI',
    enabled: true,
    baseUrl: '',
    keySelectionStrategy: 'ROUND_ROBIN',
    authMode: 'API_KEY',
    timeoutSeconds: 60,
    priority: 0,
    supportedProtocols: [],
    customHeadersList: [],
    thinkingCompatMode: 'full',
  }
}

/** 将 Map 形式的 customHeaders 转换为列表形式 */
function mapToHeadersList(headers?: Record<string, string>): HeaderItem[] {
  if (!headers) return []
  return Object.entries(headers).map(([key, value]) => ({ key, value }))
}

/** 将列表形式转换回 Map，空列表返回空对象以区分"未传"和"清空" */
function headersListToMap(list: HeaderItem[]): Record<string, string> {
  const result: Record<string, string> = {}
  for (const item of list) {
    if (item.key.trim()) {
      result[item.key.trim()] = item.value
    }
  }
  return result
}

/** 切换支持协议的选中状态 */
function toggleProtocol(value: string) {
  const idx = form.supportedProtocols.indexOf(value)
  if (idx > -1) {
    form.supportedProtocols.splice(idx, 1)
  } else {
    form.supportedProtocols.push(value)
  }
}

/** 校验请求头键名合法性及值中是否包含换行符 */
function validateHeaderKey(index: number) {
  const item = form.customHeadersList[index]
  if (!item) return

  // 校验值中不包含换行符（独立于 key 校验，blur 时也能触发）
  if (item.value && hasCrlf(item.value)) {
    ElMessage.warning('请求头值不允许包含换行符')
    item.value = ''
  }

  if (!item.key) return
  const trimmed = item.key.trim()
  if (!trimmed) return
  if (!VALID_HEADER_NAME_REGEX.test(trimmed)) {
    ElMessage.warning(`请求头名称包含非法字符: ${item.key}，请修改`)
    return
  }
  if (PROTECTED_HEADERS.has(trimmed.toLowerCase())) {
    ElMessage.warning(`不允许设置认证相关头: ${trimmed}，请修改`)
  }
}

function addHeader() {
  form.customHeadersList.push({ key: '', value: '' })
}

function removeHeader(index: number) {
  form.customHeadersList.splice(index, 1)
}

function resetForm() {
  Object.assign(form, initialSnapshot.value)
  resetKeyRows()
  formRef.value?.clearValidate()
}

async function submit() {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return

  // 校验自定义头中无受保护头和非法字符
  for (const item of form.customHeadersList) {
    if (!item.key) continue
    const trimmed = item.key.trim()
    if (!trimmed) continue
    if (!VALID_HEADER_NAME_REGEX.test(trimmed)) {
      ElMessage.error(`请求头名称包含非法字符: ${trimmed}`)
      return
    }
    if (PROTECTED_HEADERS.has(trimmed.toLowerCase())) {
      ElMessage.error(`不允许设置认证相关头: ${trimmed}`)
      return
    }
    // 校验值中不包含换行符，防止 HTTP 头注入
    if (item.value && hasCrlf(item.value)) {
      ElMessage.error(`请求头值不允许包含换行符: ${trimmed}`)
      return
    }
  }

  const basePayload = {
    providerCode: form.providerCode,
    providerType: form.providerType,
    enabled: form.enabled,
    baseUrl: form.baseUrl,
    keySelectionStrategy: form.keySelectionStrategy,
    authMode: form.authMode,
    customHeaders: headersListToMap(form.customHeadersList),
    thinkingCompatMode: form.thinkingCompatMode,
    timeoutSeconds: form.timeoutSeconds,
    priority: form.priority,
    supportedProtocols: form.supportedProtocols,
  }

  // 无需 Key 的提供商不提交 Key 列表（已配置的 Key 保留、不参与调用，后端也会拒绝新增）
  if (isNoAuth.value) {
    if (isEdit.value) {
      emit('submit', { ...basePayload, id: form.id, versionNo: form.versionNo })
    } else {
      emit('submit', basePayload)
    }
    return
  }
  if (!validateKeyRows()) return

  if (isEdit.value) {
    // 编辑态由 isEdit 保证 id/versionNo 已回填
    const updatePayload: ProviderConfigUpdateReq = {
      ...basePayload,
      id: form.id as number,
      versionNo: form.versionNo as number,
      // Key 列表加载失败时不提交，后端按"不改动"处理，避免误删全部 Key
      apiKeys: apiKeysLoadFailed.value ? undefined : buildApiKeyItems(),
    }
    emit('submit', updatePayload)
  } else {
    emit('submit', { ...basePayload, apiKeys: buildApiKeysForCreate() })
  }
}

/* ==================== API Key 管理（内联，随表单保存） ==================== */

/** 表单内联维护的 Key 行：已有 Key 带 id/versionNo，新 Key 仅存在于本地 */
interface KeyRow {
  localId: number
  id?: number
  versionNo?: number
  /** 仅新增行有明文 */
  apiKey: string
  apiKeyMasked?: string
  remark: string
  enabled: boolean
  weight: number
  sortOrder: number
}

const keyRows = ref<KeyRow[]>([])
/** 打开表单时（或 Key 加载完成时）的初始行，供「重置」回退 */
const initialKeyRows = ref<KeyRow[]>([])
const apiKeyLoading = ref(false)
/** 编辑模式下 Key 列表加载失败时为 true：此时不能提交 Key 全量状态，否则会把已有 Key 全部删掉 */
const apiKeysLoadFailed = ref(false)
let keyRowSeq = 0

function toKeyRow(src: Partial<ProviderApiKeyRsp>): KeyRow {
  return {
    localId: ++keyRowSeq,
    id: src.id,
    versionNo: src.versionNo,
    apiKey: '',
    apiKeyMasked: src.apiKeyMasked,
    remark: src.remark || '',
    enabled: src.enabled ?? true,
    weight: src.weight ?? 100,
    sortOrder: src.sortOrder ?? 0,
  }
}

function addKeyRow() {
  keyRows.value.push(toKeyRow({}))
}

function removeKeyRow(row: KeyRow) {
  keyRows.value = keyRows.value.filter((k) => k.localId !== row.localId)
}

function resetKeyRows() {
  keyRows.value = initialKeyRows.value.map((k) => ({ ...k }))
}

async function loadApiKeys(providerCode: string) {
  apiKeyLoading.value = true
  apiKeysLoadFailed.value = false
  try {
    const rows = (await fetchApiKeys(providerCode)).map((k) => toKeyRow(k))
    keyRows.value = rows
    initialKeyRows.value = rows.map((k) => ({ ...k }))
  } catch {
    ElMessage.error('加载 API Key 列表失败，本次保存不会改动已有 Key')
    keyRows.value = []
    initialKeyRows.value = []
    apiKeysLoadFailed.value = true
  } finally {
    apiKeyLoading.value = false
  }
}

/** 新增 Key 行必须填写明文；返回 false 时中断提交 */
function validateKeyRows(): boolean {
  for (const row of keyRows.value) {
    if (row.id === undefined && !row.apiKey.trim()) {
      ElMessage.error('新增的 API Key 不能为空，请填写明文或移除该行')
      return false
    }
  }
  return true
}

/** 编辑模式：提交 Key 的全量状态（带 id 更新，不带 id 新增，未提交的删除） */
function buildApiKeyItems(): ProviderApiKeyItemReq[] {
  return keyRows.value.map((row) =>
    row.id === undefined
      ? {
          apiKey: row.apiKey.trim(),
          remark: row.remark,
          enabled: row.enabled,
          weight: row.weight,
          sortOrder: row.sortOrder,
        }
      : {
          id: row.id,
          versionNo: row.versionNo,
          remark: row.remark,
          enabled: row.enabled,
          weight: row.weight,
          sortOrder: row.sortOrder,
        },
  )
}

/** 新增模式：随提供商一并创建的 Key 列表 */
function buildApiKeysForCreate(): ProviderApiKeyAddReq[] {
  return keyRows.value.map((row) => ({
    providerCode: form.providerCode,
    apiKey: row.apiKey.trim(),
    remark: row.remark,
    enabled: row.enabled,
    weight: row.weight,
    sortOrder: row.sortOrder,
  }))
}
</script>

<style scoped>
/* API Key 区块头部：标题与「添加 Key」按钮同排 */
.key-section__head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
  width: 100%;
}

.key-section__head > div {
  min-width: 0;
}

.key-section__count {
  margin-left: 6px;
  padding: 0 7px;
  border-radius: 999px;
  background: var(--gray-100);
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 600;
  vertical-align: middle;
}

/* 表单项下方的说明文字 */
.form-item-hint {
  width: 100%;
  margin-top: 6px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--text-secondary);
}

/* 支持协议卡片网格 */
.protocol-card-grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 12px;
}

.protocol-card {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 14px 16px;
  border: 1px solid var(--border-color);
  border-radius: var(--radius-md);
  background: var(--bg-card);
  cursor: pointer;
  transition: all var(--transition-fast);
  position: relative;
}

.protocol-card::before {
  content: none;
}

.protocol-card:hover {
  border-color: var(--border-strong);
  background: var(--gray-50);
  box-shadow: var(--shadow-sm);
}

.protocol-card--active {
  border-color: var(--border-strong);
  background: var(--gray-50);
  box-shadow: 0 0 0 1px var(--text-secondary);
}

.protocol-card--active .protocol-card__check {
  color: var(--text-primary);
}

.protocol-card__check {
  width: 20px;
  height: 20px;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  margin-top: 1px;
}

.protocol-checkbox {
  width: 16px;
  height: 16px;
  border: 1px solid var(--border-color);
  border-radius: 4px;
  display: flex;
  align-items: center;
  justify-content: center;
  transition: all var(--transition-fast);
  flex-shrink: 0;
}

.protocol-checkbox--checked {
  background: var(--text-secondary);
  border-color: var(--text-secondary);
  color: #fff;
}

.protocol-card__body {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}

.protocol-card__label {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
  user-select: none;
  line-height: 1.4;
}

.protocol-card__desc {
  font-size: 11px;
  color: var(--text-secondary);
  user-select: none;
  line-height: 1.4;
  font-family: var(--font-mono, monospace);
}

/* 自定义请求头空状态 */
.custom-header-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
  padding: 28px;
  margin-bottom: 14px;
  border: 1px dashed var(--border-light);
  border-radius: var(--radius-md);
  color: var(--text-secondary);
  font-size: 13px;
  font-weight: 500;
  background: var(--gray-50);
}

/* 自定义请求头卡片行 */
.custom-header-row {
  margin-bottom: 10px;
}

.custom-header-card {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 12px 14px;
  border: 1px solid var(--border-light);
  border-radius: var(--radius-md);
  background: var(--bg-card);
  transition: all var(--transition-fast);
}

.custom-header-card:hover {
  border-color: var(--border-strong);
  box-shadow: var(--shadow-sm);
}

.custom-header-input {
  flex: 1;
}

:deep(.custom-header-input .el-input__wrapper) {
  box-shadow: none !important;
  background: transparent;
  padding: 0;
  border-radius: 6px;
}

.custom-header-divider {
  font-size: 14px;
  font-weight: 700;
  color: var(--text-secondary);
  flex-shrink: 0;
  user-select: none;
}

/* Thinking 兼容模式卡片 */
.thinking-card-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 14px;
}

.thinking-card {
  display: flex;
  gap: 14px;
  padding: 18px;
  border: 1px solid var(--border-color);
  border-radius: var(--radius-md);
  background: var(--bg-card);
  cursor: pointer;
  transition: all var(--transition-fast);
  position: relative;
}

.thinking-card::before {
  content: none;
}

.thinking-card:hover {
  border-color: var(--border-strong);
  background: var(--gray-50);
  box-shadow: var(--shadow-sm);
}

.thinking-card--active {
  border-color: var(--border-strong);
  background: var(--gray-50);
  box-shadow: 0 0 0 1px var(--text-secondary);
}

.thinking-card__check {
  flex-shrink: 0;
  padding-top: 2px;
}

.thinking-check-circle {
  width: 18px;
  height: 18px;
  border: 1px solid var(--border-color);
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  transition: all var(--transition-fast);
}

.thinking-card:hover .thinking-check-circle {
  border-color: var(--border-strong);
}

.thinking-card--active .thinking-check-circle {
  border-color: var(--text-secondary);
  background: var(--gray-100);
}

.thinking-check-dot {
  width: 10px;
  height: 10px;
  border-radius: 50%;
  background: var(--text-primary);
}

.thinking-card__body strong {
  font-size: 14px;
  font-weight: 700;
  color: var(--text-primary);
  line-height: 1.4;
  letter-spacing: -0.01em;
}

.thinking-card__body p {
  font-size: 12px;
  color: var(--text-secondary);
  margin-top: 6px;
  line-height: 1.5;
  font-weight: 500;
}
</style>
