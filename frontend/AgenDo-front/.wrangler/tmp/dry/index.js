var __defProp = Object.defineProperty;
var __name = (target, value) => __defProp(target, "name", { value, configurable: true });

// worker/index.js
var HOP_BY_HOP = [
  "connection",
  "keep-alive",
  "proxy-authenticate",
  "proxy-authorization",
  "te",
  "trailer",
  "transfer-encoding",
  "upgrade"
];
var json = /* @__PURE__ */ __name((status, payload) => new Response(JSON.stringify(payload), {
  status,
  headers: { "Content-Type": "application/json; charset=utf-8" }
}), "json");
async function proxy(request, env) {
  const origin = (env.API_ORIGIN || "").replace(/\/+$/, "");
  if (!origin) return json(503, { code: "DEPENDENCY_UNAVAILABLE", message: "API_ORIGIN \u672A\u914D\u7F6E" });
  const incoming = new URL(request.url);
  const target = new URL(origin);
  if (incoming.origin === target.origin) {
    return json(508, { code: "INVALID_REQUEST", message: "API_ORIGIN \u4E0D\u80FD\u6307\u5411\u672C\u7AD9" });
  }
  const headers = new Headers(request.headers);
  headers.delete("host");
  for (const name of HOP_BY_HOP) headers.delete(name);
  headers.set("origin", target.origin);
  headers.set("x-forwarded-host", incoming.host);
  headers.set("x-forwarded-proto", incoming.protocol.replace(":", ""));
  const init = { method: request.method, headers, redirect: "manual" };
  if (request.method !== "GET" && request.method !== "HEAD") init.body = request.body;
  let upstream;
  try {
    upstream = await fetch(`${target.origin}${incoming.pathname}${incoming.search}`, init);
  } catch {
    return json(502, { code: "DEPENDENCY_UNAVAILABLE", message: "\u540E\u7AEF\u670D\u52A1\u4E0D\u53EF\u8FBE" });
  }
  const responseHeaders = new Headers(upstream.headers);
  responseHeaders.delete("content-encoding");
  responseHeaders.delete("content-length");
  for (const name of HOP_BY_HOP) responseHeaders.delete(name);
  const location = responseHeaders.get("location");
  if (location && location.startsWith(target.origin)) {
    responseHeaders.set("location", location.slice(target.origin.length) || "/");
  }
  const cookies = upstream.headers.getSetCookie?.() ?? [];
  if (cookies.length) {
    responseHeaders.delete("set-cookie");
    for (const cookie of cookies) {
      responseHeaders.append("set-cookie", cookie.replace(/;\s*domain=[^;]*/gi, ""));
    }
  }
  return new Response(upstream.body, { status: upstream.status, headers: responseHeaders });
}
__name(proxy, "proxy");
var index_default = {
  async fetch(request, env) {
    const { pathname } = new URL(request.url);
    if (pathname.startsWith("/api/")) return proxy(request, env);
    return env.ASSETS.fetch(request);
  }
};
export {
  index_default as default
};
//# sourceMappingURL=index.js.map
