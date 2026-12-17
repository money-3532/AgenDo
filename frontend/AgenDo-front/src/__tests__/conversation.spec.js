import { describe, expect, it, vi } from 'vitest'
import { answerConversation, parseAgendaRequest, smallTalkReply } from '@/utils/conversation'

const TODAY = '2026-12-17'
const TOMORROW = '2026-12-18'

const event = (title, start, end, allDay = false) => ({
  id: `event:${title}`,
  type: 'event',
  title,
  detail: {
    start_at: `${TODAY}T${start}:00+08:00`,
    end_at: `${TODAY}T${end}:00+08:00`,
    is_all_day: allDay,
  },
})

const todo = (title, dueAt, deadlineTime) => ({
  id: `todo:${title}`,
  type: 'todo',
  title,
  completion_status: 'pending',
  detail: {
    due_at: dueAt,
    deadline: { date: TODAY, ...(deadlineTime ? { time: deadlineTime } : {}) },
  },
})

describe('AgenDo 自然对话', () => {
  it('直接回应问候，而不是提示无法识别操作', () => {
    const reply = smallTalkReply('你好')
    expect(reply).toContain('AgenDo')
    expect(reply).not.toContain('没有识别到')
  })

  it('解析“今天下午三点”并定位到 15:00', () => {
    const request = parseAgendaRequest('今天下午三点，我有什么事情要干吗', TODAY)
    expect(request).toMatchObject({ mode: 'agenda', from: TODAY, to: TODAY })
    expect(request.time).toMatchObject({ start: 15 * 60, end: 15 * 60 + 1, precise: true })
  })

  it('解析明天上午和全部待办', () => {
    expect(parseAgendaRequest('明天上午有什么安排', TODAY)).toMatchObject({
      mode: 'agenda',
      from: TOMORROW,
      to: TOMORROW,
      time: { start: 0, end: 12 * 60, precise: false },
    })
    expect(parseAgendaRequest('我有哪些待办', TODAY)).toMatchObject({
      mode: 'todos',
      from: null,
      to: null,
    })
  })

  it('不拦截创建、修改和整理待办等操作指令', () => {
    expect(parseAgendaRequest('帮我创建明天下午三点的会议', TODAY)).toBeNull()
    expect(parseAgendaRequest('把明天下午三点的会议改到四点', TODAY)).toBeNull()
    expect(parseAgendaRequest('请整理交稿待办', TODAY)).toBeNull()
  })

  it('用当前账号的日程数据回答下午三点有什么安排', async () => {
    const loadCalendar = vi.fn(async () => ({
      entries: [
        event('项目评审', '15:00', '16:00'),
        event('晨会', '09:00', '10:00'),
        todo('提交报告', `${TODAY}T15:00:00+08:00`, '15:00'),
        todo('整理资料', TODAY),
      ],
    }))
    const reply = await answerConversation('今天下午三点，我有什么事情要干吗', {
      todayKey: TODAY,
      loadCalendar,
    })
    expect(loadCalendar).toHaveBeenCalledWith({
      from: TODAY,
      to: TODAY,
      include_completed: false,
    })
    expect(reply).toContain('15:00')
    expect(reply).toContain('项目评审')
    expect(reply).toContain('提交报告')
    expect(reply).toContain('整理资料')
    expect(reply).toContain('晨会')
  })

  it('下午三点没有安排时明确说明', async () => {
    const reply = await answerConversation('今天下午三点我有什么事情', {
      todayKey: TODAY,
      loadCalendar: async () => ({ entries: [event('晨会', '09:00', '10:00')] }),
    })
    expect(reply).toContain('15:00 没有日程安排')
    expect(reply).toContain('晨会')
  })

  it('查看全部待办时读取待办数据', async () => {
    const loadTodos = vi.fn(async () => ({
      entries: [todo('提交报告', `${TODAY}T15:00:00+08:00`, '15:00')],
    }))
    const reply = await answerConversation('我有哪些待办', {
      todayKey: TODAY,
      loadTodos,
    })
    expect(loadTodos).toHaveBeenCalledWith({ include_completed: false })
    expect(reply).toContain('提交报告')
    expect(reply).toContain('15:00')
  })

  it('非对话类普通指令返回 null，交给后端分析', async () => {
    const reply = await answerConversation('帮我创建一个待办', { todayKey: TODAY })
    expect(reply).toBeNull()
  })
})
