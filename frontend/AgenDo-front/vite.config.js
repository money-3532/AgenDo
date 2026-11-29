import { fileURLToPath, URL } from 'node:url'
import { loadEnv } from 'vite'

import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import vueJsx from '@vitejs/plugin-vue-jsx'
import vueDevTools from 'vite-plugin-vue-devtools'

// https://vite.dev/config/
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), '')

  return {
    // Cloudflare Pages 部署在域名根路径；GitHub Pages 演示构建时注入 VITE_BASE=/AgenDo/
    base: env.VITE_BASE || '/',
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
