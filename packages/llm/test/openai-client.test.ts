import { describe, expect, it } from 'vitest'
import { LlmError } from '../src/types.js'
import type { LlmStreamChunk } from '../src/types.js'
import { OpenAiLlmProvider } from '../src/openai-client.js'

/** 组装一条 SSE 文本响应（fetch 层的原始文本）。 */
function sseText(frames: string[]): string {
  return frames.map((f) => `data: ${f}`).join('\n') + '\n'
}

function jsonFrame(payload: unknown): string {
  return JSON.stringify(payload)
}

describe('OpenAiLlmProvider（注入 fetchImpl，不联网）', () => {
  it('流式返回文本增量并以 done 结束', async () => {
    const stream = new ReadableStream({
      start(controller) {
        controller.enqueue(
          new TextEncoder().encode(
            sseText([
              jsonFrame({ choices: [{ delta: { content: '你好' }, finish_reason: null }] }),
              jsonFrame({ choices: [{ delta: { content: '世界' }, finish_reason: null }] }),
              jsonFrame({ choices: [{ delta: {}, finish_reason: 'stop' }] }),
              '[DONE]',
            ]),
          ),
        )
        controller.close()
      },
    })
    const fetchImpl = async (): Promise<Response> =>
      new Response(stream, { status: 200, headers: { 'content-type': 'text/event-stream' } })

    const provider = new OpenAiLlmProvider({
      baseUrl: 'https://api.example.com/v1',
      apiKey: 'sk-test',
      model: 'model-x',
      fetchImpl,
    })

    const chunks: LlmStreamChunk[] = []
    for await (const chunk of provider.chatCompletion([{ role: 'user', content: 'hi' }])) {
      chunks.push(chunk)
    }

    const text = chunks.filter((c) => c.kind === 'text_delta').map((c) => c.text ?? '').join('')
    expect(text).toBe('你好世界')
    const done = chunks.find((c) => c.kind === 'done')
    expect(done?.finishReason).toBe('stop')
  })

  it('complete() 折叠工具调用（arguments 按 index 拼接）', async () => {
    const stream = new ReadableStream({
      start(controller) {
        const frames = [
          jsonFrame({
            choices: [
              {
                delta: {
                  tool_calls: [
                    { index: 0, id: 'call_1', function: { name: 'calendar.list', arguments: '{"n":' } },
                  ],
                },
                finish_reason: null,
              },
            ],
          }),
          jsonFrame({
            choices: [
              {
                delta: { tool_calls: [{ index: 0, function: { arguments: '1}' } }] },
                finish_reason: null,
              },
            ],
          }),
          jsonFrame({ choices: [{ delta: {}, finish_reason: 'tool_calls' }] }),
          '[DONE]',
        ]
        controller.enqueue(new TextEncoder().encode(sseText(frames)))
        controller.close()
      },
    })
    const fetchImpl = async (): Promise<Response> =>
      new Response(stream, { status: 200, headers: { 'content-type': 'text/event-stream' } })

    const provider = createProvider(fetchImpl)
    const completion = await provider.complete([{ role: 'user', content: '列出日程' }], {
      tools: [{ name: 'calendar.list', description: '列出日程', parameters: {} }],
    })

    expect(completion.finishReason).toBe('tool_calls')
    expect(completion.toolCalls).toHaveLength(1)
    expect(completion.toolCalls[0]).toEqual({ id: 'call_1', name: 'calendar.list', arguments: '{"n":1}' })
    expect(completion.text).toBe('')
  })

  it('网络失败抛 LlmError 且可重试', async () => {
    const fetchImpl = async (): Promise<Response> => {
      throw new TypeError('ECONNREFUSED')
    }
    const provider = createProvider(fetchImpl)
    await expect(provider.complete([{ role: 'user', content: 'hi' }])).rejects.toMatchObject({
      name: 'LlmError',
      code: 'llm.upstream_unreachable',
      retryable: true,
    })
  })

  it('HTTP 500 抛 LlmError', async () => {
    const fetchImpl = async (): Promise<Response> => new Response('oops', { status: 500 })
    const provider = createProvider(fetchImpl)
    await expect(provider.complete([{ role: 'user', content: 'hi' }])).rejects.toMatchObject({
      code: 'llm.upstream_error',
      retryable: true,
    })
  })

  it('流非法 JSON 抛 LlmError', async () => {
    const stream = new ReadableStream({
      start(controller) {
        controller.enqueue(new TextEncoder().encode('data: not-json\n'))
        controller.close()
      },
    })
    const fetchImpl = async (): Promise<Response> =>
      new Response(stream, { status: 200, headers: { 'content-type': 'text/event-stream' } })
    const provider = createProvider(fetchImpl)
    await expect(provider.complete([{ role: 'user', content: 'hi' }])).rejects.toMatchObject({
      code: 'llm.malformed_stream',
    })
  })

  it('空流抛 LlmError', async () => {
    const stream = new ReadableStream({
      start(controller) {
        controller.enqueue(new TextEncoder().encode('data: {"choices":[]}\n'))
        controller.close()
      },
    })
    const fetchImpl = async (): Promise<Response> =>
      new Response(stream, { status: 200, headers: { 'content-type': 'text/event-stream' } })
    const provider = createProvider(fetchImpl)
    await expect(provider.complete([{ role: 'user', content: 'hi' }])).rejects.toMatchObject({
      code: 'llm.empty_stream',
    })
  })

  it('请求体包含 Bearer 认证与工具声明', async () => {
    let captured: { url: string; headers: Headers; body: string } | undefined
    const fetchImpl = async (url: string | URL | Request, init?: RequestInit): Promise<Response> => {
      captured = {
        url: String(url),
        headers: new Headers(init?.headers),
        body: init?.body !== undefined ? String(init.body) : '',
      }
      const stream = new ReadableStream({
        start(controller) {
          controller.enqueue(new TextEncoder().encode('data: [DONE]\n'))
          controller.close()
        },
      })
      return new Response(stream, { status: 200, headers: { 'content-type': 'text/event-stream' } })
    }

    const provider = createProvider(fetchImpl)
    await provider.complete(
      [{ role: 'user', content: 'hi' }],
      { tools: [{ name: 'f', description: 'd', parameters: { type: 'object' } }] },
    )

    expect(captured).toBeDefined()
    expect(captured?.url).toBe('https://api.example.com/v1/chat/completions')
    expect(captured?.headers.get('authorization')).toBe('Bearer sk-test')
    const body = JSON.parse(captured?.body ?? '{}') as { model: string; stream: boolean; tools: unknown[] }
    expect(body.model).toBe('model-x')
    expect(body.stream).toBe(true)
    expect(body.tools).toHaveLength(1)
  })

  it('缺少 body 抛 LlmError', async () => {
    const fetchImpl = async (): Promise<Response> =>
      new Response(null, { status: 200, headers: { 'content-type': 'text/event-stream' } })
    const provider = createProvider(fetchImpl)
    await expect(provider.complete([{ role: 'user', content: 'hi' }])).rejects.toMatchObject({
      code: 'llm.empty_stream',
    })
  })
})

function createProvider(
  fetchImpl: (input: string | URL | Request, init?: RequestInit) => Promise<Response>,
): OpenAiLlmProvider {
  return new OpenAiLlmProvider({
    baseUrl: 'https://api.example.com/v1',
    apiKey: 'sk-test',
    model: 'model-x',
    fetchImpl: fetchImpl as typeof fetch,
  })
}

describe('LlmError', () => {
  it('携带 code 与 retryable', () => {
    const error = new LlmError('llm.upstream_error', 'boom', true)
    expect(error).toBeInstanceOf(Error)
    expect(error.code).toBe('llm.upstream_error')
    expect(error.retryable).toBe(true)
  })
})
