import { mount } from '@vue/test-utils'
import { expect, it } from 'vitest'
import AiConversation from '@/components/ai/AiConversation.vue'

it('多项匹配澄清提供直接回复“全部”的入口', async () => {
  const wrapper = mount(AiConversation, {
    props: {
      messages: [{ id: 1, role: 'ai', text: '找到 2 项匹配结果。' }],
      questions: [{ id: 'q1', text: '找到 2 项匹配结果。请选择一项，或回复“全部”一并处理：' }],
    },
  })

  const button = wrapper.get('.questions__reply')
  expect(button.text()).toBe('全部处理')
  await button.trigger('click')
  expect(wrapper.emitted('send')).toEqual([['全部']])
})

it('普通澄清不显示“全部处理”', () => {
  const wrapper = mount(AiConversation, {
    props: {
      messages: [],
      questions: [{ id: 'q1', text: '提交报告的截止日期是什么？' }],
    },
  })

  expect(wrapper.find('.questions__reply').exists()).toBe(false)
})
