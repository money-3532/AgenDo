<script setup>
import { computed } from 'vue'
import AppIcon from '@/components/ui/AppIcon.vue'
import { useAiStore } from '@/stores/ai'

const props = defineProps({
  taskData: { type: Object, default: null },
  loading: { type: Boolean, default: false },
})

const ai = useAiStore()
const phase = computed(() => props.taskData?.operation?.phase)
const canRetry = computed(() => props.taskData?.canRetry)
const undoAvailable = computed(() => props.taskData?.operation?.undoAvailable)
// openTask 走 withTaskRequest，taskLoading 即为刷新请求进行中
const refreshing = computed(() => ai.taskLoading)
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
      class="resource-button result-actions__refresh"
      type="button"
      :disabled="loading || refreshing"
      @click="ai.openTask"
    >
      <span class="result-actions__icon" :class="{ 'result-actions__spin': refreshing }">
        <AppIcon name="refresh-cw" :size="11" />
      </span>
      刷新结果
    </button>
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
  align-items: center;
  gap: var(--space-8);
}

.result-actions__refresh {
  display: inline-flex;
  align-items: center;
  gap: var(--space-4);
}

.result-actions__icon {
  display: inline-flex;
  line-height: 0;
}

.result-actions__spin {
  animation: result-spin 0.8s linear infinite;
}

@keyframes result-spin {
  to { transform: rotate(360deg); }
}
</style>
