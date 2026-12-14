<script setup>
import { computed, ref, watch } from 'vue'
import SelectField from '@/components/ui/SelectField.vue'
import { requestVerification, submitVerification } from '@/api/accounts'

const props = defineProps({
  purpose: { type: String, required: true },
  emailAvailable: Boolean,
  phoneAvailable: Boolean,
})
const emit = defineEmits(['complete'])
const channel = ref('')
const contact = ref('')
const username = ref('')
const code = ref('')
const password = ref('')
const confirmPassword = ref('')
const verificationId = ref('')
const loading = ref(false)
const feedback = ref('')
const error = ref('')
const options = computed(() => [
  ...(props.emailAvailable ? [{ id: 'email', label: '邮箱' }] : []),
  ...(props.phoneAvailable ? [{ id: 'phone', label: '手机号' }] : []),
])
const channelOptions = computed(() => options.value.map(({ id, label }) => ({ value: id, label })))
watch(options, (available) => {
  if (!available.some((option) => option.id === channel.value)) channel.value = available[0]?.id ?? ''
}, { immediate: true })
watch([channel, contact], () => {
  verificationId.value = ''
  code.value = ''
  feedback.value = ''
  error.value = ''
})

const contactFields = () => ({ [channel.value]: contact.value.trim() })

async function run(action) {
  if (loading.value) return
  loading.value = true
  error.value = ''
  try {
    await action()
  } catch (failure) {
    error.value = failure.message
  } finally {
    loading.value = false
  }
}

const sendCode = () => run(async () => {
  if (!contact.value.trim()) throw new Error('请填写联系方式')
  const result = await requestVerification(props.purpose, contactFields())
  verificationId.value = result.verificationId
  feedback.value = '如果该联系方式可用，你将收到验证码。'
})

const submit = () => run(async () => {
  if (!verificationId.value) throw new Error('请先获取验证码')
  const body = { ...contactFields(), verificationId: verificationId.value, code: code.value }
  if (props.purpose === 'BIND') {
    body.currentPassword = password.value
  } else {
    const length = [...password.value].length
    if (length < 8 || length > 128 || !/[a-z]/i.test(password.value) || !/[0-9]/.test(password.value)) {
      throw new Error('密码须为 8–128 位，包含英文字母和数字')
    }
    if (password.value !== confirmPassword.value) throw new Error('两次密码输入不一致')
    Object.assign(body, { password: password.value, confirmPassword: confirmPassword.value })
  }
  if (props.purpose === 'REGISTER') body.username = username.value
  const account = await submitVerification(props.purpose, body)
  emit('complete', account)
})
</script>

<template>
  <form v-if="options.length" class="account-form" @submit.prevent="submit">
    <label>
      验证方式
      <SelectField v-model="channel" :options="channelOptions" :disabled="loading" block />
    </label>
    <label>
      {{ channel === 'email' ? '邮箱' : '手机号' }}
      <input v-model="contact" :type="channel === 'email' ? 'email' : 'tel'"
        :autocomplete="channel === 'email' ? 'email' : 'tel'" required :disabled="loading" />
    </label>
    <button type="button" class="secondary" :disabled="loading" @click="sendCode">
      {{ verificationId ? '重新发送验证码' : '发送验证码' }}
    </button>
    <p v-if="feedback" role="status">{{ feedback }}</p>
    <label>
      验证码
      <input v-model="code" inputmode="numeric" autocomplete="one-time-code"
        pattern="[0-9]{6}" maxlength="6" required :disabled="loading" />
    </label>
    <label v-if="purpose === 'REGISTER'">
      用户名
      <input v-model="username" autocomplete="username" required :disabled="loading" />
    </label>
    <label>
      {{ purpose === 'RESET' ? '新密码' : purpose === 'BIND' ? '当前密码' : '密码' }}
      <input v-model="password" type="password" :autocomplete="purpose === 'BIND' ? 'current-password' : 'new-password'"
        required :disabled="loading" />
    </label>
    <label v-if="purpose !== 'BIND'">
      确认密码
      <input v-model="confirmPassword" type="password" autocomplete="new-password" required :disabled="loading" />
    </label>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <button type="submit" :disabled="loading">
      {{ purpose === 'REGISTER' ? '注册账号' : purpose === 'RESET' ? '重设密码' : '验证并绑定' }}
    </button>
  </form>
  <p v-else role="status">当前没有可用的验证码渠道。</p>
</template>

<style scoped>
.account-form { display: grid; gap: var(--space-12); width: 100%; }
.account-form label { display: grid; gap: var(--space-6); }
.account-form :deep(.select-field__trigger) {
  height: 34px;
  padding: 0 var(--space-12);
  border-radius: var(--radius-8);
  font-size: var(--font-size-13);
}
.account-form input, .account-form select, .account-form button {
  padding: var(--space-8) var(--space-12);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-8);
}
.account-form button[type="submit"] { background: var(--color-brand); color: white; }
.secondary { justify-self: start; }
.error { color: #b42318; }
</style>
