<script setup>
import AppIcon from '@/components/ui/AppIcon.vue'
import { refKey } from '@/api'

defineProps({ step: { type: Object, required: true } })
defineEmits(['open-entry'])

const stepState = (step) => {
  if (step.status === 'SUCCEEDED') return 'done'
  if (step.statusLabel === '待你确认') return 'waiting'
  return 'pending'
}
</script>

<template>
  <article class="step" :class="`step--${stepState(step)}`">
    <header class="step__head">
      <span class="step__icon">
        <AppIcon
          :name="stepState(step) === 'waiting' ? 'alert-triangle' : 'check'"
          :size="11"
          :stroke-width="2.4"
        />
      </span>
      <span class="step__name">{{ step.operation }}</span>
      <span class="step__state">
        {{ step.statusLabel }}
      </span>
    </header>
    <p v-if="step.tool" class="step__tool">调用工具：{{ step.tool }}</p>
    <p v-if="step.details?.target" class="step__summary">{{ step.details.target }}</p>
    <ul v-if="step.details?.lines.length" class="resource-list">
      <li v-for="line in step.details.lines" :key="line.label">
        <span>{{ line.label }} {{ line.before !== null ? line.before + ' → ' : '' }}{{ line.after }}</span>
      </li>
    </ul>
    <button
      v-if="step.output?.target && refKey(step.output.target)"
      type="button"
      class="resource-button"
      @click="$emit('open-entry', refKey(step.output.target))"
    >打开结果</button>
    <p v-if="step.summary" class="step__summary">{{ step.summary }}</p>
  </article>
</template>
