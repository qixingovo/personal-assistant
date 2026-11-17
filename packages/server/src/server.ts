/**
 * Fastify 5 网关 —— 统一信封出口 + SSE 流 + 配对码鉴权骨架。
 * 所有 JSON 路由返回 envelopeSchema 形状；错误用 fail(code, message, info?)。
 */
import type { Db } from '@pa/db'
import type { FastifyInstance, FastifyReply } from 'fastify'
import Fastify from 'fastify'
import {
  fail,
  memoryTargetSchema,
  ok,
  PA_ERROR_CODES,
  sendMessageRequestSchema,
} from '@pa/contract'
import { PairAuth, type PairAuthOptions } from './auth.js'
import { formatSseEvent, SSE_HEADERS, type StreamEmitter } from './events.js'
import type { DomainHandlers } from './handlers.js'

export interface ServerOptions {
  /** @pa/db 实例（领域包就绪后消费；骨架阶段仅持有）。 */
  db?: Db
  /** 领域注入点（可缺省，未注入槽位返回 501）。 */
  handlers?: DomainHandlers
  /** 配对码鉴权选项。 */
  pairAuth?: PairAuthOptions
  /**
   * 复用外部 PairAuth 实例（CLI 需要在启动时生成配对码打印给用户）。
   * 不传则按 pairAuth 选项内部新建。传了就以它为准，避免"打印的码和 server
   * 内部登记的码不是同一份"这种分裂。
   */
  auth?: PairAuth
  /** 监听端口；不传则不监听（配合 fastify.inject 测试）。 */
  port?: number
  /** 监听地址，默认 127.0.0.1。 */
  host?: string
  /**
   * 运行时元信息（不鉴权）。供前端配对前展示数据目录 / 模型 / 工具数。
   * 不得包含密钥等敏感字段。
   */
  meta?: () => AppMeta | Promise<AppMeta>
  /** 额外路由注册（demo 页面等），在兜底 404 之前调用。 */
  extend?: (app: FastifyInstance) => void | Promise<void>
}

/** 前端可见的运行时元信息（不含敏感数据）。 */
export interface AppMeta {
  dataDir: string
  llm: { source: string; model: string }
  tools: number
  version: string
}

/**
 * 启动 Fastify 网关。不传 port 时只构建实例（fastify.inject 用）。
 */
export async function createServer(options: ServerOptions = {}): Promise<FastifyInstance> {
  const app = Fastify({ logger: false })
  const handlers = options.handlers ?? {}
  const chat = handlers.chat ?? {}
  const brief = handlers.brief ?? {}
  const memory = handlers.memory ?? {}
  const pairAuth = options.auth ?? new PairAuth(options.pairAuth ?? {})

  const sendJson = (reply: FastifyReply, status: number, envelope: unknown): void => {
    reply.code(status).send(envelope)
  }
  const upstreamUnavailable = (slot: string) =>
    fail(PA_ERROR_CODES.server.upstreamFailed, `${slot} 未注入（领域包开发中）`)
  const upstreamError = (slot: string, error: unknown) =>
    fail(PA_ERROR_CODES.server.upstreamFailed, `${slot} 失败：${errorMessage(error)}`)
  const invalidBody = (message: string, field: string) =>
    fail(PA_ERROR_CODES.server.validationFailed, message, { field })

  // ---------- 配对码鉴权 ----------

  app.post('/api/auth/pair', async (_request, reply) => {
    const pair = pairAuth.createPair()
    sendJson(
      reply,
      200,
      ok(
        { code: pair.code, expiresAt: pair.expiresAt, ttlSeconds: pairAuth.ttlSeconds },
        'ok',
        '配对码已生成',
      ),
    )
  })

  app.post('/api/auth/verify', async (request, reply) => {
    const body = request.body as { code?: unknown } | null
    if (typeof body?.code !== 'string' || body.code.length === 0) {
      sendJson(reply, 400, invalidBody('请求体必须包含非空 code 字段', 'code'))
      return
    }
    const result = pairAuth.verifyPair(body.code)
    if (result === null) {
      sendJson(reply, 401, fail('unauthorized', '配对码无效或已过期'))
      return
    }
    sendJson(reply, 200, ok(result, 'ok', '配对成功'))
  })

  // ---------- 受保护路由（Bearer token） ----------

  await app.register(async (protectedApp) => {
    protectedApp.addHook('preHandler', (request, reply, done) => {
      const header = request.headers.authorization
      const token = header?.startsWith('Bearer ') ? header.slice('Bearer '.length) : null
      if (token === null || !pairAuth.isValidToken(token)) {
        sendJson(reply, 401, fail('unauthorized', '缺少或无效的 Bearer token'))
        return
      }
      done()
    })

    // ----- 聊天 -----

    protectedApp.post('/api/chat/send', async (request, reply) => {
      const parsed = sendMessageRequestSchema.safeParse(request.body)
      if (!parsed.success) {
        sendJson(reply, 400, invalidBody('请求体不符合 sendMessageRequest', 'body'))
        return
      }
      if (chat.send === undefined) {
        sendJson(reply, 501, upstreamUnavailable('chat.send'))
        return
      }
      try {
        sendJson(reply, 200, ok(await chat.send(parsed.data), 'ok', ''))
      } catch (error) {
        sendJson(reply, 500, upstreamError('chat.send', error))
      }
    })

    // ----- SSE 流式聊天 -----

    protectedApp.post('/api/chat/stream', async (request, reply) => {
      const parsed = sendMessageRequestSchema.safeParse(request.body)
      if (!parsed.success) {
        sendJson(reply, 400, invalidBody('请求体不符合 sendMessageRequest', 'body'))
        return
      }
      if (chat.stream === undefined) {
        sendJson(reply, 501, upstreamUnavailable('chat.stream'))
        return
      }
      // 接管响应，直接写 SSE 帧
      reply.hijack()
      const raw = reply.raw
      raw.writeHead(200, SSE_HEADERS)
      const emit: StreamEmitter = (event) => {
        raw.write(formatSseEvent(event))
      }
      try {
        await chat.stream(parsed.data, emit)
        raw.write(formatSseEvent({ type: 'done' }))
      } catch (error) {
        raw.write(
          formatSseEvent({
            type: 'error',
            code: PA_ERROR_CODES.server.upstreamFailed,
            message: errorMessage(error),
          }),
        )
      } finally {
        raw.end()
      }
    })

    // ----- 今日卡片流（Today 端点风格） -----

    protectedApp.get('/api/today-pages/v2/briefs', async (_request, reply) => {
      if (brief.list === undefined) {
        sendJson(reply, 501, upstreamUnavailable('brief.list'))
        return
      }
      try {
        sendJson(reply, 200, ok(await brief.list(), 'ok', ''))
      } catch (error) {
        sendJson(reply, 500, upstreamError('brief.list', error))
      }
    })

    protectedApp.post('/api/today-pages/v2/briefs/:id/enabled', async (request, reply) => {
      const { id } = request.params as { id: string }
      const body = request.body as { enabled?: unknown } | null
      if (typeof body?.enabled !== 'boolean') {
        sendJson(reply, 400, invalidBody('enabled 必须是布尔值', 'enabled'))
        return
      }
      if (brief.setEnabled === undefined) {
        sendJson(reply, 501, upstreamUnavailable('brief.setEnabled'))
        return
      }
      try {
        sendJson(reply, 200, ok(await brief.setEnabled(id, body.enabled), 'ok', ''))
      } catch (error) {
        sendJson(reply, 500, upstreamError('brief.setEnabled', error))
      }
    })

    protectedApp.get('/api/today-pages/v2/batches', async (_request, reply) => {
      if (brief.listBatches === undefined) {
        sendJson(reply, 501, upstreamUnavailable('brief.listBatches'))
        return
      }
      try {
        sendJson(reply, 200, ok(await brief.listBatches(), 'ok', ''))
      } catch (error) {
        sendJson(reply, 500, upstreamError('brief.listBatches', error))
      }
    })

    // ----- 记忆 -----

    protectedApp.get('/api/memory/targets', async (_request, reply) => {
      if (memory.listTargets === undefined) {
        sendJson(reply, 501, upstreamUnavailable('memory.listTargets'))
        return
      }
      try {
        sendJson(reply, 200, ok(await memory.listTargets(), 'ok', ''))
      } catch (error) {
        sendJson(reply, 500, upstreamError('memory.listTargets', error))
      }
    })

    protectedApp.post('/api/memory/targets', async (request, reply) => {
      const parsed = memoryTargetSchema.safeParse(request.body)
      if (!parsed.success) {
        sendJson(reply, 400, invalidBody('请求体不符合 memoryTarget', 'body'))
        return
      }
      if (memory.createTarget === undefined) {
        sendJson(reply, 501, upstreamUnavailable('memory.createTarget'))
        return
      }
      try {
        sendJson(reply, 200, ok(await memory.createTarget(parsed.data), 'ok', ''))
      } catch (error) {
        sendJson(reply, 500, upstreamError('memory.createTarget', error))
      }
    })

    // 记忆检索（中文 2-gram 走 memory 包，这里只代理）
    protectedApp.get('/api/memory/search', async (request, reply) => {
      const query = (request.query as { q?: string; limit?: string } | undefined)?.q ?? ''
      if (typeof query !== 'string' || query.trim() === '') {
        sendJson(reply, 400, invalidBody('缺少查询参数 q', 'q'))
        return
      }
      if (memory.search === undefined) {
        sendJson(reply, 501, upstreamUnavailable('memory.search'))
        return
      }
      const rawLimit = (request.query as { limit?: string } | undefined)?.limit
      const limit = rawLimit === undefined ? undefined : Number.parseInt(rawLimit, 10)
      try {
        const hits = await memory.search(query, Number.isFinite(limit) ? { limit: limit as number } : {})
        sendJson(reply, 200, ok(hits, 'ok', ''))
      } catch (error) {
        sendJson(reply, 500, upstreamError('memory.search', error))
      }
    })
  })

  // ---------- 元信息：不鉴权，供前端在配对前读取运行时概况 ----------

  app.get('/api/meta', async (_request, reply) => {
    if (options.meta === undefined) {
      sendJson(reply, 501, upstreamUnavailable('meta'))
      return
    }
    try {
      sendJson(reply, 200, ok(await options.meta(), 'ok', ''))
    } catch (error) {
      sendJson(reply, 500, upstreamError('meta', error))
    }
  })

  // ---------- 额外路由（demo 页面等），必须在 404 兜底之前 ----------

  if (options.extend !== undefined) await options.extend(app)

  // ---------- 兜底：信封形状的 404 / 500 ----------
  app.setNotFoundHandler((_request, reply) => {
    sendJson(reply, 404, fail('not_found', '路由不存在'))
  })

  app.setErrorHandler((error, _request, reply) => {
    sendJson(reply, 500, fail('internal_error', errorMessage(error)))
  })

  if (options.port !== undefined) {
    await app.listen({ port: options.port, host: options.host ?? '127.0.0.1' })
  }
  return app
}

function errorMessage(error: unknown): string {
  if (error instanceof Error) return error.message
  return String(error)
}
