import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('../../utils/request', () => ({
  default: { post: vi.fn(), get: vi.fn() },
}))

import request from '../../utils/request'
import { fetchOperationLogPage } from '../../api/operation-log'

describe('操作审计日志 API', () => {
  beforeEach(() => vi.clearAllMocks())

  it('按分页参数请求 /admin/operation-log/list', async () => {
    vi.mocked(request.post).mockResolvedValue({ list: [], total: 0, page: 1, pageSize: 20 })
    const body = { page: 1, pageSize: 20, success: false, action: 'PROVIDER' }

    await fetchOperationLogPage(body)

    expect(request.post).toHaveBeenCalledWith('/admin/operation-log/list', body)
  })
})
