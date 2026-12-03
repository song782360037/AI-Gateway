import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('../../utils/request', () => ({
  default: { post: vi.fn(), get: vi.fn() },
}))

import request from '../../utils/request'
import { deleteProvider } from '../../api/provider-config'

describe('提供商删除 API', () => {
  beforeEach(() => vi.clearAllMocks())

  it('默认级联删除路由规则', async () => {
    vi.mocked(request.post).mockResolvedValue(undefined)

    await deleteProvider(7)

    expect(request.post).toHaveBeenCalledWith('/admin/provider-config/delete/7?cascadeRoutes=true')
  })

  it('显式关闭级联时传递 cascadeRoutes=false', async () => {
    vi.mocked(request.post).mockResolvedValue(undefined)

    await deleteProvider(7, false)

    expect(request.post).toHaveBeenCalledWith('/admin/provider-config/delete/7?cascadeRoutes=false')
  })
})
