/**
 * MockLlmProvider —— 脚本化响应注入，供 planner / agent 测试使用（不联网）。
 * 支持三种脚本：文本回复 / 工具调用序列 / 失败。
 */
import { LlmError } from './types.js'
import type {
  LlmChatOptions,
  LlmCompletion,
  LlmFinishReason,
  LlmMessage,
  LlmProvider,
  LlmStreamChunk,
  LlmToolCall,
} from './types.js'

/** 一次脚本化回复。 */
export type MockReply = MockTextReply | MockToolReply | MockFailureReply

export interface MockTextReply {
  kind: 'text'
  text: string
  finishReason?: LlmFinishReason
}

export interface MockToolReply {
  kind: 'tool'
  /** 工具调用序列（可为空 → 只有文本）。 */
  toolCalls: LlmToolCall[]
  /** 可选：工具调用之外附加的文本。 */
  text?: string
  finishReason?: LlmFinishReason
}

export interface MockFailureReply {
  kind: 'failure'
  code: string
  message: string
  retryable?: boolean
}

/** 脚本化断点：捕获请求快照，可注入状态，用于断言发给 llm 的消息。 */
export type MockLlmHook = (info: MockInvocationInfo) => void | Promise<void>

export interface MockInvocationInfo {
  /** 第几次调用（从 0 起）。 */
  callIndex: number
  messages: readonly LlmMessage[]
  options: LlmChatOptions
}

export interface MockLlmConfig {
  model: string
  /** 顺序消费；超出时复用最后一个。 */
  replies: MockReply[]
  /** 可选：每次调用触发。 */
  hook?: MockLlmHook
  /**
   * 文本回复按多少字符切片输出（默认不切，整段一个 delta）。
   * 设为 >0 可模拟真实逐字流，供 SSE 演示与流式断言。
   */
  chunkSize?: number
  /**
   * 按请求特征挑回复（优先于顺序消费）。
   * 返回 undefined 时退回顺序消费。
   *
   * 存在的理由：一次 sendMessage 里 planner 和对话循环都会调同一个 provider，
   * 顺序消费会让两者抢回复队列（第 2 个任务起 planner 拿到自然语言 → JSON 解析失败）。
   * 真实模型是按 messages/options 决定的，脚本化 mock 用 router 复现这一点。
   */
  route?: (info: MockInvocationInfo) => MockReply | undefined
}

export class MockLlmProvider implements LlmProvider {
  readonly model: string
  private readonly replies: MockReply[]
  private readonly hook?: MockLlmHook
  private readonly chunkSize: number
  private readonly route?: (info: MockInvocationInfo) => MockReply | undefined
  private callCount = 0

  constructor(config: MockLlmConfig) {
    this.model = config.model
    this.replies = [...config.replies]
    this.hook = config.hook
    this.chunkSize = config.chunkSize ?? 0
    this.route = config.route
  }

  /** 把文本按 chunkSize 切片（0 表示不切）。 */
  private *sliceText(text: string): Generator<string> {
    if (this.chunkSize <= 0) {
      yield text
      return
    }
    for (let i = 0; i < text.length; i += this.chunkSize) {
      yield text.slice(i, i + this.chunkSize)
    }
  }

  get calls(): number {
    return this.callCount
  }

  /** 测试辅助：读取某一轮的输入消息（未消费任何脚本）。 */
  recordedMessages(callIndex: number): readonly LlmMessage[] | undefined {
    return this.history[callIndex]?.messages
  }

  private history: Array<{ messages: readonly LlmMessage[]; options: LlmChatOptions }> = []

  async *chatCompletion(
    messages: LlmMessage[],
    options: LlmChatOptions = {},
  ): AsyncGenerator<LlmStreamChunk> {
    const info: MockInvocationInfo = {
      callIndex: this.callCount,
      messages: [...messages],
      options,
    }
    this.history.push({ messages: [...messages], options })
    if (this.hook !== undefined) await this.hook(info)

    // 优先按 route 挑（复现"不同用途不同请求"的真实行为），否则顺序消费
    const routed = this.route?.(info)
    const reply = routed ?? this.replies[this.callCount] ?? this.replies[this.replies.length - 1]
    this.callCount += 1

    if (reply === undefined) {
      throw new LlmError('llm.no_script', 'Mock provider 没有配置任何回复')
    }

    if (reply.kind === 'failure') {
      throw new LlmError(reply.code, reply.message, reply.retryable ?? false)
    }

    if (reply.kind === 'text') {
      for (const piece of this.sliceText(reply.text)) {
        yield { kind: 'text_delta', text: piece }
      }
      yield { kind: 'done', finishReason: reply.finishReason ?? 'stop' }
      return
    }

    // kind === 'tool'
    const toolCalls = reply.toolCalls ?? []
    if (reply.text !== undefined && reply.text.length > 0) {
      for (const piece of this.sliceText(reply.text)) {
        yield { kind: 'text_delta', text: piece }
      }
    }
    for (let index = 0; index < toolCalls.length; index += 1) {
      const call = toolCalls[index]
      if (call === undefined) continue
      yield {
        kind: 'tool_call_delta',
        toolCallIndex: index,
        toolCallId: call.id,
        toolCallName: call.name,
        argumentsDelta: call.arguments,
      }
    }
    yield { kind: 'done', finishReason: reply.finishReason ?? 'tool_calls' }
  }

  /** 便捷：折叠成完整回复（与 OpenAiLlmProvider.complete 语义一致）。 */
  async complete(messages: LlmMessage[], options: LlmChatOptions = {}): Promise<LlmCompletion> {
    const chunks: LlmStreamChunk[] = []
    for await (const chunk of this.chatCompletion(messages, options)) {
      chunks.push(chunk)
    }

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
        if (chunk.toolCallName !== undefined && !toolCallNames.has(index)) {
          toolCallNames.set(index, chunk.toolCallName)
        }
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

    return {
      text,
      toolCalls,
      finishReason,
      model: this.model,
      chunkCount: chunks.length,
    }
  }
}
