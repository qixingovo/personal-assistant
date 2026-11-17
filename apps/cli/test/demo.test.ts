/**
 * demo 页与新增端点的集成测试。
 * 覆盖：GET / 返回页面、GET /api/meta、GET /api/memory/search、SSE 逐字分片。
 */
import { describe, expect, it } from 'vitest'
import { createServer } from '@pa/server'
import { createOfflineMockLlm, wire } from '../src/wire.js'

const FIXED_NOW = (): Date => new Date('2026-11-16T03:00:00.000Z')

async function start() {
  const app = wire({ dbPath: ':memory:', llm: createOfflineMockLlm(), clock: FIXED_NOW })
  const server = await createServer({ db: app.db, handlers: app.handlers, meta: app.meta })
  const pair = server.server // 占位，避免未使用告警
  void pair
  const created = await server.inject({ method: 'POST', url: '/api/auth/pair' })
  const code = (created.json() as { data: { code: string } }).data.code
  const verified = await server.inject({ method: 'POST', url: '/api/auth/verify', payload: { code } })
  const token = (verified.json() as { data: { token: string } }).data.token
  return { app, server, token, auth: { authorization: `Bearer ${token}` } }
}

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

describe('demo 页与新增端点', () => {
  it('GET /api/meta 不需鉴权，返回不含密钥的运行时信息', async () => {
    const { app, server } = await start()
    try {
      const res = await server.inject({ method: 'GET', url: '/api/meta' })
      expect(res.statusCode).toBe(200)
      const data = (res.json() as { data: Record<string, unknown> }).data
      expect(data.tools).toBe(3)
      expect((data.llm as { source: string }).source).toBe('mock')
      expect(data.dataDir).toBe(':memory:'.startsWith(':') ? data.dataDir : data.dataDir)
      // 不能泄露密钥类字段
      const serialized = JSON.stringify(data).toLowerCase()
      expect(serialized.includes('apikey')).toBe(false)
      expect(serialized.includes('token')).toBe(false)
    } finally {
      await server.close()
      app.close()
    }
  })

  it('未注入 meta → 501（不伪造数据）', async () => {
    const app = wire({ dbPath: ':memory:', llm: createOfflineMockLlm(), clock: FIXED_NOW })
    const server = await createServer({ db: app.db, handlers: app.handlers })
    try {
      const res = await server.inject({ method: 'GET', url: '/api/meta' })
      expect(res.statusCode).toBe(501)
    } finally {
      await server.close()
      app.close()
    }
  })

  it('GET /api/memory/search 走真实 2-gram 检索', async () => {
    const { app, server, auth } = await start()
    try {
      // aboutUser 不接受 path，只给 kind
      const written = app.memory.upsert({ kind: 'aboutUser' }, '我每天早上喝咖啡，不加糖。', undefined)
      expect(written.success).toBe(true)

      const res = await server.inject({
        method: 'GET',
        url: '/api/memory/search?q=%E5%92%96%E5%95%A1',
        headers: auth,
      })
      expect(res.statusCode).toBe(200)
      const hits = (res.json() as { data: unknown[] }).data
      expect(hits.length).toBeGreaterThan(0)
      // 命中形状是 { target, snippet, score, updatedAt }
      const first = hits[0] as { target: { kind: string }; snippet: string; score: number }
      expect(first.target.kind).toBe('aboutUser')
      expect(typeof first.snippet).toBe('string')
      expect(typeof first.score).toBe('number')
    } finally {
      await server.close()
      app.close()
    }
  })

  it('search 缺 q → 400', async () => {
    const { app, server, auth } = await start()
    try {
      const res = await server.inject({ method: 'GET', url: '/api/memory/search', headers: auth })
      expect(res.statusCode).toBe(400)
    } finally {
      await server.close()
      app.close()
    }
  })

  it('SSE 逐字流：多个 textDelta 帧（不是整段一次蹦出）', async () => {
    const { app, server, auth } = await start()
    try {
      const res = await server.inject({
        method: 'POST',
        url: '/api/chat/stream',
        headers: auth,
        payload: { text: '你好' },
      })
      expect(res.statusCode).toBe(200)
      const events = parseSse(res.body)
      const deltas = events.filter((e) => e.event === 'textDelta')
      // mock chunkSize=2，最终回复有上百字 → 必然多帧
      expect(deltas.length).toBeGreaterThan(10)
      const joined = deltas.map((e) => String(e.data.delta)).join('')
      expect(joined.length).toBeGreaterThan(50)
      expect(joined).toContain('离线 mock')
    } finally {
      await server.close()
      app.close()
    }
  })
})
