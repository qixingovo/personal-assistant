/**
 * SSE 流式事件 —— /api/chat/stream 的增量事件协议。
 * 事件以 `event: <type>\ndata: <json>\n\n` 推送。
 */
import type { TaskState, ToolCallStatus } from '@pa/contract'

/** handler 产出的增量事件（textDelta / toolCall / taskState）。 */
export type ChatStreamEvent =
  | { type: 'textDelta'; delta: string }
  | {
      type: 'toolCall'
      callId: string
      capabilityId: string
      status: ToolCallStatus
      args?: Record<string, unknown>
      result?: unknown
      errorCode?: string
    }
  | { type: 'taskState'; taskId: string; state: TaskState }

/** 流控制事件（server 自身发出）。 */
export type StreamControlEvent = { type: 'done' } | { type: 'error'; code: string; message: string }

export type SseOutgoingEvent = ChatStreamEvent | StreamControlEvent

export type StreamEmitter = (event: ChatStreamEvent) => void

export const SSE_HEADERS = {
  'Content-Type': 'text/event-stream',
  'Cache-Control': 'no-cache',
  Connection: 'keep-alive',
  'X-Accel-Buffering': 'no',
} as const

export function formatSseEvent(event: SseOutgoingEvent): string {
  return `event: ${event.type}\ndata: ${JSON.stringify(event)}\n\n`
}
