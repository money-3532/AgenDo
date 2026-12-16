<script setup>
import AppIcon from '@/components/ui/AppIcon.vue'

defineProps({
  count: { type: Number, required: true },
  loading: { type: Boolean, default: false },
})
defineEmits(['confirm'])
</script>

<template>
  <button class="ai-confirm" type="button" :disabled="loading" @click="$emit('confirm')">
    <AppIcon name="check" :size="13" :stroke-width="2.4" />
    确认执行 {{ count }} 个步骤
  </button>
</template>
