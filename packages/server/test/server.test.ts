import { describe, expect, it } from 'vitest'
import type { FastifyInstance } from 'fastify'
import { createServer } from '../src/server.js'
import type { DomainHandlers } from '../src/handlers.js'
import { formatSseEvent } from '../src/events.js'

/** 造一个内存 server 实例（不监听端口）。 */
async function makeServer(handlers?: DomainHandlers): Promise<FastifyInstance> {
  const app = await createServer({ handlers })
  return app
}

/** 信封形状断言。 */
function expectEnvelope(body: unknown, success: boolean, code: string) {
  const env = body as { success: boolean; code: string; message: string }
  expect(env.success).toBe(success)
  expect(env.code).toBe(code)
  expect(typeof env.message).toBe('string')
}

/** 完整闭环：pair → verify → token。 */
async function pairAndToken(app: FastifyInstance): Promise<string> {
  const pairRes = await app.inject({ method: 'POST', url: '/api/auth/pair' })
  expect(pairRes.statusCode).toBe(200)
  const pairEnv = pairRes.json() as { data?: { code?: unknown } }
  expect(typeof pairEnv.data?.code).toBe('string')
  const verifyRes = await app.inject({
    method: 'POST',
    url: '/api/auth/verify',
    payload: { code: pairEnv.data?.code },
  })
  expect(verifyRes.statusCode).toBe(200)
  const verifyEnv = verifyRes.json() as { data?: { token?: unknown } }
  expect(typeof verifyEnv.data?.token).toBe('string')
  return verifyEnv.data?.token as string
}

describe('server 信封出口', () => {
  it('pair 返回 6 位配对码 + 有效期（信封形状）', async () => {
    const app = await makeServer()
    const res = await app.inject({ method: 'POST', url: '/api/auth/pair' })
    expect(res.statusCode).toBe(200)
    const env = res.json() as {
      success: boolean
      code: string
      data?: { code?: unknown; expiresAt?: unknown; ttlSeconds?: unknown }
    }
    expectEnvelope(env, true, 'ok')
    expect(String(env.data?.code)).toMatch(/^\d{6}$/)
    expect(typeof env.data?.expiresAt).toBe('number')
    expect(env.data?.ttlSeconds).toBe(300)
    await app.close()
  })

  it('verify 用配对码换 Bearer token（一次性消费）', async () => {
    const app = await makeServer()
    const pairRes = await app.inject({ method: 'POST', url: '/api/auth/pair' })
    const code = (pairRes.json() as { data?: { code?: string } }).data?.code as string

    const okRes = await app.inject({ method: 'POST', url: '/api/auth/verify', payload: { code } })
    expect(okRes.statusCode).toBe(200)
    const token = (okRes.json() as { data?: { token?: string } }).data?.token
    expect(typeof token).toBe('string')

    // 一次性：同一 code 再用必须失败
    const again = await app.inject({ method: 'POST', url: '/api/auth/verify', payload: { code } })
    expect(again.statusCode).toBe(401)
    expectEnvelope(again.json(), false, 'unauthorized')
    await app.close()
  })

  it('verify 缺 code / 空 code → 400 validation', async () => {
    const app = await makeServer()
    const res = await app.inject({ method: 'POST', url: '/api/auth/verify', payload: {} })
    expect(res.statusCode).toBe(400)
    const env = res.json() as { info?: { field?: string } }
    expectEnvelope(env, false, 'request.validation_failed')
    expect(env.info?.field).toBe('code')
    await app.close()
  })

  it('受保护路由无 token → 401 信封', async () => {
    const app = await makeServer()
    const res = await app.inject({ method: 'GET', url: '/api/today-pages/v2/briefs' })
    expect(res.statusCode).toBe(401)
    expectEnvelope(res.json(), false, 'unauthorized')
    await app.close()
  })

  it('未注入 handler → 501 service.upstream_failed', async () => {
    const app = await makeServer()
    const token = await pairAndToken(app)
    const res = await app.inject({
      method: 'GET',
      url: '/api/today-pages/v2/briefs',
      headers: { authorization: `Bearer ${token}` },
    })
    expect(res.statusCode).toBe(501)
    expectEnvelope(res.json(), false, 'service.upstream_failed')
    await app.close()
  })

  it('chat.send 未注入 → 501；请求体非法 → 400', async () => {
    const app = await makeServer()
    const token = await pairAndToken(app)
    const headers = { authorization: `Bearer ${token}` }

    const bad = await app.inject({
      method: 'POST',
      url: '/api/chat/send',
      headers,
      payload: { text: '' },
    })
    expect(bad.statusCode).toBe(400)
    expectEnvelope(bad.json(), false, 'request.validation_failed')

    const notImpl = await app.inject({
      method: 'POST',
      url: '/api/chat/send',
      headers,
      payload: { text: '你好' },
    })
    expect(notImpl.statusCode).toBe(501)
    expectEnvelope(notImpl.json(), false, 'service.upstream_failed')
    await app.close()
  })

  it('404 → 信封 not_found', async () => {
    const app = await makeServer()
    const res = await app.inject({ method: 'GET', url: '/api/no-such-route' })
    expect(res.statusCode).toBe(404)
    expectEnvelope(res.json(), false, 'not_found')
    await app.close()
  })
})

describe('server 领域路由（注入 handler 后）', () => {
  it('chat.send 注入 → 200 信封 + sendMessageResponse', async () => {
    const handlers: DomainHandlers = {
      chat: {
        send: async (req) => ({
          conversationId: req.conversationId ?? 'conv-1',
          message: {
            id: 'msg-1',
            role: 'assistant',
            parts: [{ type: 'text', text: `echo: ${req.text}` }],
            createdAt: '2026-01-01T00:00:00.000Z',
          },
          taskId: 'task-1',
        }),
      },
    }
    const app = await makeServer(handlers)
    const token = await pairAndToken(app)
    const res = await app.inject({
      method: 'POST',
      url: '/api/chat/send',
      headers: { authorization: `Bearer ${token}` },
      payload: { text: '你好' },
    })
    expect(res.statusCode).toBe(200)
    const env = res.json() as { success: boolean; data?: { message?: { parts?: unknown[] } } }
    expectEnvelope(env, true, 'ok')
    expect(env.data?.message?.parts?.[0]).toEqual({ type: 'text', text: 'echo: 你好' })
    await app.close()
  })

  it('memory/targets GET 注入 → 200 信封', async () => {
    const handlers: DomainHandlers = {
      memory: {
        listTargets: async () => [{ kind: 'aboutUser' }],
      },
    }
    const app = await makeServer(handlers)
    const token = await pairAndToken(app)
    const res = await app.inject({
      method: 'GET',
      url: '/api/memory/targets',
      headers: { authorization: `Bearer ${token}` },
    })
    expect(res.statusCode).toBe(200)
    const env = res.json() as { success: boolean; data?: unknown[] }
    expectEnvelope(env, true, 'ok')
    expect(env.data).toEqual([{ kind: 'aboutUser' }])
    await app.close()
  })

  it('handler 抛错 → 500 service.upstream_failed', async () => {
    const handlers: DomainHandlers = {
      brief: {
        list: async () => {
          throw new Error('boom')
        },
      },
    }
    const app = await makeServer(handlers)
    const token = await pairAndToken(app)
    const res = await app.inject({
      method: 'GET',
      url: '/api/today-pages/v2/briefs',
      headers: { authorization: `Bearer ${token}` },
    })
    expect(res.statusCode).toBe(500)
    expectEnvelope(res.json(), false, 'service.upstream_failed')
    await app.close()
  })
})

describe('server SSE 流式路由', () => {
  it('chat.stream 注入 → text/event-stream + textDelta/toolCall/taskState/done 帧', async () => {
    const handlers: DomainHandlers = {
      chat: {
        stream: async (_req, emit) => {
          emit({ type: 'textDelta', delta: '你' })
          emit({ type: 'textDelta', delta: '好' })
          emit({ type: 'toolCall', callId: 'c1', capabilityId: 'web_search', status: 'in_progress' })
          emit({ type: 'taskState', taskId: 't1', state: 'running' })
        },
      },
    }
    const app = await makeServer(handlers)
    const token = await pairAndToken(app)
    const res = await app.inject({
      method: 'POST',
      url: '/api/chat/stream',
      headers: { authorization: `Bearer ${token}` },
      payload: { text: '讲个笑话' },
    })
    expect(res.statusCode).toBe(200)
    expect(res.headers['content-type']).toContain('text/event-stream')
    const body = res.body
    // 每个事件必须是 event: <type>\ndata: <json>\n\n 格式
    // handler emit 4 个增量事件 + server 追加 done = 5 帧
    const frames = body.split('\n\n').filter((f) => f.length > 0)
    expect(frames).toHaveLength(5)
    expect(frames[0]).toBe('event: textDelta\ndata: {"type":"textDelta","delta":"你"}')
    expect(frames[1]).toBe('event: textDelta\ndata: {"type":"textDelta","delta":"好"}')
    expect(frames[2]).toBe(
      'event: toolCall\ndata: {"type":"toolCall","callId":"c1","capabilityId":"web_search","status":"in_progress"}',
    )
    expect(frames[3]).toBe('event: taskState\ndata: {"type":"taskState","taskId":"t1","state":"running"}')
    expect(frames[4]).toBe('event: done\ndata: {"type":"done"}')
    await app.close()
  })

  it('chat.stream 未注入 → 501 信封（非 SSE）', async () => {
    const app = await makeServer()
    const token = await pairAndToken(app)
    const res = await app.inject({
      method: 'POST',
      url: '/api/chat/stream',
      headers: { authorization: `Bearer ${token}` },
      payload: { text: 'hi' },
    })
    expect(res.statusCode).toBe(501)
    expectEnvelope(res.json(), false, 'service.upstream_failed')
    await app.close()
  })

  it('formatSseEvent 输出 SSE 帧', () => {
    const frame = formatSseEvent({ type: 'done' })
    expect(frame).toBe('event: done\ndata: {"type":"done"}\n\n')
  })
})
