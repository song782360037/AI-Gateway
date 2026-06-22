<template>
  <div class="landing-page">
    <!-- 顶部导航栏 -->
    <header class="landing-nav">
      <div class="landing-nav__inner">
        <div class="landing-brand">
          <div class="landing-brand__mark">
            <!-- AI Gateway 品牌图标：统一入口 → 棱镜网关 → 多路模型分发 -->
            <svg width="22" height="22" viewBox="0 0 24 24" fill="none">
              <!-- 统一输入（单条粗线代表标准接口入口） -->
              <path
                d="M2 12H7"
                stroke="white"
                stroke-width="3"
                stroke-linecap="round"
                opacity="0.9"
              />
              <!-- 棱镜网关主体（半透明填充 + 粗描边） -->
              <path
                d="M7 3L19 12L7 21V3Z"
                fill="white"
                fill-opacity="0.4"
                stroke="white"
                stroke-width="2.5"
                stroke-linejoin="round"
              />
              <!-- 多路分发到不同 AI 模型提供商 -->
              <path
                d="M19 12L22 7"
                stroke="white"
                stroke-width="2"
                stroke-linecap="round"
                opacity="0.95"
              />
              <path
                d="M19 12L22 12"
                stroke="white"
                stroke-width="2"
                stroke-linecap="round"
                opacity="0.65"
              />
              <path
                d="M19 12L22 17"
                stroke="white"
                stroke-width="2"
                stroke-linecap="round"
                opacity="0.95"
              />
            </svg>
          </div>
          <span class="landing-brand__text">AI Gateway</span>
        </div>
        <div class="landing-nav__actions">
          <router-link
            v-if="authStore.isAuthenticated"
            to="/dashboard"
            class="el-button el-button--primary"
          >
            进入控制台
          </router-link>
          <router-link v-else to="/login" class="el-button el-button--primary"> 登录 </router-link>
        </div>
      </div>
    </header>

    <!-- Hero 区域 -->
    <section class="landing-hero">
      <div class="landing-hero__bg" />
      <div class="landing-hero__content">
        <h1 class="landing-hero__title">
          统一接入 AI 模型<br />
          <span class="landing-hero__gradient">让每一次调用更高效</span>
        </h1>
        <p class="landing-hero__desc">
          AI Gateway 提供多模型提供商聚合、智能路由、负载均衡与统一鉴权，<br class="hide-mobile" />
          帮助开发团队以一套标准接口，无缝调用全球主流大模型。
        </p>
        <div class="landing-hero__actions">
          <router-link
            v-if="authStore.isAuthenticated"
            to="/dashboard"
            class="el-button el-button--primary el-button--large landing-hero__btn--primary"
          >
            进入控制台
          </router-link>
          <router-link
            v-else
            to="/login"
            class="el-button el-button--primary el-button--large landing-hero__btn--primary"
          >
            立即开始使用
          </router-link>
        </div>
      </div>
    </section>

    <!-- 核心特性 -->
    <section class="landing-section">
      <div class="landing-section__header">
        <h2 class="landing-section__title">核心能力</h2>
        <p class="landing-section__subtitle">为 AI 应用提供稳定、可控、可观测的模型接入层</p>
      </div>
      <div class="feature-grid">
        <div v-for="f in features" :key="f.title" class="feature-card">
          <div class="feature-card__icon" :style="{ background: f.iconBg, color: f.iconColor }">
            <el-icon :size="22">
              <component :is="f.icon" />
            </el-icon>
          </div>
          <h3 class="feature-card__title">{{ f.title }}</h3>
          <p class="feature-card__desc">{{ f.desc }}</p>
        </div>
      </div>
    </section>

    <!-- 页脚 -->
    <footer class="landing-footer">
      <div class="landing-footer__inner">
        <span>AI Gateway</span>
        <span class="landing-footer__sep">·</span>
        <span>统一 AI 模型接入网关</span>
      </div>
    </footer>
  </div>
</template>

<script setup lang="ts">
import {
  Connection,
  DataAnalysis,
  Key,
  Lightning,
  MagicStick,
  Odometer,
} from '@element-plus/icons-vue'
import { useAuthStore } from '../../stores/auth'

const authStore = useAuthStore()

const features = [
  {
    title: '多提供商聚合',
    desc: '一键接入 OpenAI、Anthropic、阿里云、百度等主流模型提供商，统一接口标准。',
    icon: Connection,
    iconBg: 'rgba(67, 97, 238, 0.08)',
    iconColor: '#4361ee',
  },
  {
    title: '智能路由',
    desc: '支持按模型名称自动路由，灵活配置候选通道与优先级，实现故障自动切换。',
    icon: MagicStick,
    iconBg: 'rgba(139, 92, 246, 0.08)',
    iconColor: '#8b5cf6',
  },
  {
    title: '负载均衡',
    desc: '基于权重与轮询策略分配请求流量，避免单点过载，提升整体吞吐量。',
    icon: Odometer,
    iconBg: 'rgba(16, 185, 129, 0.08)',
    iconColor: '#10b981',
  },
  {
    title: '统一鉴权',
    desc: '通过 API Key 进行统一鉴权与限速，支持过期时间、额度限制与状态管理。',
    icon: Key,
    iconBg: 'rgba(6, 182, 212, 0.08)',
    iconColor: '#06b6d4',
  },
  {
    title: '请求监控',
    desc: '实时记录每次请求的模型、通道、耗时与费用，提供多维度的数据仪表盘。',
    icon: DataAnalysis,
    iconBg: 'rgba(245, 158, 11, 0.08)',
    iconColor: '#f59e0b',
  },
  {
    title: '缓存优化',
    desc: '支持 Prompt 缓存与 Token 命中统计，有效降低重复请求成本与延迟。',
    icon: Lightning,
    iconBg: 'rgba(239, 68, 68, 0.08)',
    iconColor: '#ef4444',
  },
]
</script>

<style scoped>
/* ==================== 页面容器 ==================== */
.landing-page {
  min-height: 100vh;
  display: flex;
  flex-direction: column;
  background: #ffffff;
}

/* ==================== 导航栏 ==================== */
.landing-nav {
  position: sticky;
  top: 0;
  z-index: 50;
  background: rgba(255, 255, 255, 0.88);
  backdrop-filter: blur(16px);
  -webkit-backdrop-filter: blur(16px);
  border-bottom: 1px solid rgba(226, 232, 240, 0.7);
}

.landing-nav__inner {
  max-width: 1200px;
  margin: 0 auto;
  padding: 0 28px;
  height: 68px;
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.landing-brand {
  display: flex;
  align-items: center;
  gap: 12px;
}

.landing-brand__mark {
  width: 36px;
  height: 36px;
  border-radius: 10px;
  background: linear-gradient(135deg, #4f46e5 0%, #0d9488 100%);
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  box-shadow: 0 4px 12px -2px rgba(79, 70, 229, 0.35);
  position: relative;
  overflow: hidden;
}

.landing-brand__mark::after {
  content: '';
  position: absolute;
  inset: 0;
  background: linear-gradient(135deg, rgba(255,255,255,0.2) 0%, transparent 50%);
}

.landing-brand__text {
  font-size: 19px;
  font-weight: 800;
  color: #0f172a;
  letter-spacing: -0.01em;
}

/* ==================== Hero 区域 ==================== */
.landing-hero {
  position: relative;
  padding: 120px 24px 140px;
  text-align: center;
  overflow: hidden;
  background: linear-gradient(180deg, #f8fafc 0%, #ffffff 100%);
}

.landing-hero__bg {
  position: absolute;
  inset: 0;
  pointer-events: none;
  background:
    radial-gradient(ellipse 70% 50% at 50% 0%, rgba(79, 70, 229, 0.07) 0%, transparent 70%),
    radial-gradient(ellipse 50% 40% at 20% 100%, rgba(13, 148, 136, 0.04) 0%, transparent 60%),
    radial-gradient(ellipse 40% 30% at 80% 80%, rgba(79, 70, 229, 0.03) 0%, transparent 60%);
}

.landing-hero__content {
  position: relative;
  z-index: 1;
  max-width: 800px;
  margin: 0 auto;
}

.landing-hero__title {
  font-size: 48px;
  font-weight: 800;
  color: #0f172a;
  line-height: 1.15;
  margin: 0 0 24px;
  letter-spacing: -0.02em;
}

.landing-hero__gradient {
  background: linear-gradient(90deg, #4f46e5, #0d9488);
  -webkit-background-clip: text;
  -webkit-text-fill-color: transparent;
  background-clip: text;
}

.landing-hero__desc {
  font-size: 17px;
  color: #475569;
  line-height: 1.8;
  margin: 0 auto 40px;
  max-width: 600px;
  font-weight: 500;
}

.landing-hero__actions {
  display: flex;
  justify-content: center;
  gap: 16px;
}

.landing-hero__btn--primary {
  padding: 16px 36px;
  font-size: 15px;
  font-weight: 700;
  border-radius: 12px;
  height: auto;
  letter-spacing: 0.01em;
  box-shadow: 0 4px 16px rgba(79, 70, 229, 0.25);
  transition: all 0.3s cubic-bezier(0.4, 0, 0.2, 1);
}

.landing-hero__btn--primary:hover {
  transform: translateY(-2px);
  box-shadow: 0 8px 24px rgba(79, 70, 229, 0.35);
}

/* ==================== 特性区域 ==================== */
.landing-section {
  padding: 96px 24px;
  max-width: 1200px;
  margin: 0 auto;
  width: 100%;
}

.landing-section__header {
  text-align: center;
  margin-bottom: 64px;
}

.landing-section__title {
  font-size: 32px;
  font-weight: 800;
  color: #0f172a;
  margin: 0 0 12px;
  letter-spacing: -0.02em;
}

.landing-section__subtitle {
  font-size: 16px;
  color: #64748b;
  margin: 0;
  font-weight: 500;
  max-width: 500px;
  margin-left: auto;
  margin-right: auto;
  line-height: 1.6;
}

.feature-grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 24px;
}

@media (max-width: 1024px) {
  .feature-grid {
    grid-template-columns: repeat(2, 1fr);
  }

  .landing-hero__title {
    font-size: 36px;
  }
}

@media (max-width: 640px) {
  .feature-grid {
    grid-template-columns: 1fr;
  }

  .landing-hero__title {
    font-size: 28px;
  }

  .landing-hero__desc {
    font-size: 15px;
  }

  .hide-mobile {
    display: none;
  }

  .landing-hero {
    padding: 80px 20px 100px;
  }

  .landing-section {
    padding: 64px 20px;
  }
}

/* 特性卡片 — 更精致 */
.feature-card {
  padding: 32px;
  border-radius: 18px;
  background: #ffffff;
  border: 1px solid #e2e8f0;
  transition: all 0.35s cubic-bezier(0.4, 0, 0.2, 1);
  position: relative;
  overflow: hidden;
}

.feature-card::before {
  content: '';
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  height: 3px;
  background: linear-gradient(90deg, var(--border-color) 0%, var(--border-light) 100%);
  opacity: 0;
  transition: opacity 0.3s ease;
}

.feature-card:hover {
  border-color: #cbd5e1;
  box-shadow: 0 12px 32px -8px rgba(15, 23, 42, 0.1);
  transform: translateY(-4px);
}

.feature-card:hover::before {
  opacity: 1;
}

.feature-card__icon {
  width: 52px;
  height: 52px;
  border-radius: 14px;
  display: flex;
  align-items: center;
  justify-content: center;
  margin-bottom: 20px;
  transition: transform 0.3s cubic-bezier(0.4, 0, 0.2, 1);
  position: relative;
  overflow: hidden;
}

.feature-card:hover .feature-card__icon {
  transform: scale(1.08) translateY(-2px);
}

.feature-card__title {
  font-size: 17px;
  font-weight: 700;
  color: #0f172a;
  margin: 0 0 10px;
  letter-spacing: -0.01em;
}

.feature-card__desc {
  font-size: 14px;
  color: #64748b;
  line-height: 1.7;
  margin: 0;
  font-weight: 500;
}

/* ==================== 页脚 ==================== */
.landing-footer {
  margin-top: auto;
  padding: 40px 24px;
  border-top: 1px solid #e2e8f0;
  text-align: center;
  background: linear-gradient(180deg, #ffffff 0%, #f8fafc 100%);
}

.landing-footer__inner {
  font-size: 13px;
  color: #94a3b8;
  font-weight: 500;
}

.landing-footer__sep {
  margin: 0 8px;
  color: #cbd5e1;
}
</style>
