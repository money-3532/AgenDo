import { createApp } from 'vue'
import { createPinia } from 'pinia'

import App from './App.vue'
import router from './router'
import './styles/base.css'
import { useWorkspaceStore } from './stores/workspace'
import { useCalendarStore } from './stores/calendar'
import { useAiStore } from './stores/ai'

const app = createApp(App)
const pinia = createPinia()

app.use(pinia)
app.config.errorHandler = (error) => {
  if (error?.status !== 401) useWorkspaceStore(pinia).showToast(error?.message || '操作失败，请稍后重试')
}
router.afterEach((to, from) => {
  if (to.name === 'login' && from.name && from.name !== 'login') {
    useWorkspaceStore(pinia).$reset()
    useCalendarStore(pinia).$reset()
    useAiStore(pinia).$reset()
  }
})
app.use(router)

app.mount('#app')
