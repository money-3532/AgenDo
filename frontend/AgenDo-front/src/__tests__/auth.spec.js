import { beforeEach, describe, expect, it } from 'vitest'
import { mockRequest } from '@/api/mock/server'

const fetchSession = () => mockRequest('/session')
const login = body => mockRequest('/session', { method: 'POST', body, login: true })
const logout = () => mockRequest('/session', { method: 'DELETE' })

describe('会话（mock 模式）', () => {
  beforeEach(() => {
    localStorage.clear()
  })

  it('未登录时恢复会话失败', async () => {
    await expect(fetchSession()).rejects.toThrow('未登录')
  })

  it('登录返回 user / csrfToken / expiresAt，且不再返回 token', async () => {
    const session = await login({ username: 'zhangsan', password: 'secret' })
    expect(session.user.id).toBeTruthy()
    expect(session.csrfToken).toBe('mock-csrf-token')
    expect(new Date(session.expiresAt).getTime()).toBeGreaterThan(Date.now())
    expect(session.token).toBeUndefined()
  })

  it('登录后可恢复会话（模拟刷新）', async () => {
    const logged = await login({ username: 'zhangsan', password: 'secret' })
    const restored = await fetchSession()
    expect(restored.user.id).toBe(logged.user.id)
    expect(restored.csrfToken).toBe('mock-csrf-token')
  })

  it('登出后会话失效', async () => {
    await login({ username: 'zhangsan', password: 'secret' })
    await logout()
    await expect(fetchSession()).rejects.toThrow('未登录')
  })

  it('缺少账号或密码时拒绝', async () => {
    await expect(login({ username: '', password: 'secret' })).rejects.toThrow('请输入登录名和密码')
    await expect(login({ username: 'zhangsan', password: '' })).rejects.toThrow('请输入登录名和密码')
  })
})
