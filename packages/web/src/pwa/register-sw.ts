/**
 * PWA service worker 注册。
 * 诚实约束：SW 只在 secure context（HTTPS 或 localhost）生效；
 * http LAN 部署时浏览器拒绝 SW，UI 需如实标注「离线缓存仅在 HTTPS 可用」。
 */

const SW_URL = '/sw.js'

export function isSwSupported(): boolean {
  return typeof navigator !== 'undefined' && 'serviceWorker' in navigator
}

export function isSecureContext(): boolean {
  return typeof window !== 'undefined' && window.isSecureContext === true
}

/** 当前环境是否可能启用离线缓存（SW 可用 且 安全上下文）。 */
export function offlineCacheAvailable(): boolean {
  return isSwSupported() && isSecureContext()
}

export function registerServiceWorker(): void {
  if (!isSwSupported()) return
  window.addEventListener('load', () => {
    void navigator.serviceWorker.register(SW_URL).catch(() => {
      // http LAN 部署时注册必然失败——这是预期行为，UI 已标注。
    })
  })
}
