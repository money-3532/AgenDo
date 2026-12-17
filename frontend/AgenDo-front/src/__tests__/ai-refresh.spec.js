import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useAiStore } from '@/stores/ai'

beforeEach(() => setActivePinia(createPinia()))
afterEach(() => {
  // 清掉模块级定时器，避免跨用例残留
  const ai = useAiStore()
  ai.setHighlightedSteps([])
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

const seedTask = (ai, planId, stepStatuses) => {
  ai.currentPlan = { id: planId, instruction: '整理待办' }
  const opSteps = stepStatuses.map(([stepId, status]) => ({ stepId, status }))
  ai.task = {
    task: { id: planId, instruction: '整理待办' },
    operation: { id: planId, phase: 'FINISHED', planVersion: 1, fingerprint: 'f', steps: opSteps },
    steps: stepStatuses.map(([stepId, status]) => ({ id: stepId, status, statusLabel: status })),
    verified: false,
  }
}

const stubOperation = (planId, stepStatuses) => {
  vi.stubGlobal('fetch', vi.fn(async (url) => {
    if (url.endsWith(`/operations/${planId}`)) {
      return Response.json({
        id: planId, phase: 'FINISHED', planVersion: 1, fingerprint: 'f',
        steps: stepStatuses.map(([stepId, status]) => ({ stepId, status })),
      })
    }
    return Response.json({}, { status: 404 })
  }))
}

it('手动刷新结果后高亮状态发生变更的步骤，并提示更新数量', async () => {
  const ai = useAiStore()
  seedTask(ai, 'op1', [['s1', 'PENDING'], ['s2', 'PENDING']])
  stubOperation('op1', [['s1', 'SUCCEEDED'], ['s2', 'PENDING']])

  await ai.openTask()

  expect(ai.highlightedStepIds).toEqual(['s1'])
  expect(ai.verifyNotice).toMatchObject({ tone: 'success' })
  expect(ai.verifyNotice.text).toContain('1 个步骤结果有更新')
  expect(ai.task.steps.find(s => s.id === 's1').status).toBe('SUCCEEDED')
})

it('手动刷新无变化时不高亮，提示已是最新', async () => {
  const ai = useAiStore()
  seedTask(ai, 'op1', [['s1', 'SUCCEEDED']])
  stubOperation('op1', [['s1', 'SUCCEEDED']])

  await ai.openTask()

  expect(ai.highlightedStepIds).toEqual([])
  expect(ai.verifyNotice).toMatchObject({ tone: 'info' })
})

it('查看历史计划（跨计划）不触发步骤高亮', async () => {
  const ai = useAiStore()
  // 当前任务是 op-current，点开历史 op-old 属于跨计划只读视图
  seedTask(ai, 'op-current', [])
  vi.stubGlobal('fetch', vi.fn(async (url) => {
    if (url.endsWith('/operations/op-old')) {
      return Response.json({
        id: 'op-old', phase: 'FINISHED', planVersion: 1, fingerprint: 'f', instruction: 'old',
        steps: [{ stepId: 's1', status: 'SUCCEEDED' }],
      })
    }
    return Response.json({}, { status: 404 })
  }))

  await ai.openTask('op-old')

  expect(ai.historyViewId).toBe('op-old')
  expect(ai.highlightedStepIds).toEqual([])
})

it('高亮标记 5 秒后自动消退', () => {
  vi.useFakeTimers()
  try {
    const ai = useAiStore()
    ai.setHighlightedSteps(['s1', 's2'])
    expect(ai.highlightedStepIds).toEqual(['s1', 's2'])

    vi.advanceTimersByTime(4999)
    expect(ai.highlightedStepIds).toEqual(['s1', 's2'])

    vi.advanceTimersByTime(1)
    expect(ai.highlightedStepIds).toEqual([])
  } finally {
    vi.useRealTimers()
  }
})
