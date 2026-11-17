import { http, HttpResponse } from 'msw'
import { ok, fail, sendMessageRequestSchema, memoryEditRequestSchema } from '@pa/contract'
import { createMockDb, chatStreamEvents, type MockDb } from './mock-db.js'

/** 统一 envelope JSON 响应助手。 */
function envJson(data: unknown, code = 'ok', message = ''): Response {
  return HttpResponse.json(ok(data, code, message))
}

function envFail(code: string, message: string): Response {
  return HttpResponse.json(fail(code, message))
}

/** MSW handlers：全部 /api/* 由 mock 内存态应答，测试不联网。 */
export function createHandlers(db: MockDb) {
  return [
    // —— 今日卡片流 ——
    http.get('/api/today-pages/v2/batches', () => {
      return envJson({ batches: db.batches.slice(0, 1), hasMore: db.batches.length > 1 })
    }),

    http.get('/api/today-pages/v2/batches/:batchId', ({ params }) => {
      const batchId = params.batchId as string
      const index = db.batches.findIndex((b) => b.batchId === batchId)
      if (index === -1) return envFail('not_found', '批次不存在')
      const next = db.batches[index + 1]
      if (next === undefined) return envFail('not_found', '没有更早的批次')
      // 游标指向刚返回的批：下次从它后面继续；reachedAgeLimit 表示到底，游标置 null
      return envJson({ batch: next, nextBatchId: next.reachedAgeLimit ? null : next.batchId })
    }),

    // —— 聊天 ——
    http.post('/api/chat/send-message', async ({ request }) => {
      const raw = await request.json()
      const parsed = sendMessageRequestSchema.safeParse(raw)
      if (!parsed.success) {
        return envFail('request.validation_failed', '消息请求校验失败')
      }
      const conversationId = db.conversationId ?? `conv-${Date.now()}`
      db.conversationId = conversationId
      const userMessage = {
        id: `m-user-${Date.now()}`,
        role: 'user' as const,
        parts: [{ type: 'text' as const, text: parsed.data.text }],
        createdAt: new Date().toISOString(),
      }
      db.chatMessages.push(userMessage)
      return envJson({
        conversationId,
        message: userMessage,
        taskId: `task-${Date.now()}`,
      })
    }),

    // v1 mock 流：SSE 文本增量（fetch + ReadableStream 在真实端由 server 提供）
    http.post('/api/chat/stream', async ({ request }) => {
      let text = 'mock'
      try {
        const body = (await request.json()) as { text?: unknown }
        if (typeof body.text === 'string' && body.text.length > 0) text = body.text
      } catch {
        // 忽略解析失败，用默认文本
      }
      const encoder = new TextEncoder()
      const body = new ReadableStream<Uint8Array>({
        start(controller) {
          const events = chatStreamEvents(text)
          for (const event of events) {
            controller.enqueue(encoder.encode(`data: ${JSON.stringify(event)}\n\n`))
          }
          controller.close()
        },
      })
      return new HttpResponse(body, {
        headers: {
          'content-type': 'text/event-stream',
          'cache-control': 'no-cache',
        },
      })
    }),

    // —— 记忆 ——
    http.get('/api/memory/targets', () => {
      return envJson({ targets: db.targets })
    }),

    http.get('/api/memory/snapshot', ({ request }) => {
      const url = new URL(request.url)
      const kind = url.searchParams.get('kind')
      const path = url.searchParams.get('path')
      const key = kind === 'memoryFile' ? path ?? '' : 'aboutUser'
      const snapshot = db.snapshots[key]
      if (snapshot === undefined) return envFail('not_found', '快照不存在')
      return envJson({ snapshot })
    }),

    http.post('/api/memory/edit', async ({ request }) => {
      const raw = await request.json()
      const parsed = memoryEditRequestSchema.safeParse(raw)
      if (!parsed.success) {
        return envFail('request.validation_failed', '编辑请求校验失败')
      }
      const key = parsed.data.target.kind === 'memoryFile' ? parsed.data.target.path ?? '' : 'aboutUser'
      const current = db.snapshots[key]
      if (current === undefined) return envFail('not_found', '快照不存在')
      if (current.revision !== parsed.data.baseRevision) {
        return envFail('memory.edit_revision_conflict', 'revision 不匹配')
      }
      const updated = {
        target: parsed.data.target,
        revision: current.revision + 1,
        contentMarkdown: parsed.data.contentMarkdown,
        updatedAt: new Date().toISOString(),
      }
      db.snapshots[key] = updated
      return envJson({ snapshot: updated })
    }),

    // —— 连接器 ——
    http.get('/api/connectors', () => {
      return envJson({ connectors: db.connectors })
    }),

    http.post('/api/connectors/:id/connect', ({ params }) => {
      const id = params.id as string
      const connector = db.connectors.find((c) => c.id === id)
      if (connector === undefined) return envFail('not_found', '连接器不存在')
      connector.status = 'connected'
      return envJson({ connector })
    }),

    http.post('/api/connectors/:id/disconnect', ({ params }) => {
      const id = params.id as string
      const connector = db.connectors.find((c) => c.id === id)
      if (connector === undefined) return envFail('not_found', '连接器不存在')
      connector.status = 'disconnected'
      return envJson({ connector })
    }),
  ]
}
