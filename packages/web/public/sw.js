/**
 * Service Worker 骨架：仅 HTTPS/localhost 生效。
 * 策略：导航请求 network-first（离线回退缓存首页），静态资源 cache-first。
 * 诚实约束：http 局域网部署时浏览器不会注册 SW，离线缓存不可用（UI 已标注）。
 */
const CACHE_NAME = 'pa-web-v1'
const PRECACHE_URLS = ['/', '/manifest.json', '/icon.svg']

self.addEventListener('install', (event) => {
  event.waitUntil(
    caches.open(CACHE_NAME).then((cache) => cache.addAll(PRECACHE_URLS)).then(() => self.skipWaiting()),
  )
})

self.addEventListener('activate', (event) => {
  event.waitUntil(
    caches
      .keys()
      .then((keys) => Promise.all(keys.filter((k) => k !== CACHE_NAME).map((k) => caches.delete(k))))
      .then(() => self.clients.claim()),
  )
})

self.addEventListener('fetch', (event) => {
  const request = event.request
  if (request.method !== 'GET') return
  const url = new URL(request.url)
  if (url.origin !== self.location.origin) return

  if (request.mode === 'navigate') {
    event.respondWith(
      fetch(request).catch(async () => {
        const cache = await caches.open(CACHE_NAME)
        const cached = await cache.match('/')
        return cached ?? Response.error()
      }),
    )
    return
  }

  event.respondWith(
    caches.match(request).then(
      (cached) =>
        cached ??
        fetch(request).then(async (response) => {
          const cache = await caches.open(CACHE_NAME)
          cache.put(request, response.clone())
          return response
        }),
    ),
  )
})
