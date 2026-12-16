import { ref, watch } from 'vue'

const THEME_KEY = 'agendo-theme'

const readTheme = () => {
  try {
    const saved = localStorage.getItem(THEME_KEY)
    if (saved === 'light' || saved === 'dark') return saved
  } catch {
    /* 隐私模式下读取失败时回落到浅色 */
  }
  return 'light'
}

export const theme = ref(readTheme())

const applyTheme = (value) => {
  document.documentElement.dataset.theme = value
}

export const setTheme = (value) => {
  theme.value = value === 'dark' ? 'dark' : 'light'
}

/** 在应用挂载前调用：先应用主题，再监听后续切换并持久化 */
export const initTheme = () => {
  applyTheme(theme.value)
  watch(theme, (value) => {
    applyTheme(value)
    try {
      localStorage.setItem(THEME_KEY, value)
    } catch {
      /* 写入失败时仅影响下次启动的默认值 */
    }
  })
}
