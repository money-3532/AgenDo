<script setup>
import AppIcon from '@/components/ui/AppIcon.vue'
import { refKey } from '@/api'

const props = defineProps({
  step: { type: Object, required: true },
  highlighted: { type: Boolean, default: false },
})
defineEmits(['open-entry'])

const stepState = () => {
  if (props.step.status === 'SUCCEEDED') return 'done'
  if (props.step.status === 'RUNNING') return 'running'
  if (props.step.status === 'FAILED') return 'failed'
  if (props.step.status === 'UNKNOWN') return 'unknown'
  if (props.step.status === 'SKIPPED') return 'skipped'
  return props.step.statusLabel === '待你确认' ? 'waiting' : 'pending'
}

const iconOf = (state) => ({
  done: 'check',
  running: 'hourglass',
  failed: 'alert-triangle',
  unknown: 'alert-triangle',
  skipped: 'minus',
  waiting: 'alert-triangle',
  pending: 'dot',
}[state] || 'dot')

const targetKey = () => (props.step.output?.target ? refKey(props.step.output.target) : null)
</script>

<template>
  <article class="step" :class="[`step--${stepState()}`, { 'step--highlight': highlighted }]">
    <header class="step__head">
      <span class="step__icon">
        <AppIcon :name="iconOf(stepState())" :size="11" :stroke-width="2.4" />
      </span>
      <span class="step__name">{{ step.operation }}</span>
      <span class="step__state">{{ step.statusLabel }}</span>
      <span v-if="highlighted" class="step__updated">结果已更新</span>
    </header>

    <p v-if="step.tool" class="step__tool">调用工具：{{ step.tool }}</p>
    <p v-if="step.details?.target" class="step__summary">{{ step.details.target }}</p>
    <ul v-if="step.details?.lines.length" class="resource-list">
      <li v-for="line in step.details.lines" :key="line.label">
        <span>{{ line.label }} {{ line.before !== null ? line.before + ' → ' : '' }}{{ line.after }}</span>
      </li>
    </ul>
    <p v-if="step.output?.changed" class="step__summary">变更已提交</p>
    <p v-if="step.status === 'UNKNOWN' && step.evidence" class="step__summary">核实证据：{{ step.evidence }}</p>
    <p v-if="step.reason" class="step__reason">{{ step.reason }}</p>
    <button
      v-if="targetKey()"
      type="button"
      class="resource-button"
      @click="$emit('open-entry', targetKey())"
    >打开结果</button>
  </article>
</template>
