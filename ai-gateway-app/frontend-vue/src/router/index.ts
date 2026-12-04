import { createRouter, createWebHashHistory } from 'vue-router'
import { useAuthStore } from '../stores/auth'

const router = createRouter({
  // hash 路由，避免 Spring Boot 额外增加 history fallback 映射
  history: createWebHashHistory('/frontend-vue/'),
  routes: [
    {
      path: '/login',
      name: 'login',
      component: () => import('../views/login/LoginView.vue'),
      meta: { title: '登录', public: true },
    },
    {
      path: '/',
      redirect: '/home',
    },
    {
      path: '/home',
      name: 'home',
      component: () => import('../views/home/HomeView.vue'),
      meta: { title: '首页', public: true },
    },
    {
      path: '/dashboard',
      name: 'dashboard',
      component: () => import('../views/dashboard/DashboardView.vue'),
      meta: { title: '数据仪表盘' },
    },
    {
      path: '/provider',
      name: 'provider',
      component: () => import('../views/provider/ProviderManagementView.vue'),
      meta: {
        eyebrow: '提供商管理',
        title: '提供商管理',
        description: '统一管理接入通道和模型路由规则，在一个页面内完成提供商的完整配置。',
        tag: '提供商',
      },
    },
    // 旧路径兼容重定向
    {
      path: '/model-redirect',
      redirect: '/provider',
    },
    {
      path: '/model-config',
      name: 'model-config',
      component: () => import('../views/model-config/ModelConfigView.vue'),
      meta: {
        eyebrow: '模型配置',
        title: '模型配置',
        description:
          '配置 auto 智能路由规则和对外支持的模型列表，管理路由策略与 /v1/models 接口返回的模型。',
        tag: '模型',
      },
    },
    {
      path: '/api-key',
      name: 'api-key',
      component: () => import('../views/api-key/ApiKeyConfigView.vue'),
      meta: {
        eyebrow: 'API Key 管理',
        title: 'API Key 配置',
        description: '管理 API Key 的创建、状态、限额和过期时间，密钥创建后仅展示一次。',
        tag: '密钥',
      },
    },
    {
      path: '/request-log',
      name: 'request-log',
      component: () => import('../views/log/RequestLogView.vue'),
      meta: {
        eyebrow: '请求日志',
        title: '请求日志',
        description: '查看 API 请求的历史记录，支持按时间、协议、状态等条件筛选。',
        tag: '日志',
      },
    },
    {
      path: '/route-preview',
      name: 'route-preview',
      component: () => import('../views/route-preview/RoutePreviewView.vue'),
      meta: {
        eyebrow: '链路诊断',
        title: '路由预览与链路诊断',
        description: '纯只读预演任意请求的全链路路由决策、熔断状态、Key 池与 What-If 假设故障降级路径。',
        tag: '诊断',
      },
    },
    {
      path: '/playground',
      name: 'playground',
      component: () => import('../views/playground/PlaygroundView.vue'),
      meta: {
        eyebrow: '调试',
        title: 'Playground 调试台',
        description: '以真实网关链路试聊任意模型别名，查看命中的通道、模型与 Key，并一键打开全链路追踪。',
        tag: '调试',
      },
    },
    {
      path: '/operation-log',
      name: 'operation-log',
      component: () => import('../views/log/OperationLogView.vue'),
      meta: {
        eyebrow: '操作日志',
        title: '操作审计日志',
        description: '记录管理员对网关配置的写操作，支持按管理员、对象、结果与时间筛选。',
        tag: '日志',
      },
    },
    {
      path: '/system-monitor',
      name: 'system-monitor',
      component: () => import('../views/system-monitor/SystemMonitorView.vue'),
      meta: {
        eyebrow: '系统监控',
        title: '系统监控',
        description: '实时监控系统 CPU、内存、JVM、线程和连接池等运行时指标。',
        tag: '监控',
      },
    },
  ],
})

/**
 * 全局前置守卫
 *
 * - 首次进入先向后端探测：是否已初始化管理员、当前 Cookie 是否已登录
 * - 系统未初始化时，统一引导到登录页中的“首次创建管理员”态
 * - 已登录用户访问登录页时，重定向到仪表盘
 * - 未登录用户访问受保护路由时，重定向到登录页（携带 redirect 参数）
 */
router.beforeEach(async (to) => {
  const authStore = useAuthStore()

  try {
    await authStore.bootstrap()
  } catch {
    if (!to.meta.public) {
      return { path: '/login', query: { redirect: to.fullPath } }
    }
    return true
  }

  if (authStore.needsInitialization) {
    if (to.path !== '/login') {
      return { path: '/login', query: { redirect: to.fullPath } }
    }
    return true
  }

  if (to.path === '/login' && authStore.isAuthenticated) {
    return { path: '/dashboard' }
  }

  // public 路由（首页、登录页）未登录时直接放行，避免死循环
  if (to.meta.public) {
    return true
  }

  if (!authStore.isAuthenticated) {
    return { path: '/login', query: { redirect: to.fullPath } }
  }

  return true
})

export default router
