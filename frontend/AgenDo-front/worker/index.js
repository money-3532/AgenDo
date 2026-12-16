/**
 * Cloudflare Worker 入口。
 *
 * - /api/*：反向代理到后端（同域，Cookie 天然可用）
 * - 其它路径：交给静态资源（SPA 回退由 wrangler.jsonc 的 not_found_handling 处理）
 *
 * 后端地址通过环境变量 API_ORIGIN 配置，例如 https://api.example.com（不要带 /api/v1）
 */

const HOP_BY_HOP = [
  'connection',
  'keep-alive',
  'proxy-authenticate',
  'proxy-authorization',
  'te',
  'trailer',
  'transfer-encoding',
  'upgrade',
]

const json = (status, payload) =>
  new Response(JSON.stringify(payload), {
    status,
    headers: { 'Content-Type': 'application/json; charset=utf-8' },
  })

async function proxy(request, env) {
  const origin = (env.API_ORIGIN || '').replace(/\/+$/, '')
  if (!origin) return json(503, { code: 'DEPENDENCY_UNAVAILABLE', message: 'API_ORIGIN 未配置' })

  const incoming = new URL(request.url)
  const target = new URL(origin)
  // 防止把请求代理回自身造成死循环
  if (incoming.origin === target.origin) {
    return json(508, { code: 'INVALID_REQUEST', message: 'API_ORIGIN 不能指向本站' })
  }

  const headers = new Headers(request.headers)
  headers.delete('host')
  for (const name of HOP_BY_HOP) headers.delete(name)
  // 后端登录会校验同源 Origin，这里改写为后端自身来源
  headers.set('origin', target.origin)
  headers.set('x-forwarded-host', incoming.host)
  headers.set('x-forwarded-proto', incoming.protocol.replace(':', ''))

  const init = { method: request.method, headers, redirect: 'manual' }
  if (request.method !== 'GET' && request.method !== 'HEAD') init.body = request.body

  let upstream
  try {
    upstream = await fetch(`${target.origin}${incoming.pathname}${incoming.search}`, init)
  } catch {
    return json(502, { code: 'DEPENDENCY_UNAVAILABLE', message: '后端服务不可达' })
  }

  const responseHeaders = new Headers(upstream.headers)
  // 响应体已被运行时解压，长度与编码头不能再透传
  responseHeaders.delete('content-encoding')
  responseHeaders.delete('content-length')
  for (const name of HOP_BY_HOP) responseHeaders.delete(name)

  const location = responseHeaders.get('location')
  if (location && location.startsWith(target.origin)) {
    responseHeaders.set('location', location.slice(target.origin.length) || '/')
  }

  const cookies = upstream.headers.getSetCookie?.() ?? []
  if (cookies.length) {
    responseHeaders.delete('set-cookie')
    for (const cookie of cookies) {
      // 去掉 Domain，让 Cookie 归属当前站点
      responseHeaders.append('set-cookie', cookie.replace(/;\s*domain=[^;]*/gi, ''))
    }
  }

  return new Response(upstream.body, { status: upstream.status, headers: responseHeaders })
}

export default {
  async fetch(request, env) {
    const { pathname } = new URL(request.url)
    if (pathname.startsWith('/api/')) return proxy(request, env)
    return env.ASSETS.fetch(request)
  },
}
