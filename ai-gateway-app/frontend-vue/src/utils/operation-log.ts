/** 审计对象类型 → 中文名称，用于动作可读化与筛选下拉 */
export const AUDIT_TARGET_LABELS: Record<string, string> = {
  'PROVIDER-CONFIG': '提供商',
  'PROVIDER-API-KEY': '提供商 API Key',
  'MODEL-REDIRECT': '路由规则',
  'API-KEY-CONFIG': 'API Key 配置',
  'AUTO-ROUTE': 'Auto 路由',
  'AUTO-ROUTE-CONFIG': 'Auto 路由',
  'SUPPORTED-MODEL': '支持的模型',
  'GLOBAL-CONFIG': '全局配置',
  'RUNTIME-CONFIG': '运行时配置',
  ADMIN: '管理员账号',
}

/** 筛选下拉选项（按对象前缀匹配动作） */
export const AUDIT_ACTION_OPTIONS = [
  { label: '提供商', value: 'PROVIDER' },
  { label: '路由规则', value: 'MODEL-REDIRECT' },
  { label: 'API Key 配置', value: 'API-KEY' },
  { label: 'Auto 路由', value: 'AUTO-ROUTE' },
  { label: '支持的模型', value: 'SUPPORTED-MODEL' },
  { label: '管理员账号', value: 'ADMIN' },
]

/**
 * 把规范化动作拆成「对象 · 动作」便于阅读。
 * 例：PROVIDER-CONFIG_DELETE → 提供商 · DELETE；LOGIN（无下划线）原样返回。
 */
export function formatAuditAction(action?: string | null): string {
  if (!action) return '-'
  const separator = action.lastIndexOf('_')
  if (separator < 0) return action
  const target = action.slice(0, separator)
  const verb = action.slice(separator + 1)
  return `${AUDIT_TARGET_LABELS[target] ?? target} · ${verb}`
}
