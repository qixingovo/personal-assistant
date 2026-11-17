/**
 * @pa/server —— Fastify 网关：统一信封出口 + SSE 流 + 配对码鉴权骨架。
 */
export { createServer, type AppMeta, type ServerOptions } from './server.js'
export { PairAuth, type PairAuthOptions, type PairRecord, type VerifyResult } from './auth.js'
export {
  SSE_HEADERS,
  formatSseEvent,
  type ChatStreamEvent,
  type SseOutgoingEvent,
  type StreamControlEvent,
  type StreamEmitter,
} from './events.js'
export type {
  ChatHandlers,
  BriefHandlers,
  MemoryHandlers,
  DomainHandlers,
} from './handlers.js'
