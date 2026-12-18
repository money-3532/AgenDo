<script setup>
import AiStepItem from './AiStepItem.vue'

defineProps({ steps: { type: Array, default: () => [] } })
defineEmits(['open-entry'])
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
      @open-entry="id => $emit('open-entry', id)"
    />
  </section>
</template>
