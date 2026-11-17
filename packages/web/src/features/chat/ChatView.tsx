import { useCallback, useRef, useState } from 'react'
import type { MessagePart } from '@pa/contract'
import { sendMessage, streamChat, parseStreamPart, buildUserMessage } from './api.js'
import { MessagePartView } from './MessagePartView.js'

interface ChatEntry {
  id: string
  role: 'user' | 'assistant'
  parts: MessagePart[]
  /** 流式进行中的文本（增量累积）。 */
  streamingText?: string
  isStreaming?: boolean
}

/** 圆形发送按钮：内联 SVG，零依赖。 */
function SendIcon() {
  return (
    <svg
      width="18"
      height="18"
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      <path d="M12 19V5" />
      <path d="m5.5 11.5 6.5-6.5 6.5 6.5" />
    </svg>
  )
}

/** 加号（添加附件）：内联 SVG。 */
function PlusIcon() {
  return (
    <svg
      width="18"
      height="18"
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.8"
      strokeLinecap="round"
      aria-hidden="true"
    >
      <path d="M12 5v14" />
      <path d="M5 12h14" />
    </svg>
  )
}

export function ChatView() {
  const [entries, setEntries] = useState<ChatEntry[]>([])
  const [input, setInput] = useState('')
  const [sending, setSending] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const abortRef = useRef<(() => void) | null>(null)

  const appendEntry = useCallback((entry: ChatEntry) => {
    setEntries((prev) => [...prev, entry])
  }, [])

  const patchEntry = useCallback((id: string, patch: Partial<ChatEntry> | ((prev: ChatEntry) => Partial<ChatEntry>)) => {
    setEntries((prev) =>
      prev.map((e) => {
        if (e.id !== id) return e
        const p = typeof patch === 'function' ? patch(e) : patch
        return { ...e, ...p }
      }),
    )
  }, [])

  const handleSend = useCallback(async () => {
    const text = input.trim()
    if (text.length === 0 || sending) return
    setSending(true)
    setError(null)
    const userMsg = buildUserMessage(text)
    appendEntry({ id: userMsg.id, role: 'user', parts: userMsg.parts })
    setInput('')

    try {
      // 1) 发送请求（统一信封），拿 conversationId
      const resp = await sendMessage({ text })
      const assistantId = `assistant-${resp.conversationId}-${Date.now()}`
      appendEntry({ id: assistantId, role: 'assistant', parts: [], streamingText: '', isStreaming: true })

      // 2) 订阅 SSE 流：增量文本累积 + 最终 message part
      const stop = streamChat(
        { conversationId: resp.conversationId, text },
        {
          onDelta: (delta) => {
            patchEntry(assistantId, (e) => ({ streamingText: (e.streamingText ?? '') + delta }))
          },
          onPart: (part) => {
            const parsed = parseStreamPart(part)
            if (parsed === null) return
            patchEntry(assistantId, (e) => ({ parts: [...e.parts, parsed] }))
          },
          onDone: () => {
            patchEntry(assistantId, (e) => {
              const hasTextPart = e.parts.some((p) => p.type === 'text')
              return {
                isStreaming: false,
                streamingText: undefined,
                parts:
                  !hasTextPart && e.streamingText !== undefined && e.streamingText.length > 0
                    ? [...e.parts, { type: 'text', text: e.streamingText }]
                    : e.parts,
              }
            })
            abortRef.current = null
          },
          onError: (err) => {
            setError(err instanceof Error ? err.message : '连接已中断。别担心，你的数据很安全。')
            patchEntry(assistantId, { isStreaming: false, streamingText: undefined })
            abortRef.current = null
          },
        },
      )
      abortRef.current = stop
    } catch (err) {
      setError(err instanceof Error ? err.message : '发送失败')
    } finally {
      setSending(false)
    }
  }, [input, sending, appendEntry, patchEntry])

  const stopStreaming = useCallback(() => {
    abortRef.current?.()
    abortRef.current = null
  }, [])

  return (
    <div className="flex flex-col">
      <div className="min-h-[52vh] flex-1 space-y-5 pb-4">
        {entries.length === 0 && (
          <p className="py-16 text-center text-[13px] text-muted">暂无文字消息</p>
        )}

        {entries.map((entry) =>
          entry.role === 'user' ? (
            <div key={entry.id} className="flex justify-end">
              <div className="max-w-[80%] rounded-3xl bg-ink px-4 py-3 text-white">
                {entry.parts.map((part, i) => (
                  <div key={`${entry.id}-part-${i}`}>
                    <MessagePartView part={part} tone="user" />
                  </div>
                ))}
              </div>
            </div>
          ) : (
            <div key={entry.id} className="max-w-full">
              {entry.parts.map((part, i) => (
                <div key={`${entry.id}-part-${i}`}>
                  <MessagePartView part={part} tone="assistant" />
                </div>
              ))}
              {entry.isStreaming === true && (
                <div className="flex items-start gap-2">
                  <p className="whitespace-pre-wrap text-[14px] leading-relaxed text-ink">
                    {entry.streamingText ?? ''}
                    <span className="ml-0.5 inline-block animate-pulse text-faint">▍</span>
                  </p>
                  <button
                    type="button"
                    onClick={stopStreaming}
                    className="mt-0.5 shrink-0 rounded-2xl bg-press px-2.5 py-1 text-[11px] font-medium text-muted transition-colors hover:text-ink"
                  >
                    停止
                  </button>
                </div>
              )}
            </div>
          ),
        )}
      </div>

      {error !== null && (
        <p role="alert" className="mb-3 rounded-2xl bg-danger-soft px-4 py-2.5 text-[13px] text-danger">
          {error}
        </p>
      )}

      <form
        className="sticky bottom-0 bg-canvas pb-2"
        onSubmit={(e) => {
          e.preventDefault()
          void handleSend()
        }}
      >
        <div className="flex items-end gap-2 rounded-3xl bg-surface px-2 py-2 shadow-card">
          <button
            type="button"
            aria-label="添加附件"
            className="grid size-9 shrink-0 place-items-center rounded-full text-muted transition-colors hover:bg-press hover:text-ink"
          >
            <PlusIcon />
          </button>
          <textarea
            value={input}
            onChange={(e) => setInput(e.target.value)}
            rows={1}
            placeholder="点击输入或按住说话…"
            className="max-h-32 min-h-9 flex-1 resize-none bg-transparent py-1.5 text-[14px] leading-relaxed text-ink placeholder:text-faint focus:outline-none"
          />
          <button
            type="submit"
            aria-label="发送"
            disabled={sending || input.trim().length === 0}
            className="grid size-9 shrink-0 place-items-center rounded-full bg-ink text-white transition-opacity disabled:opacity-25"
          >
            <SendIcon />
          </button>
        </div>
      </form>
    </div>
  )
}