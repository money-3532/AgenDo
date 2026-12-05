<script setup>
import { useAiStore } from '@/stores/ai'

defineProps({ loading: { type: Boolean, default: false } })

const ai = useAiStore()
</script>

<template>
  <section v-if="ai.undoDraft" class="plan">
    <header class="plan__head"><h3 class="plan__title">撤销范围</h3></header>
    <p v-if="!ai.undoDraft.steps.length">当前没有可撤销的步骤</p>
    <ul class="resource-list">
      <li v-for="step in ai.undoDraft.steps" :key="step.stepId">{{ step.summary }}</li>
      <li v-for="(item, index) in ai.undoDraft.conflicts" :key="'conflict-' + index">{{ item.message }}</li>
    </ul>
    <button class="resource-button" type="button" :disabled="loading" @click="ai.undoDraft = null">取消</button>
    <button class="resource-button resource-button--primary" type="button" :disabled="loading || !ai.undoDraft.steps.length" @click="ai.confirmUndo">确认撤销</button>
  </section>
</template>
