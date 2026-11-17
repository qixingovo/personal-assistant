import { describe, expect, it } from 'vitest'
import { dispatchSseEvent, subscribeChatStream } from '../src/lib/sse.js'
import type { StreamEvent } from '../src/lib/sse.js'

describe('dispatchSseEvent', () => {
  it('解析 text_delta 事件并回调 onDelta', () => {
    const deltas: string[] = []
    const parts: unknown[] = []
    let done = 0
    dispatchSseEvent('data: {"type":"text_delta","delta":"你好"}', {
      onDelta: (d) => deltas.push(d),
      onPart: (p) => parts.push(p),
      onDone: () => done++,
      onError: () => {},
    })
    expect(deltas).toEqual(['你好'])
    expect(parts).toEqual([])
    expect(done).toBe(0)
  })

  it('解析 message 事件并回调 onPart', () => {
    const parts: unknown[] = []
    dispatchSseEvent('data: {"type":"message","part":{"type":"text","text":"hi"}}', {
      onDelta: () => {},
      onPart: (p) => parts.push(p),
      onDone: () => {},
      onError: () => {},
    })
    expect(parts).toHaveLength(1)
    expect(parts[0]).toEqual({ type: 'text', text: 'hi' })
  })

  it('解析 done 事件', () => {
    let done = 0
    dispatchSseEvent('data: {"type":"done"}', {
      onDelta: () => {},
      onPart: () => {},
      onDone: () => done++,
      onError: () => {},
    })
    expect(done).toBe(1)
  })

  it('忽略无 data 的块与非法 JSON', () => {
    const deltas: string[] = []
    const handler = {
      onDelta: (d: string) => deltas.push(d),
      onPart: () => {},
      onDone: () => {},
      onError: () => {},
    }
    dispatchSseEvent(': keepalive comment', handler)
    dispatchSseEvent('data: {broken json', handler)
    expect(deltas).toEqual([])
  })
})

describe('subscribeChatStream', () => {
  it('真实 fetch 流：逐块收 delta、收 message、收 done', async () => {
    // 用本地 ReadableStream 模拟 SSE 端点（无网络）
    const encoder = new TextEncoder()
    const stream = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(encoder.encode('data: {"type":"text_delta","delta":"A"}\n\n'))
        controller.enqueue(encoder.encode('data: {"type":"text_delta","delta":"B"}\n\n'))
        controller.enqueue(encoder.encode('data: {"type":"done"}\n\n'))
        controller.close()
      },
    })
    const originalFetch = globalThis.fetch
    globalThis.fetch = (async () => {
      return new Response(stream, { headers: { 'content-type': 'text/event-stream' } })
    }) as typeof fetch

    const deltas: string[] = []
    const parts: unknown[] = []
    let doneCount = 0
    const stop = subscribeChatStream('/fake-stream', { text: 'x' }, {
      onDelta: (d) => deltas.push(d),
      onPart: (p) => parts.push(p),
      onDone: () => doneCount++,
      onError: () => {},
    })

    // 等待流结束
    await new Promise((resolve) => setTimeout(resolve, 50))
    stop()
    globalThis.fetch = originalFetch

    expect(deltas).toEqual(['A', 'B'])
    expect(parts).toEqual([])
    expect(doneCount).toBe(1)
  })

  it('HTTP 错误时回调 onError', async () => {
    const originalFetch = globalThis.fetch
    globalThis.fetch = (async () => new Response('boom', { status: 500 })) as typeof fetch

    const errors: unknown[] = []
    const stop = subscribeChatStream('/fail-stream', {}, {
      onDelta: () => {},
      onPart: () => {},
      onDone: () => {},
      onError: (e) => errors.push(e),
    })

    await new Promise((resolve) => setTimeout(resolve, 50))
    stop()
    globalThis.fetch = originalFetch

    expect(errors).toHaveLength(1)
  })
})
