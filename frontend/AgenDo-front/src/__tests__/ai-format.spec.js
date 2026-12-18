import { describe, expect, it } from 'vitest'
import { formatValue, formatFieldValue, formatDisplayText } from '../stores/ai'

describe('formatValue 自然语言翻译', () => {
  it('截止时间：DATETIME 带时分，DATE 不带', () => {
    expect(formatValue('deadline', { type: 'DATETIME', date: '2026-12-21', time: '18:00' })).toBe('12月21日 18:00')
    expect(formatValue('deadline', { type: 'DATE', date: '2026-12-21' })).toBe('12月21日')
  })

  it('优先级 / 修改范围 / 状态操作 映射到中文标签', () => {
    expect(formatValue('priority', 'IMPORTANT')).toBe('重要')
    expect(formatValue('scope', 'THIS_AND_FOLLOWING')).toBe('本次及以后')
    expect(formatValue('action', 'COMPLETE')).toBe('完成')
  })

  it('提醒：提前 N 分钟 / 不提醒 / 已开启 / 准时', () => {
    expect(formatValue('reminder', { type: 'BEFORE_MINUTES', value: 15 })).toBe('提前15分钟')
    expect(formatValue('reminder', { type: 'NONE' })).toBe('不提醒')
    expect(formatValue('reminder', { mode: 'ENABLED' })).toBe('已开启提醒')
    expect(formatValue('reminder', { type: 'AT_TIME' })).toBe('准时提醒')
  })

  it('重复：每天 / 每周指定周几 / 每月某日 / 不重复', () => {
    expect(formatValue('recurrence', { type: 'DAILY' })).toBe('每天')
    expect(formatValue('recurrence', { type: 'WEEKLY', weekdays: [1, 3, 5] })).toBe('每周 周一、周三、周五')
    expect(formatValue('recurrence', { type: 'MONTHLY', dayOfMonth: 21 })).toBe('每月21日')
    expect(formatValue('recurrence', null)).toBe('不重复')
  })

  it('通用对象：按字段标签拼接，不再出现原始 JSON', () => {
    const result = formatValue('changes', {
      deadline: { type: 'DATETIME', date: '2026-12-21', time: '18:00' },
      priority: 'URGENT',
    })
    expect(result).toBe('截止：12月21日 18:00；优先级：紧急')
    expect(result).not.toContain('{')
  })

  it('空值与布尔值兜底', () => {
    expect(formatValue('description', null)).toBe('无')
    expect(formatValue('allDay', true)).toBe('是')
    expect(formatValue('allDay', false)).toBe('否')
  })

  it('字符串化的 JSON 也能翻译成人话', () => {
    expect(formatValue('deadline', '{"type":"DATETIME","date":"2026-12-20","time":"19:00"}')).toBe('12月20日 19:00')
    expect(formatValue('deadline', '{"type":"DATE","date":"2026-12-20"}')).toBe('12月20日')
    expect(formatValue('reminder', '{"type":"BEFORE_MINUTES","value":15}')).toBe('提前15分钟')
    expect(formatValue('priority', 'URGENT')).toBe('紧急')
  })
})

describe('formatDisplayText 执行计划详情兜底', () => {
  it('旧历史快照里的 JSON 字符串按中文标签翻译', () => {
    expect(formatDisplayText('截止', '{"type":"DATETIME","date":"2026-12-20","time":"19:00"}')).toBe('12月20日 19:00')
  })

  it('已翻译好的自然语言原样返回', () => {
    expect(formatDisplayText('截止', '12月20日 19:00')).toBe('12月20日 19:00')
    expect(formatDisplayText('优先级', '紧急')).toBe('紧急')
  })
})

describe('formatFieldValue 候选字段', () => {
  it('解析 kind=json 的字符串后再翻译', () => {
    const field = {
      key: 'changes',
      kind: 'json',
      value: '{"deadline":{"type":"DATETIME","date":"2026-12-21","time":"18:00"}}',
    }
    expect(formatFieldValue(field)).toBe('截止：12月21日 18:00')
  })

  it('非法 JSON 不抛错，原样展示字符串', () => {
    const field = { key: 'changes', kind: 'json', value: 'not-json' }
    expect(() => formatFieldValue(field)).not.toThrow()
    expect(formatFieldValue(field)).toBe('not-json')
  })

  it('非 json 字段直接翻译', () => {
    expect(formatFieldValue({ key: 'priority', kind: 'text', value: 'URGENT' })).toBe('紧急')
  })
})
