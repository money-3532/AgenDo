import { afterEach, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useAiStore } from '@/stores/ai'
import { TODAY_KEY } from '@/utils/date'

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

it('问候直接在本地回复，不调用操作分析接口', async () => {
  setActivePinia(createPinia())
  const fetchMock = vi.fn()
  vi.stubGlobal('fetch', fetchMock)
  const ai = useAiStore()
  await ai.send('你好')
  expect(fetchMock).not.toHaveBeenCalled()
  expect(ai.messages.at(-1)).toMatchObject({ role: 'ai' })
  expect(ai.messages.at(-1).text).toContain('AgenDo')
  expect(ai.messages.at(-1).text).not.toContain('没有识别到')
  expect(ai.thinking).toBe(false)
})

it('用日历接口数据回答今天下午三点有什么事情', async () => {
  setActivePinia(createPinia())
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url) => {
      if (url.startsWith('/api/v1/calendar/occurrences')) {
        return Response.json({
          items: [
            {
              id: '1',
              revision: '1',
              title: '项目评审',
              date: TODAY_KEY,
              startTime: '15:00',
              endTime: '16:00',
              allDay: false,
              description: '',
              reminder: { type: 'NONE' },
              recurrence: null,
            },
          ],
          nextCursor: null,
        })
      }
      if (url.startsWith('/api/v1/todos')) return Response.json({ items: [], nextCursor: null })
      throw new Error('unexpected request: ' + url)
    }),
  )
  const ai = useAiStore()
  await ai.send('今天下午三点，我有什么事情要干吗')
  expect(ai.messages.at(-1).text).toContain('项目评审')
  expect(ai.messages.at(-1).text).toContain('15:00')
})

it('生成候选前展示模型对批量处理范围的说明', async () => {
  setActivePinia(createPinia())
  vi.stubGlobal('fetch', vi.fn(async (url) => {
    if (url.endsWith('/session')) return Response.json({ csrfToken: 'test' })
    if (url.endsWith('/agent/analyze')) {
      return Response.json({
        kind: 'CANDIDATES',
        analysisText: '已为全部 7 项未完成待办生成候选操作。',
        candidates: [{
          clientId: 'todo-11',
          action: 'TODO_UPDATE',
          draft: { id: '11', revision: '1', changes: { priority: 'IMPORTANT' } },
        }],
      })
    }
    throw new Error('unexpected request: ' + url)
  }))
  const ai = useAiStore()
  await ai.send('把未完成的作业待办全部调到下周一')
  expect(ai.messages.at(-2)).toMatchObject({
    role: 'ai',
    text: '已为全部 7 项未完成待办生成候选操作。',
  })
  expect(ai.messages.at(-1)).toMatchObject({
    role: 'ai',
    text: '已整理候选操作，可逐项核对后预览。',
  })
  expect(ai.candidates).toHaveLength(1)
})

it('展示操作分析接口返回的自然语言 message', async () => {
  setActivePinia(createPinia())
  const requests = []
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url) => {
      requests.push(url)
      if (url.endsWith('/session')) return Response.json({ csrfToken: 'test' })
      if (url.endsWith('/agent/analyze')) {
        return Response.json({
          kind: 'NO_ACTION',
          candidates: [],
          questions: [],
          message: '你好，我能帮你查看日程、待办和笔记。',
        })
      }
      throw new Error('unexpected request: ' + url)
    }),
  )
  const ai = useAiStore()
  await ai.send('今天天气怎么样')
  expect(ai.messages.at(-1)).toMatchObject({
    role: 'ai',
    text: '你好，我能帮你查看日程、待办和笔记。',
  })
  expect(requests).toContain('/api/v1/agent/analyze')
})
