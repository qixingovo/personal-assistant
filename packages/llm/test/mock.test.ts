import { describe, expect, it } from 'vitest'
import { LlmError } from '../src/types.js'
import type { LlmCompletion, LlmMessage } from '../src/types.js'
import { MockLlmProvider } from '../src/mock.js'

describe('MockLlmProvider', () => {
  it('文本回复：折叠出完整文本与 stop', async () => {
    const provider = new MockLlmProvider({
      model: 'mock-1',
      replies: [{ kind: 'text', text: '你好，世界' }],
    })
    const completion = await provider.complete([{ role: 'user', content: 'hi' }])
    expect(completion.text).toBe('你好，世界')
    expect(completion.finishReason).toBe('stop')
    expect(completion.model).toBe('mock-1')
    expect(completion.chunkCount).toBe(2) // text_delta + done
  })

  it('工具调用序列：按 index 还原多个调用', async () => {
    const provider = new MockLlmProvider({
      model: 'mock-1',
      replies: [
        {
          kind: 'tool',
          text: '开始处理',
          toolCalls: [
            { id: 'c1', name: 'calendar.list', arguments: '{"n":1}' },
            { id: 'c2', name: 'memory.search', arguments: '{"q":"x"}' },
          ],
        },
      ],
    })
    const completion = await provider.complete([{ role: 'user', content: 'hi' }])
    expect(completion.text).toBe('开始处理')
    expect(completion.finishReason).toBe('tool_calls')
    expect(completion.toolCalls).toHaveLength(2)
    expect(completion.toolCalls[0]).toEqual({ id: 'c1', name: 'calendar.list', arguments: '{"n":1}' })
    expect(completion.toolCalls[1]).toEqual({ id: 'c2', name: 'memory.search', arguments: '{"q":"x"}' })
  })

  it('失败回复抛 LlmError', async () => {
    const provider = new MockLlmProvider({
      model: 'mock-1',
      replies: [{ kind: 'failure', code: 'llm.upstream_error', message: 'boom', retryable: true }],
    })
    await expect(provider.complete([{ role: 'user', content: 'hi' }])).rejects.toMatchObject({
      name: 'LlmError',
      code: 'llm.upstream_error',
      retryable: true,
    })
  })

  it('顺序消费脚本，超出时复用最后一个', async () => {
    const provider = new MockLlmProvider({
      model: 'mock-1',
      replies: [
        { kind: 'text', text: '第一轮' },
        { kind: 'text', text: '第二轮' },
      ],
    })
    expect((await provider.complete([{ role: 'user', content: 'a' }])).text).toBe('第一轮')
    expect((await provider.complete([{ role: 'user', content: 'b' }])).text).toBe('第二轮')
    expect((await provider.complete([{ role: 'user', content: 'c' }])).text).toBe('第二轮')
    expect(provider.calls).toBe(3)
  })

  it('hook 能读到请求快照', async () => {
    let seen: readonly LlmMessage[] | undefined
    const provider = new MockLlmProvider({
      model: 'mock-1',
      replies: [{ kind: 'text', text: 'ok' }],
      hook: (info) => {
        seen = info.messages
      },
    })
    await provider.complete([{ role: 'user', content: '问题' }])
    expect(seen).toEqual([{ role: 'user', content: '问题' }])
    expect(provider.recordedMessages(0)).toEqual([{ role: 'user', content: '问题' }])
  })

  it('无脚本时抛 LlmError', async () => {
    const provider = new MockLlmProvider({ model: 'mock-1', replies: [] })
    await expect(provider.complete([{ role: 'user', content: 'hi' }])).rejects.toBeInstanceOf(LlmError)
  })

  it('流式遍历直接可用（async generator）', async () => {
    const provider = new MockLlmProvider({
      model: 'mock-1',
      replies: [{ kind: 'tool', toolCalls: [{ id: 'c1', name: 'f', arguments: '{}' }] }],
    })
    const chunks: Array<{ kind: string }> = []
    for await (const chunk of provider.chatCompletion([{ role: 'user', content: 'hi' }])) {
      chunks.push(chunk)
    }
    expect(chunks.map((c) => c.kind)).toEqual(['tool_call_delta', 'done'])
  })
})

describe('Mock 与 OpenAi complete 语义一致', () => {
  it('折叠结果形状一致', async () => {
    const provider = new MockLlmProvider({
      model: 'mock-1',
      replies: [{ kind: 'tool', toolCalls: [{ id: 'c1', name: 'f', arguments: '{"a":1}' }] }],
    })
    const completion: LlmCompletion = await provider.complete([{ role: 'user', content: 'hi' }])
    expect(completion.text).toBe('')
    expect(completion.toolCalls).toHaveLength(1)
  })
})
