import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'

vi.mock('../../api/operation-log', () => ({
  fetchOperationLogPage: vi.fn(),
}))

import { fetchOperationLogPage } from '../../api/operation-log'
import OperationLogView from '../../views/log/OperationLogView.vue'

const fetchMock = vi.mocked(fetchOperationLogPage)

/** 最小化桩：只渲染默认插槽，表格把行数据渲染成可断言的文本 */
const stubs = {
  ConsoleLayout: { template: '<div><slot /></div>' },
  'el-input': { props: ['modelValue'], emits: ['update:modelValue'], template: '<input />' },
  'el-select': { template: '<div><slot /></div>' },
  'el-option': { template: '<div />' },
  'el-date-picker': { template: '<div />' },
  'el-button': { template: '<button><slot /></button>' },
  'el-tooltip': { template: '<span><slot /></span>' },
  'el-pagination': { template: '<div />' },
  'el-table': {
    props: ['data'],
    template: `
      <div class="stub-table">
        <div v-for="row in data" :key="row.id" class="stub-row">{{ row.adminUsername }}|{{ row.action }}|{{ row.success }}</div>
        <slot name="empty" />
      </div>
    `,
  },
  'el-table-column': { template: '<div><slot /></div>' },
}

function mountView() {
  return mount(OperationLogView, {
    global: {
      stubs,
      directives: { loading: {} },
    },
  })
}

describe('操作审计日志页面', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    fetchMock.mockResolvedValue({ list: [], total: 0, page: 1, pageSize: 20 })
  })

  it('挂载时按默认分页加载', async () => {
    mountView()
    await flushPromises()

    expect(fetchMock).toHaveBeenCalledTimes(1)
    const body = fetchMock.mock.calls[0][0]
    expect(body.page).toBe(1)
    expect(body.pageSize).toBe(20)
    expect(body.adminUsername).toBeUndefined()
  })

  it('切换「失败」筛选时重置到第一页并携带 success=false', async () => {
    const wrapper = mountView()
    await flushPromises()

    const buttons = wrapper.findAll('button')
    await buttons.find((b) => b.text() === '失败')!.trigger('click')
    await flushPromises()

    const body = fetchMock.mock.calls.at(-1)![0]
    expect(body.page).toBe(1)
    expect(body.success).toBe(false)
  })

  it('加载失败时展示错误态并可重新加载', async () => {
    fetchMock.mockRejectedValueOnce(new Error('network'))
    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.text()).toContain('加载失败')

    await wrapper.findAll('button').find((b) => b.text() === '重新加载')!.trigger('click')
    await flushPromises()
    expect(fetchMock).toHaveBeenCalledTimes(2)
  })
})
