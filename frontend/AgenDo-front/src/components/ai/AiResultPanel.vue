<script setup>
import { computed } from 'vue'
import { useAiStore } from '@/stores/ai'

const props = defineProps({
  taskData: { type: Object, default: null },
  loading: { type: Boolean, default: false },
})

const ai = useAiStore()
const phase = computed(() => props.taskData?.operation?.phase)
const canRetry = computed(() => props.taskData?.canRetry)
const undoAvailable = computed(() => props.taskData?.operation?.undoAvailable)
</script>

<template>
  <div v-if="phase" class="result-actions">
    <button
      v-if="phase === 'READY' || phase === 'DRAFT'"
      class="resource-button"
      type="button"
      :disabled="loading"
      @click="ai.editPlan"
    >修订预览</button>
    <button
      v-if="['RUNNING', 'RECONCILING', 'FINISHED'].includes(phase)"
      class="resource-button"
      type="button"
      :disabled="loading"
      @click="ai.openTask"
    >核对结果</button>
    <button
      v-if="canRetry"
      class="resource-button"
      type="button"
      :disabled="loading"
      @click="ai.retryPlan"
    >重试未完成步骤</button>
    <button
      v-if="undoAvailable"
      class="resource-button"
      type="button"
      :disabled="loading"
      @click="ai.previewUndo"
    >预览撤销</button>
  </div>
</template>

<style scoped>
.result-actions {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-8);
}
</style>
