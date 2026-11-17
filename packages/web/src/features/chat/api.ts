import type { ChatMessage, MessagePart, SendMessageRequest, SendMessageResponse } from '@pa/contract'
import { sendMessageRequestSchema, sendMessageResponseSchema, messagePartSchema } from '@pa/contract'
import { apiPost } from '../../lib/api.js'
import { subscribeChatStream, type ChatStreamHandlers } from '../../lib/sse.js'

/** 发送消息（信封 + contract schema 校验）。 */
export async function sendMessage(req: SendMessageRequest): Promise<SendMessageResponse> {
  sendMessageRequestSchema.parse(req)
  const data = await apiPost<unknown>('/api/chat/send-message', req)
  return sendMessageResponseSchema.parse(data)
}

/** 订阅聊天 SSE 流（v1 mock：fetch + ReadableStream）。 */
export function streamChat(req: SendMessageRequest, handlers: ChatStreamHandlers): () => void {
  return subscribeChatStream('/api/chat/stream', req, handlers)
}

/** 校验流事件中的 part 是否为合法 messagePart。 */
export function parseStreamPart(part: unknown): MessagePart | null {
  const parsed = messagePartSchema.safeParse(part)
  return parsed.success ? parsed.data : null
}

/** 按 part.type 渲染（列表组件里逐条分发）。 */
export function partKey(part: MessagePart): string {
  switch (part.type) {
    case 'text':
      return 'text'
    case 'attachment':
      return `attachment-${part.fileId}`
    case 'qa_single_select':
    case 'qa_multi_select':
      return `${part.type}-${part.interactionId}-${part.revision}`
    case 'connector_auth_card':
      return `connector-auth-${part.connectorId}`
  }
}

/** 用户消息（乐观追加用）。 */
export function buildUserMessage(text: string): ChatMessage {
  return {
    id: `local-${Date.now()}`,
    role: 'user',
    parts: [{ type: 'text', text }],
    createdAt: new Date().toISOString(),
  }
}
