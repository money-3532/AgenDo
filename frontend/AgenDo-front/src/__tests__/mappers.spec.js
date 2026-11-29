import { describe, expect, it } from 'vitest'
import {
  PRIORITY_FROM_API,
  PRIORITY_TO_API,
  actionFromCompleted,
  eventFromView,
  eventToView,
  noteFromView,
  noteToView,
  sessionToUser,
  todoFromView,
  todoToView,
} from '../api/mappers'

const NOW = '2026-11-29T10:00:00+08:00'
const options = { now: NOW }

const todoEntry = {
  id: 'entry-2',
  type: 'todo',
  title: '梳理项目目标',
  description: '拆到每周行动项',
  completion_status: 'pending',
  version: 2,
}

const eventEntry = {
  id: 'entry-1',
  type: 'event',
  title: '月度计划会',
  description: '确认关键里程碑',
  version: 1,
}

describe('待办映射', () => {
  it('视图模型转 DTO：时刻截止、优先级与状态', () => {
    const dto = todoFromView(todoEntry, { due_at: '2026-11-13T18:00:00+08:00', priority: 'later' })

    expect(dto.revision).toBe('2')
    expect(dto.deadline).toEqual({ type: 'DATETIME', date: '2026-11-13', time: '18:00' })
    expect(dto.priority).toBe('DEFERABLE')
    expect(dto.status).toBe('OPEN')
    expect(dto.description).toBe('拆到每周行动项')
  })

  it('视图模型转 DTO：00:00 视为仅日期截止', () => {
    const dto = todoFromView(todoEntry, { due_at: '2026-11-25T00:00:00+08:00', priority: 'normal' })

    expect(dto.deadline).toEqual({ type: 'DATE', date: '2026-11-25' })
  })

  it('DTO 转视图模型：完成状态、截止还原与优先级回写', () => {
    const view = todoToView(
      {
        id: '101',
        revision: '3',
        title: '提交报告',
        description: null,
        deadline: { type: 'DATE', date: '2026-11-25' },
        priority: 'URGENT',
        status: 'COMPLETED',
        displayStatus: 'COMPLETED',
      },
      options,
    )

    expect(view.entry.completion_status).toBe('completed')
    expect(view.entry.description).toBe('')
    expect(view.todo_detail.due_at).toBe('2026-11-25T00:00:00+08:00')
    expect(view.todo_detail.priority).toBe('urgent')
    expect(view.todo_detail.completed_at).toBe(NOW)
  })
})

describe('日程映射', () => {
  it('视图模型转 DTO：拆出业务日与时刻', () => {
    const dto = eventFromView(eventEntry, {
      start_at: '2026-11-12T09:30:00+08:00',
      end_at: '2026-11-12T10:30:00+08:00',
      is_all_day: false,
      reminder_minutes: 15,
    })

    expect(dto.date).toBe('2026-11-12')
    expect(dto.allDay).toBe(false)
    expect(dto.startTime).toBe('09:30')
    expect(dto.endTime).toBe('10:30')
    expect(dto.reminder).toEqual({ type: 'BEFORE_MINUTES', value: 15 })
  })

  it('视图模型转 DTO：全天日程不保留时刻', () => {
    const dto = eventFromView(eventEntry, {
      start_at: '2026-12-01T00:00:00+08:00',
      end_at: '2026-12-01T23:59:00+08:00',
      is_all_day: true,
      reminder_minutes: null,
    })

    expect(dto.allDay).toBe(true)
    expect(dto.startTime).toBeNull()
    expect(dto.endTime).toBeNull()
    expect(dto.reminder).toEqual({ type: 'NONE' })
  })

  it('DTO 转视图模型：拼回 ISO 时间并保留重复规则', () => {
    const view = eventToView(
      {
        id: '201',
        revision: '1',
        title: '晨会',
        date: '2026-12-01',
        allDay: false,
        startTime: '09:00',
        endTime: '09:30',
        recurrence: { type: 'WEEKLY', weekdays: [1, 3] },
        reminder: { type: 'NONE' },
      },
      options,
    )

    expect(view.calendar_event_detail.start_at).toBe('2026-12-01T09:00:00+08:00')
    expect(view.calendar_event_detail.end_at).toBe('2026-12-01T09:30:00+08:00')
    expect(view.calendar_event_detail.recurrence_rule).toBe('FREQ=WEEKLY;BYDAY=1,3')
  })
})

describe('笔记映射', () => {
  const blocks = [
    { block_type: 'heading', content: '访谈要点', checked: null },
    { block_type: 'text', content: '核心诉求集中在快速录入。', checked: null },
    { block_type: 'todo', content: '整理访谈原话', checked: true },
  ]

  it('视图模型转 DTO：块类型降级为 Node', () => {
    const dto = noteFromView({ id: 'entry-3', title: '访谈', version: 1 }, blocks)

    expect(dto.body).toHaveLength(3)
    expect(dto.body[0]).toEqual({ type: 'PARAGRAPH', runs: [{ text: '访谈要点', marks: ['BOLD'] }] })
    expect(dto.body[2]).toEqual({
      type: 'CHECKLIST',
      items: [{ runs: [{ text: '整理访谈原话' }], checked: true }],
    })
  })

  it('DTO 转视图模型：拆回块并拼接纯文本', () => {
    const view = noteToView(
      {
        id: '301',
        revision: '2',
        title: '比赛准备',
        body: [
          { type: 'PARAGRAPH', runs: [{ text: '标题', marks: ['BOLD'] }] },
          { type: 'CHECKLIST', items: [{ runs: [{ text: '打印材料' }], checked: false }] },
        ],
      },
      options,
    )

    expect(view.blocks.map((block) => block.block_type)).toEqual(['heading', 'todo'])
    expect(view.blocks[1].checked).toBe(false)
    expect(view.note_detail.content_text).toBe('标题\n打印材料')
    expect(view.entry.description).toBe('标题\n打印材料')
  })
})

describe('辅助映射', () => {
  it('优先级双表互为逆映射', () => {
    for (const [viewValue, apiValue] of Object.entries(PRIORITY_TO_API)) {
      expect(PRIORITY_FROM_API[apiValue]).toBe(viewValue)
    }
  })

  it('完成状态转状态机动作', () => {
    expect(actionFromCompleted(true)).toBe('COMPLETE')
    expect(actionFromCompleted(false)).toBe('REOPEN')
  })

  it('会话转用户视图', () => {
    expect(sessionToUser({ user: { id: 1, username: 'demo_user' } })).toEqual({
      id: '1',
      name: 'demo_user',
      short_name: 'd',
      workspace: '',
      email: '',
    })
  })
})
