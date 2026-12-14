import { fileURLToPath, URL } from 'node:url'
import http from 'node:http'
import https from 'node:https'
import { loadEnv } from 'vite'

import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import vueJsx from '@vitejs/plugin-vue-jsx'
import vueDevTools from 'vite-plugin-vue-devtools'

// https://vite.dev/config/
// 项目根目录：避免直接使用 process（配置文件在 browser globals 下 lint）
const rootDir = fileURLToPath(new URL('.', import.meta.url))

// 开发期 /api 转发：用宽松解析器兼容 NATAPP 等隧道返回的 LF-only 错误页，
// 避免 Vite 内置代理因 "Missing expected CR" 直接 502。
// Host 改写为后端地址以保证路由正确；Origin 原样透传浏览器来源（后端 public-origin 配的就是前端地址）。
function apiProxyPlugin(env) {
  const target = new URL(
    env.VITE_PROXY_TARGET || env.AGENDO_BACKEND_URL || 'http://127.0.0.1:8080',
  )
  const lib = target.protocol === 'https:' ? https : http
  return {
    name: 'agendo-api-proxy',
    configureServer(server) {
      server.middlewares.use((req, res, next) => {
        if (!req.url || !req.url.startsWith('/api')) return next()
        const upReq = lib.request(
          {
            protocol: target.protocol,
            hostname: target.hostname,
            port: target.port || (target.protocol === 'https:' ? 443 : 80),
            path: req.url,
            method: req.method,
            headers: {
              ...req.headers,
              host: target.host,
            },
            insecureHTTPParser: true,
          },
          (upRes) => {
            res.writeHead(upRes.statusCode || 502, upRes.headers)
            upRes.pipe(res)
          },
        )
        upReq.on('error', (err) => {
          res.statusCode = 502
          res.setHeader('content-type', 'text/plain; charset=utf-8')
          res.end(`[vite proxy] upstream error: ${err.message}`)
        })
        req.pipe(upReq)
      })
    },
  }
}

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, rootDir, '')

  return {
    // Cloudflare Workers 部署在域名根路径，base 固定为根，避免残留的 VITE_BASE 把资源指到子路径
    base: '/',
    plugins: [
      vue(),
      vueJsx(),
      vueDevTools(),
      apiProxyPlugin(env),
    ],
    resolve: {
      alias: {
        '@': fileURLToPath(new URL('./src', import.meta.url)),
      },
    },
    server: {
      // 固定绑定 IPv4 回环，避免只监听 ::1 导致 127.0.0.1 无法访问；
      // 同时与后端 agendo.public-origin=http://127.0.0.1:5173 保持一致
      host: '127.0.0.1',
      port: 5173,
      strictPort: true,
    },
  }
})
