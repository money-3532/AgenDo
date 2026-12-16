<script setup>
import { onMounted, ref } from 'vue'
import AppLayout from '@/components/layout/AppLayout.vue'
import AccountVerificationForm from '@/components/AccountVerificationForm.vue'
import { accountBindings, accountCapabilities } from '@/api/accounts'

const capabilities = ref(null)
const bindings = ref(null)
const message = ref('')
const error = ref('')

async function load() {
  try {
    const [available, connected] = await Promise.all([accountCapabilities(), accountBindings()])
    capabilities.value = available
    bindings.value = connected
  } catch (failure) {
    error.value = failure.message
  }
}

async function complete() {
  message.value = '联系方式已绑定，可以用于登录和找回密码。'
  await load()
}

onMounted(load)
</script>

<template>
  <AppLayout>
    <section class="settings">
      <h2>账号设置</h2>
      <p v-if="error" role="alert">{{ error }}</p>
      <p v-if="message" role="status">{{ message }}</p>
      <template v-if="bindings && capabilities">
        <p>邮箱{{ bindings.email ? '已绑定' : '未绑定' }} · 手机号{{ bindings.phone ? '已绑定' : '未绑定' }}</p>
        <AccountVerificationForm
          v-if="!bindings.email || !bindings.phone"
          :key="`${bindings.email}-${bindings.phone}`"
          purpose="BIND"
          :email-available="!bindings.email && capabilities.email"
          :phone-available="!bindings.phone && capabilities.phone"
          @complete="complete"
        />
      </template>
    </section>
  </AppLayout>
</template>

<style scoped>
.settings { display: grid; gap: var(--space-16); max-width: 480px; padding: var(--space-24); }
</style>
