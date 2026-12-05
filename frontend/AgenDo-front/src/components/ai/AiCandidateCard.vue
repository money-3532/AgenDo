<script setup>
import { computed } from 'vue'
import { useAiStore } from '@/stores/ai'

const props = defineProps({
  index: { type: Number, required: true },
  disabled: { type: Boolean, default: false },
})

const ai = useAiStore()
const candidate = computed(() => ai.candidates[props.index])

const setSelected = (value) => {
  ai.candidates[props.index].selected = value
}
</script>

<template>
  <article v-if="candidate" class="step resource-form">
    <label><input type="checkbox" :checked="candidate.selected" :disabled="disabled" @change="setSelected($event.target.checked)" /> {{ candidate.label }}</label>
    <p v-if="candidate.source" class="step__summary">
      <span v-if="candidate.source.page">第 {{ candidate.source.page }} 页</span>
      <span v-if="candidate.source.paragraph">第 {{ candidate.source.paragraph }} 段</span>
      <span v-if="candidate.source.row">第 {{ candidate.source.row }} 行</span>
      {{ candidate.source.excerpt }}
    </p>
    <label v-for="field in candidate.fields" :key="field.key">
      {{ field.label }}
      <input v-if="field.kind === 'boolean'" v-model="field.value" type="checkbox" :disabled="!candidate.selected || disabled" />
      <textarea v-else-if="field.kind === 'json'" v-model="field.value" rows="2" :disabled="!candidate.selected || disabled"></textarea>
      <input v-else v-model="field.value" :disabled="!candidate.selected || disabled" />
    </label>
  </article>
</template>

<style scoped>
.step.resource-form {
  display: grid;
  align-items: start;
}

.step textarea {
  max-width: 100%;
  background: var(--color-bg-input);
  color: var(--color-text-primary);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-8);
}
</style>
