/**
 * SSE 流式封装：fetch + ReadableStream（不用 EventSource，便于测试与 POST 请求体）。
 * v1 由 MSW mock 端点提供流；生产端形状对齐后无缝替换 baseUrl。
 */

export type StreamEvent =
  | { type: 'text_delta'; delta: string }
  | { type: 'message'; part: unknown }
  | { type: 'done' }

export interface ChatStreamHandlers {
  onDelta: (delta: string) => void
  onPart: (part: unknown) => void
  onDone: () => void
  onError: (error: unknown) => void
}

/** 订阅聊天流；返回中止函数。 */
export function subscribeChatStream(
  path: string,
  body: unknown,
  handlers: ChatStreamHandlers,
): () => void {
  const controller = new AbortController()
  void (async () => {
    try {
      const resp = await fetch(path, {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify(body),
        signal: controller.signal,
      })
      if (!resp.ok || resp.body === null) {
        handlers.onError(new Error(`流请求失败：HTTP ${resp.status}`))
        return
      }
      const reader = resp.body.getReader()
      const decoder = new TextDecoder()
      let buffer = ''
      for (;;) {
        const { done, value } = await reader.read()
        if (done) break
        buffer += decoder.decode(value, { stream: true })
        let boundary = buffer.indexOf('\n\n')
        while (boundary !== -1) {
          const eventText = buffer.slice(0, boundary)
          buffer = buffer.slice(boundary + 2)
          const finished = dispatchSseEvent(eventText, handlers)
          if (finished) return // done 事件即终止
          boundary = buffer.indexOf('\n\n')
        }
      }
      // 尾部残余事件（无空行结尾时）
      if (buffer.trim().length > 0) {
        const finished = dispatchSseEvent(buffer, handlers)
        if (finished) return
      }
      handlers.onDone()
    } catch (err) {
      if (err instanceof DOMException && err.name === 'AbortError') return
      handlers.onError(err)
    }
  })()
  return () => controller.abort()
}

/** 解析单个 SSE 事件块（event:/data: 行），派发给处理器。返回 true 表示收到 done（应终止流）。 */
export function dispatchSseEvent(eventText: string, handlers: ChatStreamHandlers): boolean {
  let data = ''
  for (const line of eventText.split('\n')) {
    if (line.startsWith('data:')) {
      const payload = line.slice(5).trimStart()
      data += payload
    }
  }
  if (data.length === 0) return false
  let parsed: unknown
  try {
    parsed = JSON.parse(data)
  } catch {
    return false // 忽略无法解析的数据行
  }
  const evt = parsed as StreamEvent
  if (evt.type === 'text_delta' && typeof evt.delta === 'string') {
    handlers.onDelta(evt.delta)
    return false
  } else if (evt.type === 'message') {
    handlers.onPart(evt.part)
    return false
  } else if (evt.type === 'done') {
    handlers.onDone()
    return true
  }
  return false
}
