/**
 * @pa/web 唯一出口：只导出可复用库代码（组件/页面由 app 内部组合，不对外）。
 */
export { apiGet, apiPost, ApiError } from './lib/api.js'
export type { ParsedEnvelope } from './lib/api.js'
export { errorMessage } from './lib/error-messages.js'
export { subscribeChatStream, dispatchSseEvent } from './lib/sse.js'
export type { StreamEvent, ChatStreamHandlers } from './lib/sse.js'
export { createQueryClient } from './lib/query.js'
export { isSwSupported, isSecureContext, offlineCacheAvailable, registerServiceWorker } from './pwa/register-sw.js'
