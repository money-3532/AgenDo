import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'

// 隔离存储层与工作区 store，仅测会话切换/新建/删除的状态与竞态逻辑
const chatHistory = vi.hoisted(() => ({
  listSessions: vi.fn(),
  readSession: vi.fn(),
  writeSession: vi.fn(),
  updateSessionMeta: vi.fn(),
  deleteSessionRecord: vi.fn(),
}))
vi.mock('@/stores/chatHistory', () => chatHistory)

const workspace = vi.hoisted(() => ({ user: { id: 'u1' }, showToast: vi.fn() }))
vi.mock('@/stores/workspace', () => ({ useWorkspaceStore: () => workspace }))
vi.mock('@/stores/calendar', () => ({ useCalendarStore: () => ({ refreshAfterMutation: vi.fn() }) }))

import { useAiStore } from '@/stores/ai'

beforeEach(() => {
  setActivePinia(createPinia())
  vi.stubGlobal('indexedDB', {})
  vi.stubGlobal('crypto', { randomUUID: () => 'uuid-' + Math.random().toString(36).slice(2) })
  Object.values(chatHistory).forEach((fn) => fn.mockReset())
  chatHistory.deleteSessionRecord.mockResolvedValue(undefined)
  chatHistory.readSession.mockResolvedValue({ messages: [], plan: null })
  chatHistory.writeSession.mockImplementation(async (account, session) => ({ ...session }))
})

afterEach(() => {
  vi.unstubAllGlobals()
  vi.clearAllMocks()
})

it('删除当前唯一会话时不会把已删除会话写回库（死回复活）', async () => {
  const ai = useAiStore()
  ai.historyAccount = 'u1'
  ai.activeSessionId = 's1'
  ai.sessions = [{ id: 's1', title: 'A', createdAt: 1, updatedAt: 1 }]

  await ai.deleteSession('s1')

  const writtenIds = chatHistory.writeSession.mock.calls.map(([, session]) => session.id)
  expect(writtenIds).not.toContain('s1')
  expect(ai.activeSessionId).not.toBe('s1')
})

it('快速切换两条会话时仅最后一次读取结果生效', async () => {
  const ai = useAiStore()
  ai.historyAccount = 'u1'
  ai.activeSessionId = 's0'
  ai.sessions = [{ id: 's0' }, { id: 's1' }, { id: 's2' }]

  // 控制解析顺序：s2 先返回，s1 后返回；没有令牌守卫时 s1 会覆盖 s2
  const resolvers = {}
  chatHistory.readSession.mockImplementation((id) => new Promise((resolve) => {
    resolvers[id] = () => resolve(id === 's1'
      ? { messages: [{ role: 'user', text: 'ONE', id: 1 }], plan: null }
      : { messages: [{ role: 'user', text: 'TWO', id: 1 }], plan: null })
  }))

  const p1 = ai.switchSession('s1')
  const p2 = ai.switchSession('s2')
  resolvers.s2()
  await Promise.resolve()
  resolvers.s1()
  await Promise.all([p1, p2])

  expect(ai.activeSessionId).toBe('s2')
  expect(ai.messages[0].text).toBe('TWO')
})

it('快速连点新建对话只创建一条空白会话（含完成后冷却）', async () => {
  const ai = useAiStore()
  ai.historyAccount = 'u1'
  ai.activeSessionId = 's0'
  ai.sessions = [{ id: 's0', title: '旧对话', createdAt: 1, updatedAt: 1 }]

  // 模拟真实快速连点：第一次已落库完成，第二次紧接着点——应被冷却拦截而非再建一条
  await ai.newSession()
  await ai.newSession()
  // newSession 内的 persistChat 是 fire-and-forget，等微任务刷完再断言
  await new Promise((resolve) => setTimeout(resolve, 0))

  const newWrites = chatHistory.writeSession.mock.calls.filter(([, session]) => session.id !== 's0')
  expect(newWrites).toHaveLength(1)
  expect(ai.sessions).toHaveLength(2)
})
