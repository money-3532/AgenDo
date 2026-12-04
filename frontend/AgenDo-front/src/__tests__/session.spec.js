import { afterEach, expect, it, vi } from 'vitest'
import { getCurrentUser, login } from '@/api'

afterEach(() => vi.unstubAllGlobals())

it('提交已绑定手机号登录时只发送手机号和密码', async () => {
  const fetch = vi.fn(async () => Response.json({ user: { id: '1', username: 'alex' }, csrfToken: 'token' }))
  vi.stubGlobal('fetch', fetch)
  await login({ identifier: '13800138000', method: 'phone', password: 'synthetic123' })
  expect(JSON.parse(fetch.mock.calls[0][1].body)).toEqual({ phone: '13800138000', password: 'synthetic123' })
})

it('用服务端账号会话登录并读取当前账号', async () => {
  const fetch = vi.fn(async () => Response.json({
    user: { id: '42', username: 'phase01_a' },
    csrfToken: 'test-token',
  }))
  vi.stubGlobal('fetch', fetch)

  await login({ email: 'phase01_a', password: 'test-password' })
  await expect(getCurrentUser()).resolves.toMatchObject({ id: '42', name: 'phase01_a' })
  expect(fetch).toHaveBeenNthCalledWith(1, '/api/v1/session', expect.objectContaining({
    credentials: 'same-origin',
    method: 'POST',
    body: '{"username":"phase01_a","password":"test-password"}',
  }))
})
