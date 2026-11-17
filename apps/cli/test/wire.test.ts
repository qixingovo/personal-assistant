/**
 * 组合根集成测试 —— 验证「装配」这件事本身：
 *   wire() 把 memory / brief / tools / llm / planner / agent 装成 DomainHandlers，
 *   注入 Fastify 后走真实 HTTP 语义（inject，不监听端口、不联网）。
 *
 * 这是 M4 联调的核心验收：单包绿 ≠ 拼得起来。
 */
import { describe, expect, it } from 'vitest'
import { createServer } from '@pa/server'
import { createOfflineMockLlm, resolveDataDir, selectLlm, wire } from '../src/wire.js'

/** 固定时钟：所有断言不依赖系统时间。 */
const FIXED_NOW = (): Date => new Date('2026-11-16T03:00:00.000Z')

describe('wire 组合根', () => {
  it('resolveDataDir 默认落 LOCALAPPDATA\\pa，PA_HOME 可覆盖', () => {
    expect(resolveDataDir({ LOCALAPPDATA: 'C:\\Users\\X\\AppData\\Local' })).toContain('pa')
    expect(resolveDataDir({ PA_HOME: 'D:\\pa-data', LOCALAPPDATA: 'C:\\x' })).toBe('D:\\pa-data')
    // 无 PA_HOME 且无 LOCALAPPDATA → 回退 HOME
    expect(resolveDataDir({ HOME: '/home/u' })).toContain('.local')
  })

  it('selectLlm：无环境变量 → mock；三件套齐备 → OpenAI 兼容', () => {
    expect(selectLlm({}).source).toBe('mock')
    const configured = selectLlm({
      PA_LLM_BASE_URL: 'https://api.example.com/v1',
      PA_LLM_API_KEY: 'sk-test',
      PA_LLM_MODEL: 'gpt-4o-mini',
    })
    expect(configured.source).toBe('openai-compatible')
    expect(configured.provider.model).toBe('gpt-4o-mini')
    // 缺一项仍回 mock（不半配置连网）
    expect(selectLlm({ PA_LLM_BASE_URL: 'https://x/v1', PA_LLM_API_KEY: 'sk' }).source).toBe('mock')
  })

  it('装配出的对象图：工具注册、memory 可写可搜、brief 可批次', async () => {
    const app = wire({ dbPath: ':memory:', llm: createOfflineMockLlm(), clock: FIXED_NOW })
    try {
      // 内置工具 3 个（calendar.list / memory.search / note.save）
      expect(app.tools.list().length).toBe(3)
      expect(app.tools.get('memory.search')).toBeDefined()

      // memory：写入 about-user 后中文检索命中（走 FTS5 2-gram）
      const upsert = app.memory.upsert({ kind: 'aboutUser' }, '我喜欢喝咖啡，周末去爬山。')
      expect(upsert.success).toBe(true)
      const hits = app.memory.search('咖啡')
      expect(hits.success).toBe(true)
      expect((hits.data ?? []).length).toBeGreaterThan(0)

      // brief：空库时 listBatches 生成今日批次；此时已写入 1 条记忆 → 应带记忆概览卡
      const batches = await app.handlers.brief?.listBatches?.()
      expect(Array.isArray(batches)).toBe(true)
      expect(batches?.length).toBe(1)
      const first = batches?.[0] as { cards?: Array<{ widgetId?: string }>; naturalDay?: string }
      expect(first.naturalDay).toBe('2026-11-16')
      // 卡片由真实记忆驱动，不是空数组也不是假样例
      const widgets = (first.cards ?? []).map((c) => c.widgetId)
      expect(widgets).toContain('memory.overview')
    } finally {
      app.close()
    }
  })

  it('memory.search 工具走真实记忆（tools 不认识 memory，装配层桥接）', async () => {
    const app = wire({ dbPath: ':memory:', llm: createOfflineMockLlm(), clock: FIXED_NOW })
    try {
      app.memory.upsert({ kind: 'aboutUser' }, '我的猫叫豆豆，喜欢爬窗帘。')
      const result = await app.invoker.invoke({
        invocationId: 'inv_1',
        capabilityId: 'memory.search',
        args: { query: '豆豆' },
      })
      expect(result.status).toBe('ok')
      const payload = result.result as { hits?: unknown[] }
      expect(Array.isArray(payload.hits)).toBe(true)
      expect((payload.hits ?? []).length).toBeGreaterThan(0)
    } finally {
      app.close()
    }
  })

  it('HTTP 端到端：pair → verify → memory targets 增删查', async () => {
    const app = wire({ dbPath: ':memory:', llm: createOfflineMockLlm(), clock: FIXED_NOW })
    const server = await createServer({ db: app.db, handlers: app.handlers })
    try {
      const pairRes = await server.inject({ method: 'POST', url: '/api/auth/pair' })
      expect(pairRes.statusCode).toBe(200)
      const code = (pairRes.json() as { data: { code: string } }).data.code

      const verifyRes = await server.inject({
        method: 'POST',
        url: '/api/auth/verify',
        payload: { code },
      })
      expect(verifyRes.statusCode).toBe(200)
      const token = (verifyRes.json() as { data: { token: string } }).data.token
      const auth = { authorization: `Bearer ${token}` }

      // 未带 token → 401
      expect((await server.inject({ method: 'GET', url: '/api/memory/targets' })).statusCode).toBe(401)

      // 带 token → 真实 memory.list（初始只有 about-user 单篇或空）
      const listRes = await server.inject({ method: 'GET', url: '/api/memory/targets', headers: auth })
      expect(listRes.statusCode).toBe(200)
      const listBody = listRes.json() as { success: boolean; data: unknown[] }
      expect(listBody.success).toBe(true)
      expect(Array.isArray(listBody.data)).toBe(true)

      // 建一个 memoryFile target（契约要求 path 为以 / 开头的安全绝对路径）
      const createRes = await server.inject({
        method: 'POST',
        url: '/api/memory/targets',
        headers: auth,
        payload: { kind: 'memoryFile', path: '/projects/pa.md' },
      })
      expect(createRes.statusCode).toBe(200)

      const after = await server.inject({ method: 'GET', url: '/api/memory/targets', headers: auth })
      const afterBody = after.json() as { data: Array<{ kind: string; path?: string }> }
      expect(afterBody.data.some((t) => t.kind === 'memoryFile' && t.path === '/projects/pa.md')).toBe(true)
    } finally {
      await server.close()
      app.close()
    }
  })

  it('HTTP 端到端：briefs 列表 + batches 走真实 BriefService', async () => {
    const app = wire({ dbPath: ':memory:', llm: createOfflineMockLlm(), clock: FIXED_NOW })
    const server = await createServer({ db: app.db, handlers: app.handlers })
    try {
      const pair = await server.inject({ method: 'POST', url: '/api/auth/pair' })
      const code = (pair.json() as { data: { code: string } }).data.code
      const verify = await server.inject({ method: 'POST', url: '/api/auth/verify', payload: { code } })
      const token = (verify.json() as { data: { token: string } }).data.token
      const auth = { authorization: `Bearer ${token}` }

      const briefs = await server.inject({ method: 'GET', url: '/api/today-pages/v2/briefs', headers: auth })
      expect(briefs.statusCode).toBe(200)
      expect((briefs.json() as { success: boolean }).success).toBe(true)

      const batches = await server.inject({ method: 'GET', url: '/api/today-pages/v2/batches', headers: auth })
      expect(batches.statusCode).toBe(200)
      const batchBody = batches.json() as { success: boolean; data: Array<{ batchId: string; naturalDay: string }> }
      expect(batchBody.success).toBe(true)
      expect(batchBody.data.length).toBe(1)
      // 固定时钟 → naturalDay 稳定可断言
      expect(batchBody.data[0]?.naturalDay).toBe('2026-11-16')
    } finally {
      await server.close()
      app.close()
    }
  })

  it('HTTP 端到端：chat/send 跑完 agent 循环并返回任务', async () => {
    const app = wire({ dbPath: ':memory:', llm: createOfflineMockLlm(), clock: FIXED_NOW })
    const server = await createServer({ db: app.db, handlers: app.handlers })
    try {
      const pair = await server.inject({ method: 'POST', url: '/api/auth/pair' })
      const code = (pair.json() as { data: { code: string } }).data.code
      const verify = await server.inject({ method: 'POST', url: '/api/auth/verify', payload: { code } })
      const token = (verify.json() as { data: { token: string } }).data.token

      const res = await server.inject({
        method: 'POST',
        url: '/api/chat/send',
        headers: { authorization: `Bearer ${token}` },
        payload: { text: '帮我规划今天' },
      })
      expect(res.statusCode).toBe(200)
      const body = res.json() as {
        success: boolean
        data: { conversationId: string; taskId?: string; message: { role: string; parts: Array<{ type: string; text?: string }> } }
      }
      expect(body.success).toBe(true)
      expect(body.data.taskId).toMatch(/^task_/)
      expect(body.data.message.role).toBe('assistant')
      expect(body.data.message.parts.some((p) => p.type === 'text')).toBe(true)
    } finally {
      await server.close()
      app.close()
    }
  })
})
