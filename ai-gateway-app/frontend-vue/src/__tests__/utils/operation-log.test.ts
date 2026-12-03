import { describe, expect, it } from 'vitest'
import { AUDIT_ACTION_OPTIONS, formatAuditAction } from '../../utils/operation-log'

describe('审计动作可读化', () => {
  it('把 对象_动作 拆成「中文名 · 动作」', () => {
    expect(formatAuditAction('PROVIDER-CONFIG_DELETE')).toBe('提供商 · DELETE')
    expect(formatAuditAction('API-KEY-CONFIG_ADD')).toBe('API Key 配置 · ADD')
  })

  it('未知对象保留原始名称', () => {
    expect(formatAuditAction('FOO_BAR_UPDATE')).toBe('FOO_BAR · UPDATE')
  })

  it('没有下划线或为空时原样返回', () => {
    expect(formatAuditAction('LOGIN')).toBe('LOGIN')
    expect(formatAuditAction(null)).toBe('-')
  })

  it('筛选项都对应已知的对象前缀', () => {
    const knownTargets: Record<string, string> = {
      PROVIDER: 'PROVIDER-CONFIG',
      'API-KEY': 'API-KEY-CONFIG',
      'AUTO-ROUTE': 'AUTO-ROUTE-CONFIG',
    }
    for (const option of AUDIT_ACTION_OPTIONS) {
      const target = knownTargets[option.value] ?? option.value
      expect(formatAuditAction(`${target}_DELETE`)).toContain(option.label)
    }
  })
})
