<script setup>
import { useAiStore } from '@/stores/ai'
import AiCandidateCard from './AiCandidateCard.vue'

defineProps({ loading: { type: Boolean, default: false } })

const ai = useAiStore()
</script>

<template>
  <section class="plan">
    <header class="plan__head"><h3 class="plan__title">核对候选操作</h3></header>
    <AiCandidateCard
      v-for="(candidate, index) in ai.candidates"
      :key="candidate.stepId"
      :index="index"
      :disabled="loading"
    />
    <button type="button" class="ai-confirm" :disabled="loading" @click="ai.previewPlan">预览选中的操作</button>
  </section>
</template>
