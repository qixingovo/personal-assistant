/**
 * OpenAI 兼容客户端 —— 基于 fetch 的流式 chat completion。
 * 设计要点：
 *  - 单一走线函数可注入（测试用占位 fetch / 直接注入 payload），默认走全局 fetch；
 *  - 网络失败 / HTTP 非 2xx / 流非法 → 统一抛 LlmError（上层只 catch 一类）；
 *  - chunk 流以 'done' 结尾（finishReason 缺失时补 'stop'），折叠后可还原完整回复。
 */
import { LlmError } from './types.js'
import type {
  LlmChatOptions,
  LlmCompletion,
  LlmFinishReason,
  LlmMessage,
  LlmStreamChunk,
  LlmToolCall,
} from './types.js'
import { buildChatCompletionBody, joinUrl, parseSseData } from './openai-wire.js'

const DEFAULT_TIMEOUT_MS = 120_000

export interface OpenAiLlmConfig {
  baseUrl: string
  apiKey: string
  model: string
  /** 请求超时（毫秒），默认 120s。 */
  timeoutMs?: number
  /** 仅供测试：注入裸 fetch，避免打真实网络。 */
  fetchImpl?: typeof fetch
}

export class OpenAiLlmProvider {
  readonly model: string
  private readonly config: OpenAiLlmConfig
  private readonly fetchImpl: typeof fetch

  constructor(config: OpenAiLlmConfig) {
    if (config.baseUrl === '') throw new LlmError('llm.invalid_config', 'baseUrl 不能为空')
    if (config.apiKey === '') throw new LlmError('llm.invalid_config', 'apiKey 不能为空')
    if (config.model === '') throw new LlmError('llm.invalid_config', 'model 不能为空')
    this.config = config
    this.model = config.model
    this.fetchImpl = config.fetchImpl ?? fetch
  }

  /** 流式对话：产出以 'done' 结尾的 chunk。 */
  async *chatCompletion(
    messages: LlmMessage[],
    options: LlmChatOptions = {},
  ): AsyncGenerator<LlmStreamChunk> {
    const body = buildChatCompletionBody(this.model, messages, options)
    const url = joinUrl(this.config.baseUrl, '/chat/completions')

    let response: Response
    try {
      response = await this.fetchImpl(url, {
        method: 'POST',
        headers: {
          'content-type': 'application/json',
          authorization: `Bearer ${this.config.apiKey}`,
        },
        body: JSON.stringify(body),
        signal: AbortSignal.timeout(this.config.timeoutMs ?? DEFAULT_TIMEOUT_MS),
      })
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error)
      throw new LlmError('llm.upstream_unreachable', message, true)
    }

    if (!response.ok) {
      const detail = await response.text().catch(() => '')
      throw new LlmError(
        'llm.upstream_error',
        `HTTP ${response.status}${detail.length > 0 ? `: ${detail.slice(0, 500)}` : ''}`,
        response.status === 429 || response.status >= 500,
      )
    }

    if (response.body === null) {
      throw new LlmError('llm.empty_stream', '响应没有 body')
    }

    const reader = response.body.getReader()
    const decoder = new TextDecoder()
    let buffer = ''
    let finishReason: LlmFinishReason | undefined
    let chunkCount = 0

    const emit = (chunk: LlmStreamChunk) => {
      chunkCount += 1
      return chunk
    }

    for (;;) {
      const { done, value } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })

      let newlineIndex: number
      while ((newlineIndex = buffer.indexOf('\n')) >= 0) {
        const line = buffer.slice(0, newlineIndex).trim()
        buffer = buffer.slice(newlineIndex + 1)
        if (line === '' || line.startsWith(':')) continue
        if (!line.startsWith('data:')) continue
        const data = line.slice('data:'.length).trim()
        if (data === '') continue

        let frame
        try {
          frame = parseSseData(data)
        } catch (error) {
          throw new LlmError(
            'llm.malformed_stream',
            `SSE 解析失败: ${error instanceof Error ? error.message : String(error)}`,
          )
        }
        if (frame.done) {
          yield emit({ kind: 'done', finishReason: finishReason ?? 'stop' })
          return
        }
        if (frame.chunk === null) continue
        if (frame.chunk.finishReason !== undefined) {
          finishReason = frame.chunk.finishReason as LlmFinishReason
        }
        if (frame.chunk.text !== undefined) {
          yield emit({ kind: 'text_delta', text: frame.chunk.text })
        }
        if (
          frame.chunk.toolCallIndex !== undefined ||
          frame.chunk.toolCallId !== undefined ||
          frame.chunk.toolCallName !== undefined ||
          frame.chunk.argumentsDelta !== undefined
        ) {
          yield emit({
            kind: 'tool_call_delta',
            toolCallIndex: frame.chunk.toolCallIndex,
            toolCallId: frame.chunk.toolCallId,
            toolCallName: frame.chunk.toolCallName,
            argumentsDelta: frame.chunk.argumentsDelta,
          })
        }
      }
    }

    // 流结束但没有 [DONE] 帧
    if (chunkCount === 0) {
      throw new LlmError('llm.empty_stream', '流提前结束且没有产出任何 chunk')
    }
    yield emit({ kind: 'done', finishReason: finishReason ?? 'stop' })
  }

  /** 便捷：把 chunk 流折叠成完整回复（工具调用按 index 拼接 arguments）。 */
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

/** 便捷构造（无需 new + 类型擦除）。 */
export function createOpenAiLlm(config: OpenAiLlmConfig): OpenAiLlmProvider {
  return new OpenAiLlmProvider(config)
}
