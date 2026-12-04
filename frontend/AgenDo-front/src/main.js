import { createApp } from 'vue'
import { createPinia } from 'pinia'

import App from './App.vue'
import router from './router'
import { useWorkspaceStore } from './stores/workspace'
import { onUnauthorized, onApiError } from './api/http'
import { initTheme } from './utils/theme'
import './styles/base.css'

initTheme()

const app = createApp(App)
const pinia = createPinia()

app.use(pinia)

const ws = useWorkspaceStore(pinia)

// 写请求失败（409 / 422 / 网络等）统一提示，避免只在控制台报错
onApiError((error) => {
  if (error?.isAuthExpired) return
  ws.showToast(error?.message || '操作失败，请稍后重试')
})

// 先向后端确认会话（Cookie），再安装路由并挂载，避免刷新时被路由守卫误判为未登录
const start = async () => {
  await ws.restoreSession()
  app.use(router)

  // 任意接口返回 401：清空本地会话并回到登录页（登录页自身不跳转，避免循环）
  onUnauthorized(() => {
    ws.clearSession()
    const current = router.currentRoute.value
    if (current.name !== 'login') {
      router.push({ name: 'login', query: { redirect: current.fullPath } })
    }
  })

  await router.isReady()
  app.mount('#app')
}

start()
