/**
 * pa 命令行 —— 本地调试与启动入口。
 * 命令：
 *   pa serve [--port N] [--host H]   装配全部领域包并监听端口（真实后端 + demo 页）
 *   pa status                        打印 server 就绪信息 + 领域装配状态
 *   pa pair                          生成并打印配对码
 *   pa chat "消息"                   装配后直接发一条消息（不经 HTTP，端到端验证 agent）
 */
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { createServer, PairAuth } from '@pa/server'
import { resolveDataDir, selectLlm, wire } from './wire.js'

export interface CliIo {
  out: (line: string) => void
  err: (line: string) => void
}

export const consoleIo: CliIo = {
  out: (line) => process.stdout.write(`${line}\n`),
  err: (line) => process.stderr.write(`${line}\n`),
}

const USAGE = `用法:
  pa serve [--port N] [--host H]  装配全部领域包并监听（默认 127.0.0.1:8787）
  pa status            打印 server 就绪信息 + 领域装配状态
  pa pair              生成并打印配对码（POST /api/auth/verify 换 Bearer token）
  pa chat "消息"       装配后直接发一条消息（端到端验证 agent，不经 HTTP）`

const DEFAULT_PORT = 8787

/**
 * demo.html 的位置：源码运行在 src/，编译后 dist 里也拷一份。
 * 用 import.meta.url 定位，避免依赖 cwd。
 */
function resolveDemoHtml(): string | undefined {
  const here = dirname(fileURLToPath(import.meta.url))
  for (const candidate of [join(here, 'demo.html'), join(here, '..', 'src', 'demo.html')]) {
    try {
      readFileSync(candidate)
      return candidate
    } catch {
      // 继续找下一个
    }
  }
  return undefined
}

function parsePort(args: string[]): number | undefined {
  const index = args.indexOf('--port')
  if (index < 0) return undefined
  const raw = args[index + 1]
  if (raw === undefined) return undefined
  const value = Number(raw)
  return Number.isInteger(value) && value > 0 && value < 65536 ? value : undefined
}

function parseHost(args: string[]): string {
  const index = args.indexOf('--host')
  if (index < 0) return '127.0.0.1'
  const raw = args[index + 1]
  return raw === undefined || raw === '' ? '127.0.0.1' : raw
}

async function cmdServe(args: string[], io: CliIo): Promise<number> {
  const port = parsePort(args) ?? DEFAULT_PORT
  const host = parseHost(args)
  const app = wire()
  const demoPath = resolveDemoHtml()
  const demoHtml = demoPath === undefined ? undefined : readFileSync(demoPath, 'utf8')

  // 关键：这个实例必须同时交给 server 和用于生成配对码，
  // 否则 server 内部会另建一个 PairAuth，打印出来的码从未被登记 → 永远配不上。
  const auth = new PairAuth()

  const server = await createServer({
    db: app.db,
    handlers: app.handlers,
    meta: app.meta,
    auth,
    port,
    host,
    ...(demoHtml === undefined
      ? {}
      : {
          extend: (instance) => {
            instance.get('/', (_request, reply) => {
              reply.type('text/html; charset=utf-8').send(demoHtml)
            })
          },
        }),
  })
  const pair = auth.createPair()
  const displayHost = host === '0.0.0.0' ? '127.0.0.1' : host
  io.out(`pa serve: http://${displayHost}:${port}`)
  if (demoHtml !== undefined) io.out(`demo 页面: http://${displayHost}:${port}/`)
  io.out(`data: ${resolveDataDir()}`)
  io.out(`llm: ${app.meta().llm.source}（model=${app.llm.model}）`)
  io.out(`tools: ${app.tools.list().length} 个已注册`)
  io.out(`配对码: ${pair.code}（demo 页直接输入即可；或 POST /api/auth/verify 换 token）`)
  if (host === '0.0.0.0') io.out('监听 0.0.0.0：手机可用本机局域网 IP 访问同一地址')
  io.out('Ctrl+C 退出')

  await new Promise<void>((resolve) => {
    const shutdown = (): void => {
      void server.close().then(() => {
        app.close()
        resolve()
      })
    }
    process.once('SIGINT', shutdown)
    process.once('SIGTERM', shutdown)
  })
  return 0
}

async function cmdStatus(io: CliIo): Promise<number> {
  const app = wire({ dbPath: ':memory:' })
  try {
    const selection = selectLlm()
    io.out('server: ready（Fastify 网关可构建，inject 模式，未监听端口）')
    io.out('domain: 已装配')
    io.out(`  memory targets: ${app.memory.list().length}`)
    io.out(`  tools 注册: ${app.tools.list().length}`)
    io.out(`  llm: ${selection.source}（model=${selection.provider.model}）`)
    io.out(`  data dir: ${resolveDataDir()}`)
    io.out('routes:')
    io.out('  POST /api/auth/pair')
    io.out('  POST /api/auth/verify')
    io.out('  POST /api/chat/send')
    io.out('  POST /api/chat/stream (SSE)')
    io.out('  GET  /api/today-pages/v2/briefs')
    io.out('  POST /api/today-pages/v2/briefs/:id/enabled')
    io.out('  GET  /api/today-pages/v2/batches')
    io.out('  GET  /api/memory/targets')
    io.out('  POST /api/memory/targets')
  } finally {
    app.close()
  }
  return 0
}

function cmdPair(io: CliIo): number {
  const auth = new PairAuth()
  const pair = auth.createPair()
  io.out(`配对码: ${pair.code}`)
  io.out(`有效期: ${new Date(pair.expiresAt).toISOString()}（${auth.ttlSeconds} 秒）`)
  io.out(`换 token: POST /api/auth/verify {"code":"${pair.code}"}`)
  return 0
}

/** 不经 HTTP 直接跑一轮 agent（端到端验证装配，不依赖端口）。 */
async function cmdChat(message: string, io: CliIo): Promise<number> {
  if (message.length === 0) {
    io.err('pa chat: 缺少消息内容。用法: pa chat "消息"')
    return 1
  }
  const app = wire({ dbPath: ':memory:' })
  try {
    const envelope = await app.agent.sendMessage({ text: message })
    if (!envelope.success || envelope.data === undefined || envelope.data === null) {
      io.err(`pa chat: 失败 ${envelope.code}: ${envelope.message}`)
      return 1
    }
    const { response, traces } = envelope.data
    io.out(`task: ${response.taskId ?? '(none)'}`)
    io.out(`conversation: ${response.conversationId}`)
    const text = response.message.parts
      .filter((part): part is Extract<typeof part, { type: 'text' }> => part.type === 'text')
      .map((part) => part.text)
      .join('')
    io.out(`reply: ${text}`)
    io.out(`trace: ${traces.length} 条（${traces.map((t) => t.event).join(' → ')}）`)
    return 0
  } finally {
    app.close()
  }
}

/** 命令分发主逻辑（可测试：io 注入 + argv 传入，不触碰真实进程环境）。 */
export async function run(argv: string[], io: CliIo = consoleIo): Promise<number> {
  const [cmd, ...rest] = argv
  switch (cmd) {
    case 'serve':
      return await cmdServe(rest, io)
    case 'status':
      return await cmdStatus(io)
    case 'pair':
      return cmdPair(io)
    case 'chat':
      return await cmdChat(rest.join(' ').trim(), io)
    case undefined:
      io.err(USAGE)
      return 1
    default:
      io.err(`未知命令: ${cmd}\n${USAGE}`)
      return 2
  }
}

// 直接执行入口（node dist/cli.js）时运行；被 import/测试时不触发。
if (process.argv[1] !== undefined && import.meta.url === pathToFileURL(process.argv[1]).href) {
  run(process.argv.slice(2)).then(
    (code) => {
      process.exitCode = code
    },
    (error: unknown) => {
      process.stderr.write(`pa: 致命错误 ${String(error)}\n`)
      process.exitCode = 1
    },
  )
}