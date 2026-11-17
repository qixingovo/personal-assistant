/**
 * 领域注入点 —— 领域包（llm/memory/tools/brief/agent）并行开发中，
 * server 只依赖这些接口；未注入的槽位返回 501 service.upstream_failed。
 */
import type {
  BriefBatch,
  BriefItem,
  MemorySearchHit,
  MemoryTarget,
  SendMessageRequest,
  SendMessageResponse,
} from '@pa/contract'
import type { StreamEmitter } from './events.js'

export interface ChatHandlers {
  /** 非流式发消息。 */
  send?: (req: SendMessageRequest) => Promise<SendMessageResponse> | SendMessageResponse
  /** 流式发消息：handler 通过 emit 推送增量事件。 */
  stream?: (req: SendMessageRequest, emit: StreamEmitter) => Promise<void> | void
}

export interface BriefHandlers {
  /** GET /api/today-pages/v2/briefs */
  list?: () => Promise<BriefItem[]> | BriefItem[]
  /** POST /api/today-pages/v2/briefs/:id/enabled */
  setEnabled?: (id: string, enabled: boolean) => Promise<BriefItem> | BriefItem
  /** GET /api/today-pages/v2/batches */
  listBatches?: () => Promise<BriefBatch[]> | BriefBatch[]
}

export interface MemoryHandlers {
  /** GET /api/memory/targets */
  listTargets?: () => Promise<MemoryTarget[]> | MemoryTarget[]
  /** POST /api/memory/targets */
  createTarget?: (target: MemoryTarget) => Promise<MemoryTarget> | MemoryTarget
  /** GET /api/memory/search?q=&limit= */
  search?: (query: string, options?: { limit?: number }) => Promise<MemorySearchHit[]> | MemorySearchHit[]
}

export interface DomainHandlers {
  chat?: ChatHandlers
  brief?: BriefHandlers
  memory?: MemoryHandlers
}
