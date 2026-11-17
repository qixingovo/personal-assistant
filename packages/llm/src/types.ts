/**
 * LLM 提供方抽象 —— 上层（planner / agent）只依赖这层，不关心是 OpenAI 兼容服务还是脚本化 mock。
 * 所有类型自包含（@pa/llm 只依赖 @pa/contract）。
 */

/** 消息角色。与 OpenAI 请求体的 role 一一对应。 */
export const LLM_ROLES = ['system', 'user', 'assistant', 'tool'] as const
export type LlmRole = (typeof LLM_ROLES)[number]

/** 一次工具调用（模型侧声明，id 用于回填 tool 结果消息）。 */
export interface LlmToolCall {
  id: string
  name: string
  /** 原始 JSON 字符串，解析交给上层；解析失败按 tool.invalid_args 处理。 */
  arguments: string
}

/** 请求侧消息。tool 消息必须带 toolCallId。 */
export interface LlmMessage {
  role: LlmRole
  content: string
  toolCallId?: string
  name?: string
  /** 仅 assistant 消息可能携带。 */
  toolCalls?: LlmToolCall[]
}

/** 工具声明（转换为 OpenAI 的 tools[].function 形状）。 */
export interface LlmToolDeclaration {
  name: string
  description: string
  parameters: Record<string, unknown>
}

/** 请求选项。 */
export interface LlmChatOptions {
  tools?: LlmToolDeclaration[]
  temperature?: number
  maxTokens?: number
  /** 透传，便于测试断言与日志。 */
  requestId?: string
}

/** 流式 chunk：文本增量与工具调用增量同构，上层按需拼接。 */
export interface LlmStreamChunk {
  kind: 'text_delta' | 'tool_call_delta' | 'done'
  /** kind === 'text_delta' 时有值。 */
  text?: string
  /** kind === 'tool_call_delta' 时有值（按 index 拼接）。 */
  toolCallIndex?: number
  toolCallId?: string
  toolCallName?: string
  /** arguments 的增量片段（不是完整 JSON）。 */
  argumentsDelta?: string
  /** kind === 'done' 时有值。 */
  finishReason?: LlmFinishReason
}

export type LlmFinishReason = 'stop' | 'tool_calls' | 'length'

/** 汇总后的完整回复（把 chunk 流折叠）。 */
export interface LlmCompletion {
  text: string
  toolCalls: LlmToolCall[]
  finishReason: LlmFinishReason
  /** 产出该回复的模型名。 */
  model: string
  /** 流式 chunk 条数（含 done），便于测试断言。 */
  chunkCount: number
}

/** 提供方统一接口。 */
export interface LlmProvider {
  readonly model: string
  /** 流式对话。实现方负责产出以 'done' 结尾的 chunk 流。 */
  chatCompletion(messages: LlmMessage[], options?: LlmChatOptions): AsyncIterable<LlmStreamChunk>
  /** 便捷：把 chunk 流折叠成完整回复（文本 + 工具调用）。 */
  complete(messages: LlmMessage[], options?: LlmChatOptions): Promise<LlmCompletion>
}

/** 统一错误：所有失败都收敛到这里。 */
export class LlmError extends Error {
  readonly code: string
  readonly retryable: boolean

  constructor(code: string, message: string, retryable = false) {
    super(message)
    this.name = 'LlmError'
    this.code = code
    this.retryable = retryable
  }
}

/** 判断异步可迭代对象（provider 既可能返回 async generator，也可能是普通数组包装）。 */
export function isAsyncIterable<T>(value: unknown): value is AsyncIterable<T> {
  return typeof (value as { [Symbol.asyncIterator]?: unknown })?.[Symbol.asyncIterator] === 'function'
}

/**
 * 把 chunk 流折叠成完整回复。
 * 供需要"边推流边汇总"的调用方复用（agent 的对话循环：每个 text_delta 立刻推给 SSE，
 * 最后仍要拿到完整文本与工具调用）。
 */
export function foldChunks(chunks: readonly LlmStreamChunk[], model: string): LlmCompletion {
  let text = ''
  const toolCallIds = new Map<number, string>()
  const toolCallNames = new Map<number, string>()
  const argumentParts = new Map<number, string[]>()
  let finishReason: LlmFinishReason = 'stop'

  for (const chunk of chunks) {
    if (chunk.kind === 'text_delta') text += chunk.text ?? ''
    if (chunk.kind === 'tool_call_delta') {
      const index = chunk.toolCallIndex ?? 0
      if (chunk.toolCallId !== undefined && !toolCallIds.has(index)) toolCallIds.set(index, chunk.toolCallId)
      if (chunk.toolCallName !== undefined && !toolCallNames.has(index)) toolCallNames.set(index, chunk.toolCallName)
      if (chunk.argumentsDelta !== undefined && chunk.argumentsDelta.length > 0) {
        const parts = argumentParts.get(index) ?? []
        parts.push(chunk.argumentsDelta)
        argumentParts.set(index, parts)
      }
    }
    if (chunk.kind === 'done' && chunk.finishReason !== undefined) finishReason = chunk.finishReason
  }

  const toolCalls: LlmToolCall[] = []
  const indexes = new Set<number>([...toolCallIds.keys(), ...toolCallNames.keys(), ...argumentParts.keys()])
  for (const index of [...indexes].sort((a, b) => a - b)) {
    toolCalls.push({
      id: toolCallIds.get(index) ?? `call_${index}`,
      name: toolCallNames.get(index) ?? '',
      arguments: (argumentParts.get(index) ?? []).join(''),
    })
  }

  return { text, toolCalls, finishReason, model, chunkCount: chunks.length }
}
