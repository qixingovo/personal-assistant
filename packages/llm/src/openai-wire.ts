/**
 * OpenAI 兼容客户端的请求体构造与流式响应解析（纯函数，不发网络请求）。
 * 设计目标：SSE 解析可独立测试，不联网、不依赖时间。
 */
import type { LlmChatOptions, LlmMessage, LlmToolDeclaration } from './types.js'

/** 发往 /chat/completions 的请求体。 */
export interface ChatCompletionRequestBody {
  model: string
  messages: Array<Record<string, unknown>>
  stream: boolean
  tools?: Array<{ type: 'function'; function: { name: string; description: string; parameters: Record<string, unknown> } }>
  temperature?: number
  max_tokens?: number
}

/** 单条消息 → OpenAI wire 格式。 */
export function toWireMessage(message: LlmMessage): Record<string, unknown> {
  const base: Record<string, unknown> = { role: message.role, content: message.content }
  if (message.name !== undefined) base.name = message.name
  if (message.toolCallId !== undefined) base.tool_call_id = message.toolCallId
  if (message.toolCalls !== undefined && message.toolCalls.length > 0) {
    base.tool_calls = message.toolCalls.map((call) => ({
      id: call.id,
      type: 'function',
      function: { name: call.name, arguments: call.arguments },
    }))
  }
  return base
}

/** 工具声明 → OpenAI tools[]。 */
export function toWireTool(tool: LlmToolDeclaration): {
  type: 'function'
  function: { name: string; description: string; parameters: Record<string, unknown> }
} {
  return {
    type: 'function',
    function: { name: tool.name, description: tool.description, parameters: tool.parameters },
  }
}

/** 构造请求体。 */
export function buildChatCompletionBody(
  model: string,
  messages: readonly LlmMessage[],
  options: LlmChatOptions = {},
): ChatCompletionRequestBody {
  const body: ChatCompletionRequestBody = {
    model,
    messages: messages.map(toWireMessage),
    stream: true,
  }
  if (options.tools !== undefined && options.tools.length > 0) {
    body.tools = options.tools.map(toWireTool)
  }
  if (options.temperature !== undefined) body.temperature = options.temperature
  if (options.maxTokens !== undefined) body.max_tokens = options.maxTokens
  return body
}

/** 解析结果：要么有 chunk，要么表示流结束。 */
export interface ParsedSseFrame {
  /** null 表示该帧只是心跳/元数据，不产生 chunk。 */
  chunk: SseFrameChunk | null
  done: boolean
}

export interface SseFrameChunk {
  text?: string
  toolCallIndex?: number
  toolCallId?: string
  toolCallName?: string
  argumentsDelta?: string
  finishReason?: string
}

/**
 * 解析一条 SSE data 帧（已去掉 `data:` 前缀）。
 * 返回 { chunk, done }；格式非法时抛错（由调用方包装成 LlmError）。
 */
export function parseSseData(data: string): ParsedSseFrame {
  const trimmed = data.trim()
  if (trimmed === '') return { chunk: null, done: false }
  if (trimmed === '[DONE]') return { chunk: null, done: true }

  let payload: unknown
  try {
    payload = JSON.parse(trimmed)
  } catch {
    throw new SyntaxError('SSE 帧不是合法 JSON')
  }
  if (typeof payload !== 'object' || payload === null) {
    throw new SyntaxError('SSE 帧不是对象')
  }

  const choices = (payload as { choices?: unknown }).choices
  if (!Array.isArray(choices) || choices.length === 0) {
    return { chunk: null, done: false }
  }
  const first = choices[0]
  if (typeof first !== 'object' || first === null) return { chunk: null, done: false }

  const chunk: SseFrameChunk = {}
  const finish = (first as { finish_reason?: unknown }).finish_reason
  if (typeof finish === 'string') chunk.finishReason = finish

  const delta = (first as { delta?: unknown }).delta
  if (typeof delta === 'object' && delta !== null) {
    const content = (delta as { content?: unknown }).content
    if (typeof content === 'string' && content.length > 0) chunk.text = content

    const toolCalls = (delta as { tool_calls?: unknown }).tool_calls
    if (Array.isArray(toolCalls)) {
      const call = toolCalls[0]
      if (typeof call === 'object' && call !== null) {
        const index = (call as { index?: unknown }).index
        if (typeof index === 'number') chunk.toolCallIndex = index
        const id = (call as { id?: unknown }).id
        if (typeof id === 'string' && id.length > 0) chunk.toolCallId = id
        const fn = (call as { function?: unknown }).function
        if (typeof fn === 'object' && fn !== null) {
          const name = (fn as { name?: unknown }).name
          if (typeof name === 'string' && name.length > 0) chunk.toolCallName = name
          const args = (fn as { arguments?: unknown }).arguments
          if (typeof args === 'string' && args.length > 0) chunk.argumentsDelta = args
        }
      }
    }
  }

  if (Object.keys(chunk).length === 0) return { chunk: null, done: false }
  return { chunk, done: false }
}

/** 拼接路径工具：`/chat/completions` 追加到 baseUrl（去掉尾部斜杠）。 */
export function joinUrl(baseUrl: string, path: string): string {
  const trimmedBase = baseUrl.replace(/\/+$/, '')
  const trimmedPath = path.startsWith('/') ? path : `/${path}`
  return `${trimmedBase}${trimmedPath}`
}

/** 从 fetch Response 的 body 逐行切出 SSE data 负载（不含空行/注释）。 */
export function* splitSseLines(text: string): Generator<string> {
  for (const rawLine of text.split(/\r?\n/)) {
    const line = rawLine.trim()
    if (line === '' || line.startsWith(':')) continue
    if (!line.startsWith('data:')) continue
    yield line.slice('data:'.length).trim()
  }
}
