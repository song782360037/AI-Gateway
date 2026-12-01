<template>
  <div class="landing">
    <header class="landing-header" :class="{ 'is-scrolled': isScrolled }">
      <div class="landing-header__inner">
        <router-link to="/home" class="brand-lockup">
          <span class="brand-mark">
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

        <nav class="landing-nav" aria-label="主导航">
          <a href="#capabilities">核心能力</a>
          <a href="#integration">快速接入</a>
        </nav>

        <div class="landing-nav__right">
          <router-link
            v-if="authStore.isAuthenticated"
            to="/dashboard"
            class="el-button el-button--primary"
          >
            进入控制台
          </router-link>
          <router-link v-else to="/login" class="el-button el-button--primary">登录</router-link>
        </div>
      </div>
    </header>

    <!-- Opening Hero + Interactive Prism Workbench -->
    <section class="hero">
      <div class="hero__grid-bg" />
      <div class="hero__inner">
        <h1 class="hero__title">
          一个标准入口，调度全球大模型<span class="hero__title-accent">.</span>
        </h1>
        <p class="hero__desc">
          聚合 OpenAI、Anthropic、Gemini 与国产模型通道，在一个高可靠网关内完成协议转换、智能路由、限流鉴权与全链路观测。
        </p>
        <div class="hero__cta">
          <router-link
            v-if="authStore.isAuthenticated"
            to="/dashboard"
            class="el-button el-button--primary el-button--large hero__cta-btn"
          >
            打开管理控制台
          </router-link>
          <router-link
            v-else
            to="/login"
            class="el-button el-button--primary el-button--large hero__cta-btn"
          >
            立即开始使用
          </router-link>
        </div>

        <div class="prism-stage" aria-label="交互式协议转换与路由演示">
          <div class="prism-stage__bar">
            <div class="prism-stage__endpoint">
              <span class="prism-stage__method">POST</span>
              <span>{{ activePrism.endpoint }}</span>
            </div>
            <div class="prism-tabs" role="tablist" aria-label="选择客户端协议">
              <button
                v-for="tab in prismTabs"
                :key="tab.key"
                type="button"
                class="prism-tab"
                :class="{ 'is-active': prismMode === tab.key }"
                @click="prismMode = tab.key"
              >
                {{ tab.label }}
              </button>
            </div>
          </div>

          <div class="prism-stage__body">
            <div class="prism-pane">
              <div class="prism-pane__title">
                <span>客户端请求</span>
                <span class="mono prism-pane__tag">{{ activePrism.proto }}</span>
              </div>
              <pre class="prism-code">{{ activePrism.code }}</pre>
            </div>

            <div class="prism-pane prism-pane--center">
              <svg width="64" height="64" viewBox="0 0 64 64" fill="none" aria-hidden="true">
                <path d="M4 32H18" stroke="#60a5fa" stroke-width="3" stroke-linecap="round" />
                <path
                  d="M18 10L48 32L18 54V10Z"
                  fill="rgba(59,130,246,0.2)"
                  stroke="#93c5fd"
                  stroke-width="2.5"
                  stroke-linejoin="round"
                />
                <path
                  d="M48 32L60 18M48 32H60M48 32L60 46"
                  stroke="#86efac"
                  stroke-width="2.5"
                  stroke-linecap="round"
                />
              </svg>
              <div>
                <div class="prism-center-title">{{ activePrism.actionTitle }}</div>
                <div class="prism-center-sub">{{ activePrism.actionSub }}</div>
              </div>
            </div>

            <div class="prism-pane">
              <div class="prism-pane__title">
                <span>上游候选通道</span>
                <span class="mono prism-pane__hit">命中主通道</span>
              </div>
              <div class="prism-routes">
                <div
                  v-for="r in activePrism.routes"
                  :key="r.name + r.meta"
                  class="prism-route-item"
                  :class="{ 'is-selected': r.selected }"
                >
                  <div>
                    <div class="prism-route-item__name">{{ r.name }}</div>
                    <div class="prism-route-item__meta">{{ r.meta }}</div>
                  </div>
                  <div class="prism-route-item__lat">{{ r.lat }}</div>
                </div>
              </div>
            </div>
          </div>
        </div>
      </div>
    </section>

    <!-- Core Capabilities Matrix -->
    <section id="capabilities" class="landing-section">
      <div class="section-head">
        <h2>为生产级 AI 应用设计的接入底座</h2>
        <p>把零散的供应商 SDK、密钥轮换与故障重试统一收口，让业务代码只关注模型本身。</p>
      </div>

      <div class="cap-matrix">
        <div v-for="cap in capabilities" :key="cap.title" class="cap-cell">
          <h3>{{ cap.title }}</h3>
          <p>{{ cap.desc }}</p>
          <div class="cap-cell__detail">{{ cap.detail }}</div>
        </div>
      </div>
    </section>

    <!-- Quick Integration -->
    <section id="integration" class="landing-section landing-section--tinted">
      <div class="landing-section__wrap integrate-grid">
        <div>
          <h2 class="integrate-title">替换 Base URL 即可接入</h2>
          <p class="integrate-desc">
            保留团队现有的官方 SDK 与调用习惯，只需将请求地址指向 AI Gateway 并换用网关签发的 API Key。
          </p>
          <ul class="integrate-list">
            <li>
              <strong>零侵入切换</strong>
              兼容标准 OpenAI 与 Anthropic SDK，支持流式 SSE 与思考深度参数透传。
            </li>
            <li>
              <strong>多 Key 自动轮询</strong>
              单个提供商可绑定多把上游 Key，遇限流自动降级切换。
            </li>
            <li>
              <strong>即时生效热更新</strong>
              路由规则与限额修改在控制台保存后实时同步到网关内存。
            </li>
          </ul>
        </div>

        <div class="code-panel">
          <div class="code-panel__top">
            <div class="prism-tabs">
              <button
                v-for="lang in snippetTabs"
                :key="lang.key"
                type="button"
                class="prism-tab"
                :class="{ 'is-active': snippetLang === lang.key }"
                @click="snippetLang = lang.key"
              >
                {{ lang.label }}
              </button>
            </div>
            <button type="button" class="copy-code-btn" @click="copySnippet">复制代码</button>
          </div>
          <pre>{{ snippets[snippetLang] }}</pre>
        </div>
      </div>
    </section>

    <footer class="landing-footer">
      <div>AI Gateway 统一 AI 模型接入网关</div>
      <div class="landing-footer__links">
        <router-link v-if="authStore.isAuthenticated" to="/dashboard">数据仪表盘</router-link>
        <router-link v-else to="/login">管理员登录</router-link>
      </div>
    </footer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '../../stores/auth'

const authStore = useAuthStore()
const isScrolled = ref(false)

type PrismKey = 'openai' | 'anthropic' | 'auto'
type SnippetKey = 'curl' | 'python' | 'ts'

const prismMode = ref<PrismKey>('openai')
const snippetLang = ref<SnippetKey>('curl')

const prismTabs: { key: PrismKey; label: string }[] = [
  { key: 'openai', label: 'OpenAI Chat' },
  { key: 'anthropic', label: 'Anthropic Messages' },
  { key: 'auto', label: 'Auto 智能路由' },
]

const prismModes = {
  openai: {
    endpoint: '/v1/chat/completions',
    proto: 'OpenAI 协议',
    actionTitle: '协议透明转换',
    actionSub: 'OpenAI Chat → Anthropic Messages 自动转译',
    code: `{
  "model": "claude-sonnet-4",
  "stream": true,
  "messages": [{
    "role": "user",
    "content": "优化 SQL 查询索引"
  }]
}`,
    routes: [
      { name: 'anthropic-prod', meta: 'claude-sonnet-4-20250514 · 权重 100', lat: '410ms', selected: true },
      { name: 'openai-main', meta: 'gpt-4.1-2025-04-14 · 备用', lat: '520ms', selected: false },
      { name: 'deepseek-direct', meta: 'deepseek-reasoner · 备用', lat: '980ms', selected: false },
    ],
  },
  anthropic: {
    endpoint: '/v1/messages',
    proto: 'Anthropic 协议',
    actionTitle: '原生协议直通',
    actionSub: '保留 Prompt Caching 与 Thinking 思考深度参数',
    code: `{
  "model": "claude-sonnet-4",
  "max_tokens": 4096,
  "thinking": {
    "type": "enabled",
    "budget_tokens": 2048
  }
}`,
    routes: [
      { name: 'anthropic-prod', meta: 'Native Messages · 缓存命中 65%', lat: '380ms', selected: true },
      { name: 'gemini-vertex', meta: '协议转译回退通道', lat: '690ms', selected: false },
      { name: 'openai-main', meta: '协议转译回退通道', lat: '540ms', selected: false },
    ],
  },
  auto: {
    endpoint: '/v1/chat/completions',
    proto: 'Auto 路由策略',
    actionTitle: '智能评分择优',
    actionSub: '结合健康度、实时延迟与权重自动调度并支持 Failover',
    code: `{
  "model": "auto:coding",
  "stream": true,
  "messages": [{
    "role": "user",
    "content": "编写 Spring Boot 限流切面"
  }]
}`,
    routes: [
      { name: 'anthropic-prod', meta: '评分 98 · claude-sonnet-4', lat: '420ms', selected: true },
      { name: 'deepseek-direct', meta: '评分 91 · deepseek-reasoner', lat: '1.1s', selected: false },
      { name: 'openai-main', meta: '评分 89 · gpt-4.1', lat: '560ms', selected: false },
    ],
  },
}

const activePrism = computed(() => prismModes[prismMode.value])

const capabilities = [
  {
    title: '多提供商聚合与协议互通',
    desc: '原生支持 OpenAI Chat、Responses、Anthropic 与 Gemini 协议双向转换，上游切换无需改写客户端代码。',
    detail: 'OpenAI ↔ Anthropic ↔ Gemini',
  },
  {
    title: '通配符与智能评分路由',
    desc: '通过精确匹配、通配符或 auto:coding 智能策略，结合延迟与健康度自动择优并执行 Failover 切换。',
    detail: 'auto:coding → 候选权重评分',
  },
  {
    title: '多维度 API Key 限额控制',
    desc: '针对每个应用独立配置 RPM 限流、每日请求次数、累计 Token 与美元成本上限，过期自动失效。',
    detail: 'RPM · Token · Cost Quota',
  },
  {
    title: '全链路请求追踪',
    desc: '完整记录鉴权、路由决策、上游尝试、首 Token 延迟与错误阶段，故障定位缩短至秒级。',
    detail: 'TTFT · Retry · Failover Trace',
  },
  {
    title: 'Prompt 缓存命中观测',
    desc: '持续统计各模型缓存输入 Token 占比与趋势，量化上下文复用带来的成本与响应收益。',
    detail: 'Cached Input Tokens Telemetry',
  },
  {
    title: '内建系统与 JVM 监控',
    desc: '无需外部采集组件即可直接观测网关 CPU、堆内存、活跃线程、GC 与上游连接池水位。',
    detail: 'CPU · Heap · Threads · Pool',
  },
]

const snippetTabs: { key: SnippetKey; label: string }[] = [
  { key: 'curl', label: 'cURL' },
  { key: 'python', label: 'Python SDK' },
  { key: 'ts', label: 'TypeScript' },
]

const snippets: Record<SnippetKey, string> = {
  curl: `curl https://gateway.example.com/v1/chat/completions \\
  -H "Authorization: Bearer ak-8f2c************************" \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": "auto:coding",
    "stream": true,
    "messages": [{"role": "user", "content": "Hello AI Gateway"}]
  }'`,
  python: `from openai import OpenAI

client = OpenAI(
    base_url="https://gateway.example.com/v1",
    api_key="ak-8f2c************************",
)

resp = client.chat.completions.create(
    model="auto:coding",
    messages=[{"role": "user", "content": "Hello AI Gateway"}],
)`,
  ts: `import OpenAI from 'openai';

const client = new OpenAI({
  baseURL: 'https://gateway.example.com/v1',
  apiKey: process.env.AI_GATEWAY_KEY,
});

const stream = await client.chat.completions.create({
  model: 'claude-sonnet-4',
  stream: true,
  messages: [{ role: 'user', content: 'Hello AI Gateway' }],
});`,
}

async function copySnippet() {
  try {
    await navigator.clipboard.writeText(snippets[snippetLang.value])
    ElMessage.success('接入代码已复制到剪贴板')
  } catch {
    ElMessage.info('请手动选中并复制代码')
  }
}

function handleScroll() {
  isScrolled.value = window.scrollY > 12
}

onMounted(() => window.addEventListener('scroll', handleScroll, { passive: true }))
onUnmounted(() => window.removeEventListener('scroll', handleScroll))
</script>

<style scoped>
.landing {
  min-height: 100vh;
  background: #ffffff;
  color: var(--ink-primary);
}

.landing-header {
  position: fixed;
  top: 0;
  left: 0;
  right: 0;
  z-index: 40;
  height: 64px;
  display: flex;
  align-items: center;
  background: rgba(255, 255, 255, 0.86);
  backdrop-filter: blur(14px);
  -webkit-backdrop-filter: blur(14px);
  border-bottom: 1px solid transparent;
  transition: border-color var(--transition-fast), background-color var(--transition-fast);
}

.landing-header.is-scrolled {
  border-bottom-color: var(--border-subtle);
  background: rgba(255, 255, 255, 0.96);
}

.landing-header__inner {
  width: 100%;
  max-width: 1200px;
  margin: 0 auto;
  padding: 0 28px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 24px;
}

.brand-lockup {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  font-size: 18px;
  font-weight: 800;
  letter-spacing: -0.02em;
  color: var(--ink-primary);
}

.brand-mark {
  width: 32px;
  height: 32px;
  border-radius: 8px;
  background: var(--ink-primary);
  color: #ffffff;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.landing-nav {
  display: flex;
  align-items: center;
  gap: 28px;
}

.landing-nav a {
  font-size: 13px;
  font-weight: 500;
  color: var(--ink-secondary);
  transition: color var(--transition-fast);
}

.landing-nav a:hover {
  color: var(--ink-primary);
}

.landing-nav__right {
  display: flex;
  align-items: center;
}

.hero {
  position: relative;
  padding: 124px 28px 80px;
  background:
    radial-gradient(65% 50% at 50% 0%, rgba(29, 78, 216, 0.08) 0%, rgba(255, 255, 255, 0) 100%),
    linear-gradient(180deg, #f6f8fc 0%, #ffffff 68%);
  overflow: hidden;
}

.hero__grid-bg {
  position: absolute;
  inset: 0;
  background-image:
    linear-gradient(to right, rgba(15, 19, 26, 0.035) 1px, transparent 1px),
    linear-gradient(to bottom, rgba(15, 19, 26, 0.035) 1px, transparent 1px);
  background-size: 56px 56px;
  mask-image: linear-gradient(180deg, rgba(0, 0, 0, 0.85) 0%, transparent 72%);
  -webkit-mask-image: linear-gradient(180deg, rgba(0, 0, 0, 0.85) 0%, transparent 72%);
  pointer-events: none;
}

.hero__inner {
  position: relative;
  z-index: 1;
  max-width: 1140px;
  margin: 0 auto;
  text-align: center;
}

.hero__title {
  font-size: clamp(2.25rem, 5.2vw, 4.15rem);
  font-weight: 800;
  line-height: 1.08;
  letter-spacing: -0.035em;
  color: var(--ink-primary);
  max-width: 1020px;
  margin: 0 auto 22px;
  text-wrap: balance;
}

.hero__title-accent {
  color: var(--accent);
}

.hero__desc {
  font-size: 16px;
  line-height: 1.65;
  color: var(--ink-secondary);
  max-width: 560px;
  margin: 0 auto 30px;
}

.hero__cta {
  display: flex;
  justify-content: center;
  margin-bottom: 52px;
}

.hero__cta-btn {
  height: 44px;
  padding: 0 24px;
  font-size: 14px;
  border-radius: var(--radius-sm);
}

/* Interactive Prism Stage */
.prism-stage {
  max-width: 1060px;
  margin: 0 auto;
  background: #0e1116;
  color: #f8fafc;
  border-radius: var(--radius-xl);
  border: 1px solid #222938;
  box-shadow: 0 28px 60px -16px rgba(15, 19, 26, 0.24);
  overflow: hidden;
  text-align: left;
}

.prism-stage__bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
  padding: 14px 20px;
  border-bottom: 1px solid rgba(255, 255, 255, 0.08);
  background: #131720;
}

.prism-stage__endpoint {
  font-family: var(--font-mono);
  font-size: 13px;
  color: #cbd5e1;
  display: flex;
  align-items: center;
  gap: 8px;
}

.prism-stage__method {
  color: #60a5fa;
  font-weight: 600;
}

.prism-tabs {
  display: inline-flex;
  background: rgba(255, 255, 255, 0.06);
  padding: 3px;
  border-radius: 6px;
  gap: 2px;
}

.prism-tab {
  border: none;
  background: transparent;
  color: #9aa4b2;
  font-size: 13px;
  font-weight: 600;
  padding: 5px 12px;
  border-radius: 4px;
  white-space: nowrap;
  cursor: pointer;
  transition: background-color var(--transition-fast), color var(--transition-fast);
}

.prism-tab:hover {
  color: #ffffff;
}

.prism-tab.is-active {
  background: var(--accent);
  color: #ffffff;
}

.prism-stage__body {
  display: grid;
  grid-template-columns: 1.05fr 0.75fr 1.15fr;
  align-items: stretch;
  min-height: 270px;
}

.prism-pane {
  padding: 20px 22px;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
}

.prism-pane--center {
  border-left: 1px solid rgba(255, 255, 255, 0.07);
  border-right: 1px solid rgba(255, 255, 255, 0.07);
  background: radial-gradient(circle at 50% 50%, rgba(29, 78, 216, 0.16), transparent 72%);
  align-items: center;
  justify-content: center;
  gap: 14px;
  text-align: center;
}

.prism-pane__title {
  font-size: 13px;
  font-weight: 600;
  color: #9aa4b2;
  margin-bottom: 12px;
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.prism-pane__tag {
  color: #60a5fa;
}

.prism-pane__hit {
  color: #86efac;
}

.prism-code {
  font-family: var(--font-mono);
  font-size: 12.5px;
  line-height: 1.65;
  color: #e2e8f0;
  white-space: pre-wrap;
  word-break: break-word;
  margin: 0;
}

.prism-center-title {
  font-weight: 700;
  font-size: 14px;
  color: #ffffff;
}

.prism-center-sub {
  font-size: 12.5px;
  color: #9aa4b2;
  margin-top: 4px;
}

.prism-routes {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.prism-route-item {
  padding: 11px 13px;
  border-radius: 8px;
  background: rgba(255, 255, 255, 0.035);
  border: 1px solid rgba(255, 255, 255, 0.07);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.prism-route-item.is-selected {
  background: rgba(29, 78, 216, 0.16);
  border-color: rgba(96, 165, 250, 0.55);
}

.prism-route-item__name {
  font-size: 13px;
  font-weight: 600;
  color: #f8fafc;
}

.prism-route-item__meta {
  font-family: var(--font-mono);
  font-size: 12px;
  color: #9aa4b2;
  margin-top: 2px;
}

.prism-route-item__lat {
  font-family: var(--font-mono);
  font-size: 12px;
  color: #86efac;
  white-space: nowrap;
}

/* Capabilities */
.landing-section {
  max-width: 1140px;
  margin: 0 auto;
  padding: 88px 28px;
}

.landing-section--tinted {
  max-width: none;
  background: var(--bg-subtle);
  border-top: 1px solid var(--border-subtle);
  border-bottom: 1px solid var(--border-subtle);
}

.landing-section__wrap {
  max-width: 1140px;
  margin: 0 auto;
}

.section-head {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 24px;
  margin-bottom: 44px;
  flex-wrap: wrap;
}

.section-head h2 {
  font-size: 28px;
  font-weight: 800;
  letter-spacing: -0.025em;
  color: var(--ink-primary);
  line-height: 1.2;
}

.section-head p {
  max-width: 440px;
  color: var(--ink-secondary);
}

.cap-matrix {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  border-top: 1px solid var(--border-subtle);
  border-left: 1px solid var(--border-subtle);
}

.cap-cell {
  padding: 32px 28px;
  border-right: 1px solid var(--border-subtle);
  border-bottom: 1px solid var(--border-subtle);
  background: #ffffff;
  transition: background-color var(--transition-fast);
}

.cap-cell:hover {
  background: var(--bg-subtle);
}

.cap-cell h3 {
  font-size: 18px;
  font-weight: 700;
  letter-spacing: -0.015em;
  color: var(--ink-primary);
  margin-bottom: 10px;
}

.cap-cell p {
  font-size: 14px;
  color: var(--ink-secondary);
  line-height: 1.65;
}

.cap-cell__detail {
  margin-top: 18px;
  padding-top: 14px;
  border-top: 1px solid var(--border-subtle);
  font-family: var(--font-mono);
  font-size: 12.5px;
  color: var(--accent);
}

/* Integration */
.integrate-grid {
  display: grid;
  grid-template-columns: 0.9fr 1.1fr;
  gap: 48px;
  align-items: center;
}

.integrate-title {
  font-size: 28px;
  font-weight: 800;
  letter-spacing: -0.025em;
  margin-bottom: 12px;
}

.integrate-desc {
  color: var(--ink-secondary);
}

.integrate-list {
  list-style: none;
  margin-top: 24px;
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.integrate-list li {
  padding-left: 18px;
  border-left: 2px solid var(--border-strong);
  color: var(--ink-secondary);
  font-size: 14px;
}

.integrate-list li strong {
  display: block;
  color: var(--ink-primary);
  margin-bottom: 2px;
}

.code-panel {
  background: #0e1116;
  color: #e2e8f0;
  border-radius: var(--radius-md);
  overflow: hidden;
  border: 1px solid #222938;
}

.code-panel__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  padding: 10px 14px;
  border-bottom: 1px solid rgba(255, 255, 255, 0.08);
  background: #131720;
}

.copy-code-btn {
  height: 30px;
  padding: 0 11px;
  border-radius: 5px;
  border: none;
  background: rgba(255, 255, 255, 0.08);
  color: #e2e8f0;
  font-size: 12.5px;
  font-weight: 600;
  white-space: nowrap;
  flex-shrink: 0;
  cursor: pointer;
  transition: background-color var(--transition-fast);
}

.copy-code-btn:hover {
  background: rgba(255, 255, 255, 0.14);
}

.code-panel pre {
  padding: 20px;
  font-family: var(--font-mono);
  font-size: 13px;
  line-height: 1.65;
  overflow-x: auto;
  margin: 0;
}

.landing-footer {
  max-width: 1140px;
  margin: 0 auto;
  padding: 36px 28px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  color: var(--ink-muted);
  font-size: 13px;
}

.landing-footer__links {
  display: flex;
  gap: 18px;
}

@media (max-width: 960px) {
  .prism-stage__body,
  .cap-matrix,
  .integrate-grid {
    grid-template-columns: 1fr;
  }

  .prism-pane--center {
    border-left: none;
    border-right: none;
    border-top: 1px solid rgba(255, 255, 255, 0.08);
    border-bottom: 1px solid rgba(255, 255, 255, 0.08);
  }
}

@media (max-width: 640px) {
  .landing-nav {
    display: none;
  }

  .landing-header__inner {
    padding: 0 18px;
  }

  .hero {
    padding: 100px 18px 56px;
  }

  .landing-section {
    padding: 56px 18px;
  }
}
</style>
