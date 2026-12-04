<template>
  <div class="admin-layout">
    <div v-if="mobileNavOpen" class="mobile-backdrop" @click="mobileNavOpen = false" />

    <!-- Obsidian Navigation Rail -->
    <aside class="sidebar" :class="{ 'is-open': mobileNavOpen }">
      <div class="sidebar-logo">
        <router-link to="/home" class="sidebar-logo__link" title="返回首页">
          <div class="sidebar-logo__mark">
            <svg width="15" height="15" viewBox="0 0 24 24" fill="none">
              <path d="M2 12H7" stroke="white" stroke-width="2.6" stroke-linecap="round" />
              <path
                d="M7 4L18 12L7 20V4Z"
                fill="white"
                fill-opacity="0.3"
                stroke="white"
                stroke-width="2.2"
                stroke-linejoin="round"
              />
              <path
                d="M18 12L22 7.5M18 12H22M18 12L22 16.5"
                stroke="white"
                stroke-width="2"
                stroke-linecap="round"
              />
            </svg>
          </div>
          <h1>AI Gateway</h1>
        </router-link>
        <span class="sidebar-logo__ver">v1.0</span>
      </div>

      <el-menu
        :default-active="activeMenu"
        :router="true"
        background-color="transparent"
        text-color="var(--sidebar-text)"
        active-text-color="var(--sidebar-active-text)"
        class="sidebar-menu"
        @select="mobileNavOpen = false"
      >
        <div class="sidebar-nav-label">概览</div>
        <el-menu-item index="/dashboard">
          <el-icon><DataAnalysis /></el-icon>
          <span>数据仪表盘</span>
        </el-menu-item>

        <div class="sidebar-nav-label">配置</div>
        <el-menu-item index="/provider">
          <el-icon><Connection /></el-icon>
          <span>提供商管理</span>
        </el-menu-item>
        <el-menu-item index="/model-config">
          <el-icon><Operation /></el-icon>
          <span>模型配置</span>
        </el-menu-item>
        <el-menu-item index="/api-key">
          <el-icon><Key /></el-icon>
          <span>API Key 配置</span>
        </el-menu-item>

        <div class="sidebar-nav-label">观测</div>
        <el-menu-item index="/request-log">
          <el-icon><Document /></el-icon>
          <span>请求日志</span>
        </el-menu-item>
        <el-menu-item index="/route-preview">
          <el-icon><Compass /></el-icon>
          <span>路由预览</span>
        </el-menu-item>
        <el-menu-item index="/playground">
          <el-icon><ChatDotRound /></el-icon>
          <span>Playground</span>
        </el-menu-item>
        <el-menu-item index="/operation-log">
          <el-icon><List /></el-icon>
          <span>操作日志</span>
        </el-menu-item>
        <el-menu-item index="/system-monitor">
          <el-icon><Monitor /></el-icon>
          <span>系统监控</span>
        </el-menu-item>
      </el-menu>

      <div class="sidebar-footer">
        <button class="sidebar-user" type="button" @click="openAccountDialog('username')">
          <span class="sidebar-user__avatar">{{ userInitial }}</span>
          <span class="sidebar-user__content">
            <span class="sidebar-user__name">{{ username }}</span>
            <span class="sidebar-user__meta">账号设置</span>
          </span>
        </button>
        <div class="sidebar-actions">
          <el-tooltip content="GitHub" placement="top">
            <a
              class="sidebar-action"
              href="https://github.com/song782360037/AI-Gateway"
              target="_blank"
              rel="noopener noreferrer"
              aria-label="GitHub"
            >
              <svg width="15" height="15" viewBox="0 0 16 16" fill="currentColor">
                <path
                  d="M8 0C3.58 0 0 3.58 0 8c0 3.54 2.29 6.53 5.47 7.59.4.07.55-.17.55-.38 0-.19-.01-.82-.01-1.49-2.01.37-2.53-.49-2.69-.94-.09-.23-.48-.94-.82-1.13-.28-.15-.68-.52-.01-.53.63-.01 1.08.58 1.23.82.72 1.21 1.87.87 2.33.66.07-.52.28-.87.51-1.07-1.78-.2-3.64-.89-3.64-3.95 0-.87.31-1.59.82-2.15-.08-.2-.36-1.02.08-2.12 0 0 .67-.21 2.2.82.64-.18 1.32-.27 2-.27.68 0 1.36.09 2 .27 1.53-1.04 2.2-.82 2.2-.82.44 1.1.16 1.92.08 2.12.51.56.82 1.27.82 2.15 0 3.07-1.87 3.75-3.65 3.95.29.25.54.73.54 1.48 0 1.07-.01 1.93-.01 2.2 0 .21.15.46.55.38A8.013 8.013 0 0016 8c0-4.42-3.58-8-8-8z"
                />
              </svg>
            </a>
          </el-tooltip>
          <el-tooltip content="退出登录" placement="top">
            <button
              class="sidebar-action"
              type="button"
              aria-label="退出登录"
              @click="handleLogout"
            >
              <el-icon :size="15"><SwitchButton /></el-icon>
            </button>
          </el-tooltip>
        </div>
      </div>
    </aside>

    <!-- Main Workspace -->
    <div class="main-wrapper">
      <header class="topbar">
        <div class="topbar-left">
          <button
            class="mobile-menu-btn"
            type="button"
            aria-label="展开导航菜单"
            @click="mobileNavOpen = !mobileNavOpen"
          >
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
              <line x1="3" y1="6" x2="21" y2="6" />
              <line x1="3" y1="12" x2="21" y2="12" />
              <line x1="3" y1="18" x2="21" y2="18" />
            </svg>
          </button>
          <h2 class="topbar-title">{{ pageTitle }}</h2>
        </div>
        <div class="topbar-right">
          <router-link to="/home" class="topbar-link">返回首页</router-link>
        </div>
      </header>

      <main class="content">
        <slot></slot>
      </main>
    </div>
  </div>

  <!-- Account Settings Dialog -->
  <el-dialog
    v-model="accountDialogVisible"
    title="管理员账号设置"
    width="480px"
    destroy-on-close
    class="account-dialog"
    @closed="handleDialogClosed"
  >
    <div class="account-dialog__intro">
      <div class="account-dialog__intro-title">当前管理员：{{ username }}</div>
      <div class="account-dialog__intro-desc">
        修改密码后将自动轮换当前会话，并使其他已登录设备失效。
      </div>
    </div>

    <div class="segmented account-segmented">
      <button
        type="button"
        class="segmented__item"
        :class="{ 'is-active': activeTab === 'username' }"
        @click="activeTab = 'username'"
      >
        修改用户名
      </button>
      <button
        type="button"
        class="segmented__item"
        :class="{ 'is-active': activeTab === 'password' }"
        @click="activeTab = 'password'"
      >
        修改密码
      </button>
    </div>

    <el-form
      v-show="activeTab === 'username'"
      ref="usernameFormRef"
      :model="usernameForm"
      :rules="usernameRules"
      label-position="top"
      @submit.prevent="submitUsernameChange"
    >
      <el-form-item label="当前用户名">
        <el-input :model-value="username" disabled />
      </el-form-item>
      <el-form-item label="新用户名" prop="newUsername">
        <el-input
          v-model.trim="usernameForm.newUsername"
          maxlength="32"
          placeholder="请输入新的管理员用户名"
        />
      </el-form-item>
      <el-form-item label="当前密码" prop="currentPassword">
        <el-input
          v-model="usernameForm.currentPassword"
          type="password"
          show-password
          maxlength="64"
          placeholder="请输入当前密码以确认修改"
          @keyup.enter="submitUsernameChange"
        />
      </el-form-item>
      <div class="account-actions">
        <el-button @click="accountDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="updatingUsername" @click="submitUsernameChange">
          {{ updatingUsername ? '保存中...' : '保存用户名' }}
        </el-button>
      </div>
    </el-form>

    <el-form
      v-show="activeTab === 'password'"
      ref="passwordFormRef"
      :model="passwordForm"
      :rules="passwordRules"
      label-position="top"
      @submit.prevent="submitPasswordChange"
    >
      <el-form-item label="当前密码" prop="currentPassword">
        <el-input
          v-model="passwordForm.currentPassword"
          type="password"
          show-password
          maxlength="64"
          placeholder="请输入当前密码"
        />
      </el-form-item>
      <el-form-item label="新密码" prop="newPassword">
        <el-input
          v-model="passwordForm.newPassword"
          type="password"
          show-password
          maxlength="64"
          placeholder="至少 8 位，且包含字母和数字"
        />
      </el-form-item>
      <el-form-item label="确认新密码" prop="confirmPassword">
        <el-input
          v-model="passwordForm.confirmPassword"
          type="password"
          show-password
          maxlength="64"
          placeholder="请再次输入新密码"
          @keyup.enter="submitPasswordChange"
        />
      </el-form-item>
      <div class="password-rules">
        <span :class="{ 'is-pass': passwordForm.newPassword.length >= 8 }">至少 8 位</span>
        <span :class="{ 'is-pass': /[A-Za-z]/.test(passwordForm.newPassword) }">包含字母</span>
        <span :class="{ 'is-pass': /\d/.test(passwordForm.newPassword) }">包含数字</span>
      </div>
      <div class="account-actions">
        <el-button @click="accountDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="updatingPassword" @click="submitPasswordChange">
          {{ updatingPassword ? '更新中...' : '更新密码' }}
        </el-button>
      </div>
    </el-form>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, nextTick, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  ChatDotRound,
  Compass,
  Connection,
  DataAnalysis,
  Document,
  Key,
  List,
  Monitor,
  Operation,
  SwitchButton,
} from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import type { FormInstance, FormRules, FormItemRule } from 'element-plus'
import { useAuthStore } from '../stores/auth'

const route = useRoute()
const router = useRouter()
const authStore = useAuthStore()

const mobileNavOpen = ref(false)
const activeMenu = computed(() => route.path)

const pageTitle = computed(() => {
  const meta = route.meta ?? {}
  return typeof meta.title === 'string' ? meta.title : ''
})

const username = computed(() => authStore.username || '管理员')
const userInitial = computed(() => username.value.slice(0, 1).toUpperCase())

const accountDialogVisible = ref(false)
const activeTab = ref<'username' | 'password'>('username')
const updatingUsername = ref(false)
const updatingPassword = ref(false)
const usernameFormRef = ref<FormInstance>()
const passwordFormRef = ref<FormInstance>()

const usernameForm = reactive({
  newUsername: '',
  currentPassword: '',
})

const passwordForm = reactive({
  currentPassword: '',
  newPassword: '',
  confirmPassword: '',
})

const passwordStrengthRule: FormItemRule = {
  validator: (_rule, value: string, callback) => {
    if (!value) {
      callback(new Error('请输入新密码'))
      return
    }
    if (value.length < 8 || value.length > 64) {
      callback(new Error('密码长度需为 8 到 64 位'))
      return
    }
    if (!/[A-Za-z]/.test(value) || !/\d/.test(value)) {
      callback(new Error('密码至少包含 1 个字母和 1 个数字'))
      return
    }
    if (value === passwordForm.currentPassword) {
      callback(new Error('新密码不能与当前密码相同'))
      return
    }
    if (passwordForm.confirmPassword) {
      passwordFormRef.value?.validateField('confirmPassword')
    }
    callback()
  },
  trigger: 'blur',
}

const confirmPasswordRule: FormItemRule = {
  validator: (_rule, value: string, callback) => {
    if (!value) {
      callback(new Error('请再次输入新密码'))
      return
    }
    if (value !== passwordForm.newPassword) {
      callback(new Error('两次输入的新密码不一致'))
      return
    }
    callback()
  },
  trigger: 'blur',
}

const usernameRules: FormRules = {
  newUsername: [
    { required: true, message: '请输入新用户名', trigger: 'blur' },
    {
      validator: (_rule, value: string, callback) => {
        if (!value) {
          callback()
          return
        }
        if (value.length < 3 || value.length > 32) {
          callback(new Error('用户名长度需为 3 到 32 位'))
          return
        }
        if (value === username.value) {
          callback(new Error('新用户名不能与当前用户名相同'))
          return
        }
        callback()
      },
      trigger: 'blur',
    },
  ],
  currentPassword: [{ required: true, message: '请输入当前密码', trigger: 'blur' }],
}

const passwordRules: FormRules = {
  currentPassword: [{ required: true, message: '请输入当前密码', trigger: 'blur' }],
  newPassword: [passwordStrengthRule],
  confirmPassword: [confirmPasswordRule],
}

function resetUsernameForm() {
  usernameForm.newUsername = ''
  usernameForm.currentPassword = ''
  usernameFormRef.value?.clearValidate()
}

function resetPasswordForm() {
  passwordForm.currentPassword = ''
  passwordForm.newPassword = ''
  passwordForm.confirmPassword = ''
  passwordFormRef.value?.clearValidate()
}

function openAccountDialog(tab: 'username' | 'password') {
  activeTab.value = tab
  accountDialogVisible.value = true
  usernameForm.newUsername = username.value
  nextTick(() => {
    if (tab === 'username') {
      passwordFormRef.value?.clearValidate()
    } else {
      usernameFormRef.value?.clearValidate()
    }
  })
}

function handleDialogClosed() {
  resetUsernameForm()
  resetPasswordForm()
  activeTab.value = 'username'
}

async function submitUsernameChange() {
  if (!usernameFormRef.value) return
  try {
    await usernameFormRef.value.validate()
  } catch {
    return
  }

  updatingUsername.value = true
  try {
    await authStore.updateUsername({
      currentPassword: usernameForm.currentPassword,
      newUsername: usernameForm.newUsername,
    })
    ElMessage.success('用户名修改成功')
    accountDialogVisible.value = false
  } catch {
    // 错误信息由请求拦截器统一处理
  } finally {
    updatingUsername.value = false
  }
}

async function submitPasswordChange() {
  if (!passwordFormRef.value) return
  try {
    await passwordFormRef.value.validate()
  } catch {
    return
  }

  updatingPassword.value = true
  try {
    await authStore.changePassword({
      currentPassword: passwordForm.currentPassword,
      newPassword: passwordForm.newPassword,
    })
    ElMessage.success('密码修改成功，当前会话已安全刷新')
    accountDialogVisible.value = false
  } catch {
    // 错误信息由请求拦截器统一处理
  } finally {
    updatingPassword.value = false
  }
}

async function handleLogout() {
  try {
    await ElMessageBox.confirm('确定要退出登录吗？', '提示', {
      confirmButtonText: '确定',
      cancelButtonText: '取消',
      type: 'warning',
    })
    await authStore.logout()
    router.replace('/login')
  } catch {
    // 用户取消
  }
}
</script>

<style scoped>
.mobile-backdrop {
  position: fixed;
  inset: 0;
  background: rgba(14, 17, 22, 0.48);
  z-index: 25;
}

.mobile-menu-btn {
  display: none;
  width: 34px;
  height: 34px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-subtle);
  background: var(--bg-surface);
  color: var(--ink-primary);
  align-items: center;
  justify-content: center;
  cursor: pointer;
}

.topbar-right {
  display: flex;
  align-items: center;
  gap: 10px;
}

.topbar-link {
  font-size: 13px;
  font-weight: 500;
  color: var(--ink-secondary);
  padding: 5px 10px;
  border-radius: var(--radius-sm);
  transition: background-color var(--transition-fast), color var(--transition-fast);
}

.topbar-link:hover {
  background: var(--bg-hover);
  color: var(--ink-primary);
}

.sidebar-footer {
  margin-top: auto;
  padding: 12px;
  border-top: 1px solid var(--sidebar-border);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.sidebar-user {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 6px 8px;
  border: none;
  border-radius: 7px;
  background: transparent;
  cursor: pointer;
  text-align: left;
  transition: background-color var(--transition-fast);
}

.sidebar-user:hover {
  background: var(--sidebar-hover-bg);
}

.sidebar-user__avatar {
  width: 28px;
  height: 28px;
  border-radius: 7px;
  background: #232b38;
  color: #cbd5e1;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  font-weight: 700;
  flex-shrink: 0;
}

.sidebar-user__content {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.sidebar-user__name {
  font-size: 13px;
  font-weight: 600;
  color: #f8fafc;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.sidebar-user__meta {
  font-size: 12px;
  color: var(--sidebar-text-muted);
}

.sidebar-actions {
  display: flex;
  align-items: center;
  gap: 4px;
}

.sidebar-action {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  border: none;
  border-radius: 7px;
  background: transparent;
  color: var(--sidebar-text);
  cursor: pointer;
  transition: background-color var(--transition-fast), color var(--transition-fast);
}

.sidebar-action:hover {
  background: var(--sidebar-hover-bg);
  color: #ffffff;
}

.account-dialog__intro {
  margin-bottom: 16px;
  padding: 13px 16px;
  border-radius: var(--radius-sm);
  background: var(--accent-tint);
  border-left: 3px solid var(--accent);
}

.account-dialog__intro-title {
  font-size: 14px;
  font-weight: 700;
  color: var(--ink-primary);
}

.account-dialog__intro-desc {
  margin-top: 4px;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--ink-secondary);
}

.account-segmented {
  margin-bottom: 18px;
}

.password-rules {
  display: flex;
  gap: 16px;
  flex-wrap: wrap;
  font-size: 12.5px;
  color: var(--ink-muted);
  margin-top: -4px;
}

.password-rules .is-pass {
  color: var(--status-ok);
  font-weight: 600;
}

.account-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 20px;
  padding-top: 14px;
  border-top: 1px solid var(--border-subtle);
}

@media (max-width: 960px) {
  .mobile-menu-btn {
    display: inline-flex;
  }
}
</style>
