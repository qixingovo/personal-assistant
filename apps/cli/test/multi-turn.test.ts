/**
 * 回归测试：多轮对话不能因为 planner 与对话循环抢 mock 回复队列而失败。
 *
 * 曾经的 bug：MockLlmProvider 顺序消费 replies，而一次 sendMessage 会调两次 LLM
 *（planner 拆解 + 对话循环）。第 2 个任务起 planner 拿到的是自然语言，
 * parsePlanSteps 抛 planner.malformed_response，任务直接 failed（前端表现为
 * taskState 停在 pending/planning 后变红 failed）。
 */
import { describe, expect, it } from 'vitest'
import { createServer } from '@pa/server'
import { MockLlmProvider } from '@pa/llm'
import { createOfflineMockLlm, wire } from '../src/wire.js'

const FIXED_NOW = (): Date => new Date('2026-11-16T03:00:00.000Z')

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

async function start() {
  const app = wire({ dbPath: ':memory:', llm: createOfflineMockLlm(), clock: FIXED_NOW })
  const server = await createServer({ db: app.db, handlers: app.handlers, meta: app.meta })
  const created = await server.inject({ method: 'POST', url: '/api/auth/pair' })
  const code = (created.json() as { data: { code: string } }).data.code
  const verified = await server.inject({ method: 'POST', url: '/api/auth/verify', payload: { code } })
  const token = (verified.json() as { data: { token: string } }).data.token
  return { app, server, auth: { authorization: `Bearer ${token}` } }
}

describe('多轮对话稳定性', () => {
  it('连续 5 轮 SSE 对话全部 completed，不出现 failed', async () => {
    const { app, server, auth } = await start()
    try {
      for (let round = 1; round <= 5; round += 1) {
        const res = await server.inject({
          method: 'POST',
          url: '/api/chat/stream',
          headers: auth,
          payload: { text: `第 ${round} 条消息` },
        })
        expect(res.statusCode).toBe(200)

        const events = parseSse(res.body)
        const states = events
          .filter((e) => e.event === 'taskState')
          .map((e) => String(e.data.state))

        // 每轮都必须跑到 completed，且中途没有 failed
        expect(states, `第 ${round} 轮状态序列: ${states.join('→')}`).toContain('completed')
        expect(states, `第 ${round} 轮不该 failed`).not.toContain('failed')

        // 每轮都应产出实际文本
        const text = events
          .filter((e) => e.event === 'textDelta')
          .map((e) => String(e.data.delta))
          .join('')
        expect(text.length, `第 ${round} 轮没有文本`).toBeGreaterThan(10)
      }
    } finally {
      await server.close()
      app.close()
    }
  })

  it('非流式 send 连续 3 轮也稳定', async () => {
    const { app, server, auth } = await start()
    try {
      for (let round = 1; round <= 3; round += 1) {
        const res = await server.inject({
          method: 'POST',
          url: '/api/chat/send',
          headers: auth,
          payload: { text: `第 ${round} 条` },
        })
        expect(res.statusCode, `第 ${round} 轮: ${res.body}`).toBe(200)
        const data = (res.json() as { data: { message: { parts: Array<{ type: string; text?: string }> } } }).data
        const text = data.message.parts
          .filter((p) => p.type === 'text')
          .map((p) => p.text ?? '')
          .join('')
        expect(text).not.toContain('处理失败')
      }
    } finally {
      await server.close()
      app.close()
    }
  })

  it('mock route：planner 请求（tools 为空）拿到 JSON，对话请求拿到自然语言', async () => {
    const llm = createOfflineMockLlm() as MockLlmProvider

    // planner 风格：无工具
    const planCompletion = await llm.complete([{ role: 'user', content: '拆解目标' }], { tools: [] })
    expect(() => JSON.parse(planCompletion.text)).not.toThrow()

    // 对话风格：带工具声明
    const chatCompletion = await llm.complete([{ role: 'user', content: '你好' }], {
      tools: [{ name: 'memory.search', description: '检索', parameters: {} }],
    })
    expect(() => JSON.parse(chatCompletion.text)).toThrow()
    expect(chatCompletion.text).toContain('离线 mock')
  })

  it('route 返回 undefined 时退回顺序消费（不破坏既有用法）', async () => {
    const llm = new MockLlmProvider({
      model: 'm',
      replies: [
        { kind: 'text', text: '第一条' },
        { kind: 'text', text: '第二条' },
      ],
      route: () => undefined,
    })
    const first = await llm.complete([])
    const second = await llm.complete([])
    expect(first.text).toBe('第一条')
    expect(second.text).toBe('第二条')
  })
})