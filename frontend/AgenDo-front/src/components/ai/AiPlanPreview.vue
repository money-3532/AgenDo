<script setup>
import AiStepItem from './AiStepItem.vue'
import { useAiStore } from '@/stores/ai'

defineProps({ steps: { type: Array, default: () => [] } })
defineEmits(['open-entry'])

const ai = useAiStore()
// 手动「刷新结果」后，状态发生变更的步骤会短暂高亮
const isHighlighted = (id) => ai.highlightedStepIds.includes(id)
</script>

<template>
  <section class="plan">
    <header class="plan__head">
      <h3 class="plan__title">执行计划</h3>
      <span class="plan__note">共 {{ steps.length }} 步，按顺序执行</span>
    </header>

    <AiStepItem
      v-for="step in steps"
      :key="step.id"
      :step="step"
      :highlighted="isHighlighted(step.id)"
      @open-entry="id => $emit('open-entry', id)"
    />
  </section>
</template>
