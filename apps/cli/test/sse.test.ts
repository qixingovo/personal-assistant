/**
 * SSE 端到端测试 —— /api/chat/stream 走真实 agent 事件流。
 * 断言帧格式（event: <type>\ndata: <json>）与事件语义（taskState/textDelta/done）。
 */
import { describe, expect, it } from 'vitest'
import { createServer } from '@pa/server'
import { createOfflineMockLlm, wire } from '../src/wire.js'

const FIXED_NOW = (): Date => new Date('2026-11-16T03:00:00.000Z')

/** 解析 SSE 响应体成事件数组。 */
function parseSse(body: string): Array<{ event: string; data: Record<string, unknown> }> {
  const out: Array<{ event: string; data: Record<string, unknown> }> = []
  for (const block of body.split('\n\n')) {
    const lines = block.split('\n').filter((l) => l.trim() !== '')
    if (lines.length === 0) continue
    const eventLine = lines.find((l) => l.startsWith('event: '))
    const dataLine = lines.find((l) => l.startsWith('data: '))
    if (eventLine === undefined || dataLine === undefined) continue
    out.push({
      event: eventLine.slice('event: '.length).trim(),
      data: JSON.parse(dataLine.slice('data: '.length)) as Record<string, unknown>,
    })
  }
  return out
}

async function pairToken(server: Awaited<ReturnType<typeof createServer>>): Promise<string> {
  const pair = await server.inject({ method: 'POST', url: '/api/auth/pair' })
  const code = (pair.json() as { data: { code: string } }).data.code
  const verify = await server.inject({ method: 'POST', url: '/api/auth/verify', payload: { code } })
  return (verify.json() as { data: { token: string } }).data.token
}

describe('SSE 流式聊天', () => {
  it('发一条消息 → 收到 taskState / textDelta / done 帧', async () => {
    const app = wire({ dbPath: ':memory:', llm: createOfflineMockLlm(), clock: FIXED_NOW })
    const server = await createServer({ db: app.db, handlers: app.handlers })
    try {
      const token = await pairToken(server)
      const res = await server.inject({
        method: 'POST',
        url: '/api/chat/stream',
        headers: { authorization: `Bearer ${token}` },
        payload: { text: '帮我规划今天' },
      })

      expect(res.statusCode).toBe(200)
      expect(res.headers['content-type']).toContain('text/event-stream')

      const events = parseSse(res.body)
      expect(events.length).toBeGreaterThan(0)

      // 最后一个控制帧必须是 done
      expect(events.at(-1)?.event).toBe('done')

      const names = events.map((e) => e.event)
      expect(names).toContain('taskState')
      expect(names).toContain('textDelta')
      expect(names).not.toContain('error')

      // taskState 覆盖 queued→…→completed 的关键状态
      const states = events.filter((e) => e.event === 'taskState').map((e) => e.data.state)
      expect(states).toContain('pending')
      expect(states).toContain('running')
      expect(states).toContain('completed')
    } finally {
      await server.close()
      app.close()
    }
  })

  it('未带 token → 401（不进入 SSE）', async () => {
    const app = wire({ dbPath: ':memory:', llm: createOfflineMockLlm(), clock: FIXED_NOW })
    const server = await createServer({ db: app.db, handlers: app.handlers })
    try {
      const res = await server.inject({
        method: 'POST',
        url: '/api/chat/stream',
        payload: { text: 'x' },
      })
      expect(res.statusCode).toBe(401)
    } finally {
      await server.close()
      app.close()
    }
  })

  it('请求体非法 → 400（信封错误，非 SSE）', async () => {
    const app = wire({ dbPath: ':memory:', llm: createOfflineMockLlm(), clock: FIXED_NOW })
    const server = await createServer({ db: app.db, handlers: app.handlers })
    try {
      const token = await pairToken(server)
      const res = await server.inject({
        method: 'POST',
        url: '/api/chat/stream',
        headers: { authorization: `Bearer ${token}` },
        payload: { nope: 1 },
      })
      expect(res.statusCode).toBe(400)
      expect((res.json() as { success: boolean }).success).toBe(false)
    } finally {
      await server.close()
      app.close()
    }
  })

  it('事件出口按请求隔离：两次请求各自完整，事件不串台', async () => {
    const app = wire({ dbPath: ':memory:', llm: createOfflineMockLlm(), clock: FIXED_NOW })
    const server = await createServer({ db: app.db, handlers: app.handlers })
    try {
      const token = await pairToken(server)
      const headers = { authorization: `Bearer ${token}` }
      const [first, second] = await Promise.all([
        server.inject({ method: 'POST', url: '/api/chat/stream', headers, payload: { text: '第一件事' } }),
        server.inject({ method: 'POST', url: '/api/chat/stream', headers, payload: { text: '第二件事' } }),
      ])

      for (const res of [first, second]) {
        expect(res.statusCode).toBe(200)
        const events = parseSse(res.body)
        expect(events.at(-1)?.event).toBe('done')
        expect(events.filter((e) => e.event === 'taskState').length).toBeGreaterThan(0)
      }
    } finally {
      await server.close()
      app.close()
    }
  })
})
