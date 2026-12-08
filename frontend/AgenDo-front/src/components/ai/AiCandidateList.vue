<script setup>
import { computed } from 'vue'
import { useAiStore } from '@/stores/ai'
import AiCandidateCard from './AiCandidateCard.vue'

defineProps({ loading: { type: Boolean, default: false } })

const ai = useAiStore()
const selectedCount = computed(() => ai.candidates.filter((candidate) => candidate.selected).length)
</script>

<template>
  <section class="plan">
    <header class="plan__head">
      <h3 class="plan__title">核对候选操作</h3>
      <span class="plan__note">已选 {{ selectedCount }} / {{ ai.candidates.length }}</span>
    </header>

    <AiCandidateCard
      v-for="(candidate, index) in ai.candidates"
      :key="candidate.stepId"
      :index="index"
      :disabled="loading"
    />

    <button
      type="button"
      class="ai-confirm"
      :disabled="loading || !selectedCount"
      @click="ai.previewPlan"
    >预览选中的操作</button>
  </section>
</template>
