import { fileURLToPath, URL } from 'node:url'
import { loadEnv } from 'vite'

import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import vueJsx from '@vitejs/plugin-vue-jsx'
import vueDevTools from 'vite-plugin-vue-devtools'

// https://vite.dev/config/
// 项目根目录：避免直接使用 process（配置文件在 browser globals 下 lint）
const rootDir = fileURLToPath(new URL('.', import.meta.url))

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, rootDir, '')

  return {
    // Cloudflare Workers 部署在域名根路径，base 固定为根，避免残留的 VITE_BASE 把资源指到子路径
    base: '/',
    plugins: [
      vue(),
      vueJsx(),
      vueDevTools(),
    ],
    resolve: {
      alias: {
        '@': fileURLToPath(new URL('./src', import.meta.url)),
      },
    },
    server: env.VITE_PROXY_TARGET
      ? {
          // 本地联调：/api/v1/* 转发到后端，浏览器视角仍是同源
          proxy: {
            '/api': {
              target: env.VITE_PROXY_TARGET,
              changeOrigin: false,
            },
          },
        }
      : undefined,
  }
})
