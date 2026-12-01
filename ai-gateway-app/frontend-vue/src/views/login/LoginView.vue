<template>
  <div class="auth-screen">
    <!-- Left Obsidian Brand & Architecture Panel -->
    <div class="auth-visual">
      <div class="auth-visual__pattern" />
      <div class="auth-visual__top">
        <router-link to="/home" class="auth-brand">
          <span class="auth-brand__mark">
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none">
              <path d="M2 12H7" stroke="white" stroke-width="2.6" stroke-linecap="round" />
              <path
                d="M7 4L18 12L7 20V4Z"
                fill="white"
                fill-opacity="0.28"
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
          </span>
          <span>AI Gateway</span>
        </router-link>
      </div>

      <div class="auth-visual__mid">
        <h1>清晰可控的模型路由控制平面</h1>
        <p>
          集中管理上游提供商通道、智能路由策略、API Key 限额与实时请求追踪，为每一次模型调用保驾护航。
        </p>
        <div class="auth-metrics">
          <div>
            <div class="auth-metrics__val">4 协议</div>
            <div class="auth-metrics__lbl">双向协议互通</div>
          </div>
          <div>
            <div class="auth-metrics__val">毫秒级</div>
            <div class="auth-metrics__lbl">热更新路由同步</div>
          </div>
          <div>
            <div class="auth-metrics__val">全链路</div>
            <div class="auth-metrics__lbl">故障与重试可观测</div>
          </div>
        </div>
      </div>

      <div class="auth-visual__bottom">
        AI Gateway Console · 单管理员安全会话架构
      </div>
    </div>

    <!-- Right Clean Form Sheet -->
    <div class="auth-panel">
      <div class="auth-box">
        <div class="auth-box__head">
          <span class="status-badge" :class="isSetupMode ? 'status-badge--info' : 'status-badge--muted'">
            {{ modeLabel }}
          </span>
          <router-link to="/home" class="auth-back-link">返回首页</router-link>
        </div>

        <h2 class="auth-box__title">{{ heading }}</h2>
        <p class="auth-box__sub">{{ subtitle }}</p>

        <div v-if="!authStore.ready" class="login-loading">
          <el-icon class="login-loading__icon"><Loading /></el-icon>
          <span>正在检查系统状态...</span>
        </div>

        <template v-else>
          <div v-if="authStore.bootstrapError" class="auth-notice auth-notice--warn">
            <div class="auth-notice__title">系统状态检查失败</div>
            <div class="auth-notice__desc">{{ authStore.bootstrapError }}</div>
            <div class="auth-notice__actions">
              <el-button size="small" :loading="retryingStatus" @click="retryBootstrap">
                {{ retryingStatus ? '重试中...' : '重新检测' }}
              </el-button>
            </div>
          </div>

          <div v-if="isSetupMode" class="auth-notice">
            这是系统首次启动，请设置管理员凭证。初始化后系统将进入单管理员模式，当前账户拥有唯一管理权限。
          </div>

          <el-form
            ref="formRef"
            :model="form"
            :rules="rules"
            label-position="top"
            class="login-form"
            @submit.prevent="handleSubmit"
          >
            <el-form-item label="管理员用户名" prop="username">
              <el-input
                v-model.trim="form.username"
                placeholder="请输入用户名（3 到 32 位）"
                size="large"
                :prefix-icon="User"
                maxlength="32"
                @keyup.enter="handleSubmit"
              />
            </el-form-item>

            <el-form-item label="密码" prop="password">
              <el-input
                v-model="form.password"
                type="password"
                placeholder="请输入密码"
                size="large"
                :prefix-icon="Lock"
                show-password
                maxlength="64"
                @keyup.enter="handleSubmit"
              />
            </el-form-item>

            <el-form-item v-if="isSetupMode" label="确认密码" prop="confirmPassword">
              <el-input
                v-model="form.confirmPassword"
                type="password"
                placeholder="请再次输入密码"
                size="large"
                :prefix-icon="Lock"
                show-password
                maxlength="64"
                @keyup.enter="handleSubmit"
              />
            </el-form-item>

            <div v-if="isSetupMode" class="pwd-rules">
              <span :class="{ 'is-pass': form.password.length >= 8 }">
                <el-icon v-if="form.password.length >= 8"><Check /></el-icon>
                至少 8 位
              </span>
              <span :class="{ 'is-pass': /[A-Za-z]/.test(form.password) }">
                <el-icon v-if="/[A-Za-z]/.test(form.password)"><Check /></el-icon>
                包含字母
              </span>
              <span :class="{ 'is-pass': /\d/.test(form.password) }">
                <el-icon v-if="/\d/.test(form.password)"><Check /></el-icon>
                包含数字
              </span>
            </div>

            <el-button
              type="primary"
              size="large"
              class="login-btn"
              :loading="loading"
              @click="handleSubmit"
            >
              {{ actionText }}
            </el-button>
          </el-form>
        </template>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { Check, Loading, Lock, User } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import type { FormInstance, FormItemRule, FormRules } from 'element-plus'
import { useAuthStore } from '../../stores/auth'

const router = useRouter()
const authStore = useAuthStore()
const formRef = ref<FormInstance>()
const loading = ref(false)
const retryingStatus = ref(false)

const form = reactive({
  username: '',
  password: '',
  confirmPassword: '',
})

const isSetupMode = computed(() => authStore.initialized === false)
const modeLabel = computed(() => (isSetupMode.value ? '首次初始化' : '安全登录'))
const heading = computed(() => (isSetupMode.value ? '首次初始化管理员' : '登录管理控制台'))
const subtitle = computed(() =>
  isSetupMode.value
    ? '设置唯一管理员账户并自动进入系统。'
    : '输入管理员账户凭证以进入 AI Gateway 控制台。',
)
const actionText = computed(() =>
  loading.value
    ? isSetupMode.value
      ? '创建中...'
      : '登录中...'
    : isSetupMode.value
      ? '创建管理员并进入系统'
      : '登录并进入控制台',
)

const passwordRule: FormItemRule = {
  validator: (_rule, value: string, callback) => {
    if (!value) {
      callback(new Error('请输入密码'))
      return
    }
    if (isSetupMode.value) {
      if (value.length < 8) {
        callback(new Error('密码至少 8 位'))
        return
      }
      if (!/[A-Za-z]/.test(value) || !/\d/.test(value)) {
        callback(new Error('密码需包含字母和数字'))
        return
      }
      if (form.confirmPassword) {
        formRef.value?.validateField('confirmPassword')
      }
    }
    callback()
  },
  trigger: 'blur',
}

const confirmPasswordRule: FormItemRule = {
  validator: (_rule, value: string, callback) => {
    if (!isSetupMode.value) {
      callback()
      return
    }
    if (!value) {
      callback(new Error('请再次输入密码'))
      return
    }
    if (value !== form.password) {
      callback(new Error('两次输入密码不一致'))
      return
    }
    callback()
  },
  trigger: 'blur',
}

const rules: FormRules = {
  username: [
    { required: true, message: '请输入用户名', trigger: 'blur' },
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
        callback()
      },
      trigger: 'blur',
    },
  ],
  password: [passwordRule],
  confirmPassword: [confirmPasswordRule],
}

async function handleSubmit() {
  if (!formRef.value || !authStore.ready) return

  await formRef.value.validate(async (valid) => {
    if (!valid) return

    loading.value = true
    try {
      if (isSetupMode.value) {
        await authStore.initializeAdmin({
          username: form.username,
          password: form.password,
        })
        ElMessage.success('管理员创建成功，已自动登录')
        router.replace('/dashboard')
        return
      }

      await authStore.login({ username: form.username, password: form.password })
      ElMessage.success('登录成功')
      const redirect = (router.currentRoute.value.query.redirect as string) || '/dashboard'
      router.replace(redirect)
    } catch {
      // 错误信息已由 request 拦截器展示
    } finally {
      loading.value = false
    }
  })
}

async function retryBootstrap() {
  retryingStatus.value = true
  try {
    await authStore.bootstrap(true)
    if (authStore.initialized && authStore.isAuthenticated) {
      router.replace('/dashboard')
      return
    }
    ElMessage.success('系统状态已刷新')
  } catch {
    // 错误信息已由 request 拦截器展示
  } finally {
    retryingStatus.value = false
  }
}

onMounted(async () => {
  if (!authStore.ready) {
    try {
      await authStore.bootstrap()
    } catch {
      // 忽略首次状态探测异常
    }
  }
  if (authStore.initialized && authStore.isAuthenticated) {
    router.replace('/dashboard')
  }
})
</script>

<style scoped>
.auth-screen {
  min-height: 100vh;
  display: grid;
  grid-template-columns: 1.08fr 0.92fr;
  background: var(--bg-surface);
}

.auth-visual {
  background: #0e1116;
  color: #f8fafc;
  padding: 40px 52px;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  position: relative;
  overflow: hidden;
}

.auth-visual__pattern {
  position: absolute;
  inset: 0;
  background:
    radial-gradient(60% 45% at 25% 20%, rgba(29, 78, 216, 0.24) 0%, transparent 70%),
    radial-gradient(50% 40% at 85% 85%, rgba(59, 130, 246, 0.14) 0%, transparent 70%);
  pointer-events: none;
}

.auth-visual__top,
.auth-visual__mid,
.auth-visual__bottom {
  position: relative;
  z-index: 1;
}

.auth-brand {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  font-size: 18px;
  font-weight: 800;
  letter-spacing: -0.02em;
  color: #ffffff;
}

.auth-brand__mark {
  width: 32px;
  height: 32px;
  border-radius: 8px;
  background: var(--accent);
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.auth-visual__mid h1 {
  font-size: clamp(2rem, 3.6vw, 3rem);
  font-weight: 800;
  letter-spacing: -0.03em;
  line-height: 1.15;
  margin-bottom: 16px;
  max-width: 480px;
}

.auth-visual__mid p {
  color: #9aa4b2;
  max-width: 440px;
  font-size: 15px;
  line-height: 1.65;
}

.auth-metrics {
  margin-top: 36px;
  max-width: 480px;
  border-top: 1px solid rgba(255, 255, 255, 0.1);
  padding-top: 24px;
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 20px;
}

.auth-metrics__val {
  font-size: 22px;
  font-weight: 700;
  color: #ffffff;
}

.auth-metrics__lbl {
  font-size: 13px;
  color: #9aa4b2;
  margin-top: 4px;
}

.auth-visual__bottom {
  font-size: 13px;
  color: #697586;
}

.auth-panel {
  display: flex;
  flex-direction: column;
  justify-content: center;
  padding: 48px 56px;
  background: #ffffff;
}

.auth-box {
  width: 100%;
  max-width: 400px;
  margin: 0 auto;
}

.auth-box__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 24px;
}

.auth-back-link {
  font-size: 13px;
  font-weight: 500;
  color: var(--ink-secondary);
  padding: 4px 8px;
  border-radius: var(--radius-sm);
  transition: background-color var(--transition-fast), color var(--transition-fast);
}

.auth-back-link:hover {
  background: var(--bg-hover);
  color: var(--ink-primary);
}

.auth-box__title {
  font-size: 24px;
  font-weight: 800;
  letter-spacing: -0.02em;
  color: var(--ink-primary);
  margin-bottom: 6px;
}

.auth-box__sub {
  color: var(--ink-secondary);
  font-size: 14px;
  margin-bottom: 24px;
}

.login-loading {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 10px;
  min-height: 160px;
  color: var(--ink-secondary);
  font-weight: 500;
}

.login-loading__icon {
  font-size: 18px;
  animation: spin 1s linear infinite;
}

@keyframes spin {
  from {
    transform: rotate(0deg);
  }
  to {
    transform: rotate(360deg);
  }
}

.auth-notice {
  padding: 13px 15px;
  border-radius: var(--radius-sm);
  background: var(--accent-tint);
  border-left: 3px solid var(--accent);
  color: var(--ink-primary);
  font-size: 13px;
  line-height: 1.55;
  margin-bottom: 20px;
}

.auth-notice--warn {
  background: var(--status-warn-bg);
  border-left-color: var(--status-warn);
}

.auth-notice__title {
  font-weight: 700;
  color: var(--status-warn);
}

.auth-notice__desc {
  margin-top: 4px;
  color: var(--ink-secondary);
}

.auth-notice__actions {
  margin-top: 10px;
}

.login-form :deep(.el-form-item__label) {
  font-weight: 600;
  font-size: 13px;
  color: var(--ink-primary);
}

.pwd-rules {
  display: flex;
  gap: 16px;
  flex-wrap: wrap;
  font-size: 13px;
  color: var(--ink-muted);
  margin: -4px 0 18px;
}

.pwd-rules span {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.pwd-rules .is-pass {
  color: var(--status-ok);
  font-weight: 600;
}

.login-btn {
  width: 100%;
  height: 44px;
  font-size: 14px;
  margin-top: 6px;
}

@media (max-width: 960px) {
  .auth-screen {
    grid-template-columns: 1fr;
  }

  .auth-visual {
    padding: 32px 24px;
  }

  .auth-panel {
    padding: 36px 24px;
  }
}
</style>
