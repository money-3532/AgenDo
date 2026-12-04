import { afterEach, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useAiStore } from '@/stores/ai'

afterEach(() => vi.unstubAllGlobals())

it('发送助手消息后展示正式分析接口提出的澄清问题', async () => {
  setActivePinia(createPinia())
  vi.stubGlobal('fetch', vi.fn(async (url, options) => {
    if (url.endsWith('/session')) return Response.json({ csrfToken: 'test' })
    expect(url).toBe('/api/v1/agent/analyze')
    expect(JSON.parse(options.body).prompt).toBe('请整理交稿待办')
    return Response.json({ kind: 'CLARIFICATION', questions: [{ id: 'q1', text: '哪一天交稿？' }], candidates: [] })
  }))
  const ai = useAiStore()
  await ai.send('请整理交稿待办')
  expect(ai.messages.at(-1)).toMatchObject({ role: 'ai', text: '哪一天交稿？' })
})
