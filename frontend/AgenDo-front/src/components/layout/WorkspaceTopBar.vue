<script setup>
import AppIcon from '@/components/ui/AppIcon.vue'
import AppModal from '@/components/ui/AppModal.vue'
import { dismissNotification, getCurrentUser, getNotifications, markNotificationRead, refKey, searchEntries } from '@/api'
import { onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useWorkspaceStore } from '@/stores/workspace'
import { canUsePush, disableDevice, enableDevice, isDeviceEnabled, refreshDeviceBinding } from '@/api/push'
import { addDays, parseDateKey, toDateKey } from '@/utils/date'

const emit = defineEmits(['open-entry'])
defineProps({
  title: { type: String, default: '我的日程' },
  hint: { type: String, default: '' },
  search: { type: String, default: '搜索日程、待办与备忘' },
})

const keyword = ref('')
const dialog = ref('')
const loading = ref(false)
const results = ref([])
let queryVersion = 0
const route = useRoute()
const router = useRouter()
const ws = useWorkspaceStore()
const lookup = reactive({ type: '', status: '', from: '', to: '' })
const error = ref('')
const pushStatus = ref('')
const pushEnabled = ref(false)
const pushBusy = ref(false)
const actionId = ref('')
const typeValues = [['', '全部事项'], ['TODO', '待办'], ['CALENDAR_EVENT', '普通日程'], ['CALENDAR_SERIES', '重复日程'], ['NOTE', '备忘']]
const stateValues = [['', '全部状态'], ['OPEN', '待处理'], ['OVERDUE', '已逾期'], ['COMPLETED', '已完成'], ['CANCELED', '已取消']]
const pushSupported = canUsePush()

function changeType() {
  if (lookup.type && lookup.type !== 'TODO') lookup.status = ''
  if (lookup.type === 'NOTE') lookup.from = lookup.to = ''
}

async function openNotifications() {
  await showResults('站内通知', getNotifications)
  try {
    pushEnabled.value = await isDeviceEnabled(ws.user?.id)
  } catch { pushStatus.value = '暂时无法读取本设备的推送状态。' }
}
async function managePush() {
  const account = ws.user?.id
  if (!account || pushBusy.value) return
  pushBusy.value = true
  pushStatus.value = ''
  const enabling = !pushEnabled.value
  try {
    const permission = enabling ? await Notification.requestPermission() : null
    const current = await getCurrentUser()
    if (current.id !== account || ws.user?.id !== account) throw new Error('账号已切换，请重新打开通知。')
    if (enabling) await enableDevice(account, permission)
    else await disableDevice(account)
    pushEnabled.value = enabling
    pushStatus.value = pushEnabled.value ? '本设备推送已开启。' : '本设备推送已关闭。'
  } catch (failure) { pushStatus.value = failure.message } finally { pushBusy.value = false }
}
async function dismiss(item) {
  if (actionId.value) return
  actionId.value = item.id
  error.value = ''
  try {
    await dismissNotification(item.id)
    results.value = results.value.filter(result => result.id !== item.id)
  } catch (failure) { error.value = failure.message } finally { actionId.value = '' }
}
watch(() => ws.user?.id, async (account) => {
  pushEnabled.value = false
  if (!account) return
  try {
    if ((await getCurrentUser()).id !== account || ws.user?.id !== account) return
    const enabled = await refreshDeviceBinding(account)
    if (ws.user?.id === account) pushEnabled.value = enabled
  } catch {
    if (ws.user?.id === account) pushStatus.value = '暂时无法恢复本设备的推送订阅。'
  }
}, { immediate: true })
onMounted(async () => {
  const id = route.query.notification
  if (typeof id !== 'string' || !/^[1-9][0-9]*$/.test(id)) return
  await showResults('站内通知', async () => {
    const all = await getNotifications({ includeDismissed: true })
    const selected = all.find(item => item.id === id)
    return selected ? [selected, ...all.filter(item => item.id !== id && !item.dismissed)] : all.filter(item => !item.dismissed)
  })
  const query = { ...route.query }
  delete query.notification
  await router.replace({ query })
})


const closeResults = () => {
  queryVersion += 1
  dialog.value = ''
}

const showResults = async (kind, load) => {
  const version = ++queryVersion
  error.value = ''
  results.value = []
  dialog.value = kind
  loading.value = true
  try {
    const items = await load()
    if (version === queryVersion) results.value = items
  } catch (failure) {
    if (version === queryVersion) error.value = failure.message
  } finally {
    if (version === queryVersion) loading.value = false
  }
}

const submitSearch = () => {
  if (lookup.from && lookup.to && lookup.from > lookup.to) {
    error.value = '结束日期不能早于起始日期。'
    return
  }
  const to = lookup.to ? toDateKey(addDays(parseDateKey(lookup.to), 1)) : undefined
  return showResults('搜索结果', () => searchEntries(keyword.value.trim(), { ...lookup, to }))
}

const openResult = async (item) => {
  let id = item.id
  if (dialog.value === '站内通知') {
    try {
      if (!item.read) Object.assign(item, await markNotificationRead(item.id))
    } catch (failure) { error.value = failure.message; return }
    id = refKey(item.target, item.occurrenceNo)
    if (!id) return
  }
  closeResults()
  emit('open-entry', id)
}
</script>

<template>
  <header class="topbar">
    <div class="topbar__titles">
      <h1 class="topbar__title">{{ title }}</h1>
      <p v-if="hint" class="topbar__hint">{{ hint }}</p>
    </div>

    <div class="topbar__tools">
      <label class="topbar__search">
        <AppIcon name="search" :size="15" />
        <input v-model="keyword" type="search" :placeholder="search" maxlength="200" @keydown.enter.prevent="submitSearch" />
      </label>
      <span class="topbar__divider" aria-hidden="true"></span>
      <button class="topbar__icon" type="button" aria-label="通知" @click="openNotifications">
        <AppIcon name="bell" :size="18" />
      </button>
      <button class="topbar__icon" type="button" aria-label="帮助">
        <AppIcon name="circle-help" :size="18" />
      </button>
    </div>
  </header>
  <AppModal v-if="dialog" :title="dialog" @close="closeResults">
    <form v-if="dialog === '搜索结果'" class="resource-form" @submit.prevent="submitSearch">
      <label>关键词 <input v-model="keyword" type="search" maxlength="200" /></label>
      <label>类型
        <select v-model="lookup.type" @change="changeType"><option v-for="[value, label] in typeValues" :key="value" :value="value">{{ label }}</option></select>
      </label>
      <label v-if="!lookup.type || lookup.type === 'TODO'">待办状态
        <select v-model="lookup.status"><option v-for="[value, label] in stateValues" :key="value" :value="value">{{ label }}</option></select>
      </label>
      <template v-if="lookup.type !== 'NOTE'">
        <label>起始日期 <input v-model="lookup.from" type="date" /></label>
        <label>结束日期 <input v-model="lookup.to" type="date" :min="lookup.from || undefined" /></label>
      </template>
      <button class="resource-button" :disabled="loading">搜索</button>
    </form>
    <div v-else-if="pushSupported" class="resource-toolbar">
      <button class="resource-button" type="button" :disabled="!ws.user || pushBusy" @click="managePush">{{ pushEnabled ? '关闭本设备推送' : '开启本设备推送' }}</button>
      <span v-if="pushStatus" role="status">{{ pushStatus }}</span>
    </div>
    <p v-else class="push-unavailable">当前环境暂无法开启设备推送。</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="loading" role="status">正在加载…</p>
    <p v-else-if="!results.length">{{ dialog === '搜索结果' ? '没有匹配的事项' : '暂无通知' }}</p>
    <ul v-else class="resource-list">
      <li v-for="item in results" :key="item.id">
        <button type="button" class="lookup-result" @click="openResult(item)">
          {{ item.title || item.summary }}
        </button>
        <button v-if="dialog === '站内通知' && !item.dismissed" class="resource-button" type="button" :disabled="!!actionId" @click="dismiss(item)">关闭通知</button>
      </li>
    </ul>
  </AppModal>
</template>

<style src="@/styles/resource-panel.css"></style>
<style scoped>
.push-unavailable { color: var(--color-text-secondary); font-size: var(--font-size-11); }
.lookup-result {
  width: 100%;
  padding: var(--space-8) 0;
  text-align: left;
}

.topbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-shrink: 0;
  height: var(--topbar-height);
  padding: 0 var(--space-32);
  border-bottom: 1px solid var(--color-border);
  background: var(--color-bg-card);
}

.topbar__titles {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
  min-width: 0;
  overflow: hidden;
}

.topbar__title {
  font-size: var(--font-size-22);
  font-weight: var(--font-weight-bold);
  line-height: var(--line-height-base);
  color: var(--color-text-primary);
  white-space: nowrap;
}

.topbar__hint {
  overflow: hidden;
  font-size: var(--font-size-12);
  color: var(--color-text-secondary);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.topbar__tools {
  display: flex;
  align-items: center;
  flex-shrink: 0;
  gap: var(--space-16);
}

.topbar__search {
  display: flex;
  align-items: center;
  gap: var(--space-7);
  width: 282px;
  height: 34px;
  padding: 0 var(--space-10);
  border-radius: var(--radius-8);
  background: var(--color-bg-page);
  color: var(--color-text-secondary);
}

.topbar__search input {
  width: 100%;
  font-size: var(--font-size-11);
  color: var(--color-text-primary);
}

.topbar__search input::placeholder {
  color: var(--color-text-secondary);
}

.topbar__divider {
  width: 1px;
  height: 20px;
  background: var(--color-border);
}

.topbar__icon {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 32px;
  height: 32px;
  border-radius: var(--radius-8);
  color: var(--color-text-secondary);
}

.topbar__icon:hover {
  background: var(--color-bg-page);
  color: var(--color-text-primary);
}
</style>
