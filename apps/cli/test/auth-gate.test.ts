/**
 * 回归测试：未鉴权端点不能被当作「已配对」的判据。
 *
 * 曾经的 bug：前端用 /api/meta（故意不鉴权，配对前也要能读）判断连接状态，
 * 导致没 token 也显示「已连接」、配对闸门被收起，用户把配对码打进聊天框然后收 401。
 */
import { describe, expect, it } from 'vitest'
import { createServer } from '@pa/server'
import { createOfflineMockLlm, wire } from '../src/wire.js'

const FIXED_NOW = (): Date => new Date('2026-11-16T03:00:00.000Z')

async function start() {
  const app = wire({ dbPath: ':memory:', llm: createOfflineMockLlm(), clock: FIXED_NOW })
  const server = await createServer({ db: app.db, handlers: app.handlers, meta: app.meta })
  return { app, server }
}

describe('鉴权判据', () => {
  it('/api/meta 无 token 也 200（因此不能当连接判据）', async () => {
    const { app, server } = await start()
    try {
      const res = await server.inject({ method: 'GET', url: '/api/meta' })
      expect(res.statusCode).toBe(200)
    } finally {
      await server.close()
      app.close()
    }
  })

  it('/api/memory/targets 无 token → 401（这个才是连接判据）', async () => {
    const { app, server } = await start()
    try {
      const res = await server.inject({ method: 'GET', url: '/api/memory/targets' })
      expect(res.statusCode).toBe(401)
      expect((res.json() as { success: boolean }).success).toBe(false)
    } finally {
      await server.close()
      app.close()
    }
  })

  it('伪造 / 过期 token → 401，前端据此清 token 重新配对', async () => {
    const { app, server } = await start()
    try {
      const res = await server.inject({
        method: 'GET',
        url: '/api/memory/targets',
        headers: { authorization: 'Bearer deadbeefdeadbeefdeadbeefdeadbeef' },
      })
      expect(res.statusCode).toBe(401)
    } finally {
      await server.close()
      app.close()
    }
  })

  it('SSE 无 token → 401（不在流里静默失败）', async () => {
    const { app, server } = await start()
    try {
      const res = await server.inject({
        method: 'POST',
        url: '/api/chat/stream',
        payload: { text: '你好' },
      })
      expect(res.statusCode).toBe(401)
    } finally {
      await server.close()
      app.close()
    }
  })

  it('配对码一次性：同一个码换两次 token，第二次失败', async () => {
    const { app, server } = await start()
    try {
      const created = await server.inject({ method: 'POST', url: '/api/auth/pair' })
      const code = (created.json() as { data: { code: string } }).data.code

      const first = await server.inject({ method: 'POST', url: '/api/auth/verify', payload: { code } })
      expect(first.statusCode).toBe(200)

      const second = await server.inject({ method: 'POST', url: '/api/auth/verify', payload: { code } })
      expect(second.statusCode).not.toBe(200)
      expect((second.json() as { success: boolean }).success).toBe(false)
    } finally {
      await server.close()
      app.close()
    }
  })

  /**
   * 曾经的 bug：cli 里 `new PairAuth().createPair()` 打印的码，与 server 内部
   * 自建的 PairAuth 不是同一个实例，打印出来的码从未被登记 → 前端永远"配对码无效"。
   * 修法是 cli 建一个实例同时交给 server，然后从同一实例发货。
   */
  it('cli 打印的配对码必须能被 server 验证（共享同一个 PairAuth 实例）', async () => {
    const { PairAuth } = await import('@pa/server')
    const app = wire({ dbPath: ':memory:', llm: createOfflineMockLlm(), clock: FIXED_NOW })
    const auth = new PairAuth()
    const server = await createServer({
      db: app.db,
      handlers: app.handlers,
      meta: app.meta,
      auth,
    })
    try {
      // 模拟 cli serve：从共享实例取码并打印
      const printed = auth.createPair()

      const res = await server.inject({
        method: 'POST',
        url: '/api/auth/verify',
        payload: { code: printed.code },
      })
      expect(res.statusCode).toBe(200)
      expect(typeof (res.json() as { data: { token: string } }).data.token).toBe('string')
    } finally {
      await server.close()
      app.close()
    }
  })

  it('不共享实例时（旧写法）打印的码验证失败 —— 固定 bug 语义', async () => {
    const { PairAuth } = await import('@pa/server')
    const { app, server } = await start()
    try {
      // 旧写法：另建一个实例发货
      const orphan = new PairAuth()
      const printed = orphan.createPair()

      const res = await server.inject({
        method: 'POST',
        url: '/api/auth/verify',
        payload: { code: printed.code },
      })
      expect(res.statusCode).toBe(401)
    } finally {
      await server.close()
      app.close()
    }
  })
})
