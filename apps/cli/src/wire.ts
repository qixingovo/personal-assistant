/**
 * 组合根（composition root）—— 唯一把领域包装配起来的地方。
 *
 * 依赖方向纪律：各领域包互不 import 彼此实现，只认 contract 类型 +
 * 自己导出的接口。装配发生在这里（应用层），因此：
 *   - memory 的 search 以 ToolHandler 形式注册进 tools（tools 不认识 memory）
 *   - agent 的 ToolExecutor 由 tools 的 ToolInvoker 满足（agent 不认识 tools）
 *   - server 只拿到 DomainHandlers 三个函数槽
 *
 * 数据落在 %LOCALAPPDATA%\pa\pa.db（PA_HOME 可覆盖），与设计文档一致。
 */
import { mkdirSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { openDb } from '@pa/db'
import type { Db } from '@pa/db'
import type { AppMeta, DomainHandlers } from '@pa/server'
import { MemoryRepository } from '@pa/memory'
import { BriefService } from '@pa/brief'
import { ToolRegistry, ToolInvoker, registerBuiltinTools } from '@pa/tools'
import type { ToolHandler } from '@pa/tools'
import { Agent } from '@pa/agent'
import type { ToolExecutor } from '@pa/agent'
import { Planner } from '@pa/planner'
import { MockLlmProvider, OpenAiLlmProvider } from '@pa/llm'
import type { LlmProvider } from '@pa/llm'
import type { ChatMessage, MemorySearchHit, MemoryTarget, SendMessageResponse } from '@pa/contract'

/** 数据目录：PA_HOME 覆盖，默认 %LOCALAPPDATA%\pa（非 Windows 落 ~/.local/share/pa）。 */
export function resolveDataDir(env: NodeJS.ProcessEnv = process.env): string {
  const override = env.PA_HOME
  if (override !== undefined && override.trim() !== '') return override
  const localAppData = env.LOCALAPPDATA
  if (localAppData !== undefined && localAppData.trim() !== '') return join(localAppData, 'pa')
  const home = env.HOME ?? env.USERPROFILE ?? '.'
  return join(home, '.local', 'share', 'pa')
}

/** llm 装配来源：显式配置优先，否则读环境变量；都没有则用 mock。 */
export interface LlmSelection {
  provider: LlmProvider
  /** 人类可读的来源说明（cli 打印用，测试断言用）。 */
  source: 'mock' | 'openai-compatible'
}

/**
 * 选择 llm provider。
 * 环境变量：PA_LLM_BASE_URL / PA_LLM_API_KEY / PA_LLM_MODEL。
 * 三者齐备 → OpenAI 兼容；否则 Mock（离线可用，不联网）。
 */
export function selectLlm(env: NodeJS.ProcessEnv = process.env): LlmSelection {
  const baseUrl = env.PA_LLM_BASE_URL?.trim() ?? ''
  const apiKey = env.PA_LLM_API_KEY?.trim() ?? ''
  const model = env.PA_LLM_MODEL?.trim() ?? ''
  if (baseUrl !== '' && apiKey !== '' && model !== '') {
    return {
      provider: new OpenAiLlmProvider({ baseUrl, apiKey, model }),
      source: 'openai-compatible',
    }
  }
  return { provider: createOfflineMockLlm(), source: 'mock' }
}

/**
 * 离线 mock provider —— 无 API key 时也能端到端演示。
 *
 * 用 route 按请求特征分流（而不是顺序消费）：
 *  - planner 调用带 `tools: []` → 回 JSON 步骤
 *  - agent 对话带工具表 → 回自然语言
 * 顺序消费会让两者抢同一个回复队列：第 2 个任务起 planner 拿到自然语言，
 * JSON 解析失败，任务直接 failed（这是实测踩到的坑）。
 *
 * chunkSize=2 让文本按两个字符一片流出，SSE 的逐字效果肉眼可见。
 */
export function createOfflineMockLlm(): LlmProvider {
  const planReply = {
    kind: 'text' as const,
    text: '{"steps":[{"title":"读懂你想要什么"},{"title":"查一遍你的记忆"},{"title":"给出可执行建议"}]}',
  }
  const chatReply = {
    kind: 'text' as const,
    text:
      '我在。当前是离线 mock 模式，回复由本地脚本生成，用来验证整条链路——' +
      '你看到的这段文字是通过 SSE 一片片推过来的，不是一次性蹦出来的。\n\n' +
      '这条链路上真实在跑的东西：Planner 把目标拆成三个步骤，Agent 编译任务状态机' +
      '（queued→pending→planning→running→completed），工具经 ToolInvoker 带超时与风险门禁执行，' +
      '记忆走 SQLite FTS5 的中文 2-gram 检索。配好 PA_LLM_BASE_URL / PA_LLM_API_KEY / PA_LLM_MODEL ' +
      '就能换成真模型，其他部分一行都不用改。',
  }

  return new MockLlmProvider({
    model: 'mock-offline',
    chunkSize: 2,
    replies: [planReply, chatReply],
    // planner 不给工具（tools 为空）；对话一定带工具声明
    route: (info) => {
      const toolCount = info.options.tools?.length ?? 0
      return toolCount === 0 ? planReply : chatReply
    },
  })
}

/**
 * 领域信封 → 数据：成功且非空则返回数据，否则抛错交 server 兜底成 500。
 * Envelope.data 类型是 T | null | undefined，不能只靠 success 收窄，故单独抽出。
 */
function unwrap<T>(envelope: { success: boolean; code: string; message: string; data?: T | null }): T {
  if (!envelope.success) throw new Error(`${envelope.code}: ${envelope.message}`)
  if (envelope.data === undefined || envelope.data === null) {
    throw new Error(`${envelope.code}: 响应缺少数据`)
  }
  return envelope.data
}

/** 装配结果：server 需要的 handlers + 观测/关闭句柄。 */
export interface WiredApp {
  db: Db
  memory: MemoryRepository
  brief: BriefService
  tools: ToolRegistry
  invoker: ToolInvoker
  agent: Agent
  llm: LlmProvider
  llmSource: LlmSelection['source']
  handlers: DomainHandlers
  /** 前端可见的运行时元信息（不含敏感数据）。 */
  meta: () => AppMeta
  /** 关闭数据库（测试/进程退出用）。 */
  close: () => void
}

export interface WireOptions {
  /** sqlite 文件路径；':memory:' 用于测试。不传则 <dataDir>/pa.db。 */
  dbPath?: string
  /** 注入 llm（测试用 mock）；不传走 selectLlm(env)。 */
  llm?: LlmProvider
  /** 覆盖数据目录。 */
  dataDir?: string
  /** 注入时钟（测试固定时间）。 */
  clock?: () => Date
  /** 覆盖 env（测试）。 */
  env?: NodeJS.ProcessEnv
}

/**
 * 装配全部领域实例。
 * 不监听端口、不读网络：纯对象图，因此可以直接单测。
 */
export function wire(options: WireOptions = {}): WiredApp {
  const env = options.env ?? process.env
  const dataDir = options.dataDir ?? resolveDataDir(env)
  const dbPath = options.dbPath ?? join(dataDir, 'pa.db')

  if (dbPath !== ':memory:') {
    mkdirSync(dirname(dbPath), { recursive: true })
  }
  const db = openDb({ path: dbPath })

  // ---- 领域实例（构造时各自迁移自己的表）----
  const memory = new MemoryRepository(db)

  /**
   * 今日卡片的内容来源：读真实记忆与最近对话。
   * 用回调注入而不是让 brief 直接依赖 memory/agent，保持包依赖单向（brief 不知道上层存在）。
   * agent 在后面才创建，用 agentRef 惰性取，避免初始化顺序耦合。
   */
  const cardSource = (): {
    recentMemories?: MemorySearchHit[]
    memoryTargets?: MemoryTarget[]
    recentMessages?: string[]
    plannedSteps?: string[]
  } => {
    const targets = memory.list()

    // 记忆内容：list() 只给 target，正文要按 target 取快照
    const recentMemories: MemorySearchHit[] = []
    for (const target of targets) {
      const snapshot = memory.getSnapshot(target)
      if (snapshot === undefined) continue
      const text = snapshot.contentMarkdown.trim()
      if (text === '') continue
      recentMemories.push({ target, snippet: text, score: 0, updatedAt: snapshot.updatedAt })
    }
    recentMemories.sort((a, b) => (a.updatedAt < b.updatedAt ? 1 : a.updatedAt > b.updatedAt ? -1 : 0))

    // 最近对话：取 agent 里最后一个会话的文本部分
    const recentMessages: string[] = []
    for (const message of agentRef?.latestConversation() ?? []) {
      for (const part of message.parts) {
        if (part.type === 'text' && part.text.trim() !== '') recentMessages.push(part.text)
      }
    }

    // 计划步骤：从当前任务的 steps 取标题（任务终态后仍保留，便于回看）
    const plannedSteps = (agentRef?.currentTask?.steps ?? []).map((step) => step.title)

    return { recentMemories, memoryTargets: targets, recentMessages, plannedSteps }
  }

  const brief = new BriefService(
    db,
    options.clock === undefined ? { cardSource } : { now: options.clock, cardSource },
  )
  /** agent 在下方创建；这里用可变引用让 cardSource 惰性取到它。 */
  let agentRef:
    | {
        latestConversation: () => readonly ChatMessage[]
        readonly currentTask: { steps: ReadonlyArray<{ title: string }> } | undefined
      }
    | undefined

  // ---- 工具层：memory.search 接真实记忆；其余内置工具保留占位 ----
  const tools = new ToolRegistry()
  const memorySearchHandler: ToolHandler = async (args) => {
    const query = typeof args.query === 'string' ? args.query : ''
    const limit = typeof args.limit === 'number' ? args.limit : undefined
    const result = memory.search(query, limit === undefined ? {} : { limit })
    if (!result.success) {
      throw new Error(`${result.code}: ${result.message}`)
    }
    return { hits: result.data ?? [] }
  }
  registerBuiltinTools(tools, { 'memory.search': memorySearchHandler })

  const invoker = new ToolInvoker({ get: (id) => tools.get(id) })
  const executor: ToolExecutor = {
    execute: (request) => invoker.invoke(request),
  }

  // ---- llm / planner / agent ----
  const selection = options.llm === undefined ? selectLlm(env) : undefined
  const llm = options.llm ?? selection!.provider
  const planner = new Planner(llm)
  const agent = new Agent({
    llm,
    planner,
    executor,
    tools: [...tools.list()],
    ...(options.clock === undefined ? {} : { clock: options.clock }),
  })
  // 卡片生成器从这里读最近对话（惰性绑定，解决 brief 先于 agent 创建的顺序问题）
  agentRef = agent

  // ---- server 注入点（薄适配：领域信封 → 数据 / 抛错交 server 兜底）----
  const handlers: DomainHandlers = {
    chat: {
      send: async (req): Promise<SendMessageResponse> => unwrap(await agent.sendMessage(req)).response,
      /**
       * 流式发消息：把 agent 的事件一对一映射成 server 的 SSE 事件。
       * captureEvents 保证并发请求互不串台（每个请求自己的 emit）。
       */
      stream: async (req, emit) => {
        const restore = agent.captureEvents((event) => {
          if (event.type === 'textDelta') {
            emit({ type: 'textDelta', delta: event.delta })
            return
          }
          if (event.type === 'toolCall') {
            emit({
              type: 'toolCall',
              callId: event.callId,
              capabilityId: event.capabilityId,
              status: event.status,
              ...(event.args === undefined ? {} : { args: event.args }),
              ...(event.result === undefined ? {} : { result: event.result }),
              ...(event.errorCode === undefined ? {} : { errorCode: event.errorCode }),
            })
            return
          }
          emit({ type: 'taskState', taskId: event.taskId, state: event.state })
        })
        try {
          unwrap(await agent.sendMessage(req))
        } finally {
          restore()
        }
      },
    },
    brief: {
      list: () => unwrap(brief.listBriefs()),
      setEnabled: (id, enabled) => unwrap(brief.setEnabled(id, enabled)),
      /**
       * 已存批次列表；空库时按「今天」生成一个批次（含当前全部卡片）。
       * naturalDay 语义是 YYYY-MM-DD，取注入时钟的 UTC 日期。
       */
      /**
       * 今日卡片流。
       *
       * 每次调用都按当前真实数据重新生成今日批次：
       *  - 卡片本身幂等（同一天同槽位同 id），已存在则跳过，不会堆积；
       *  - 但批次必须重新建，否则「先看过一次空卡片 → 之后聊了天 → 再打开还是空」。
       * 历史日期的批次保留在库里，列表按 createdAt 倒序，前端取第一条即今日。
       */
      listBatches: async () => {
        const naturalDay = (options.clock === undefined ? new Date() : options.clock()).toISOString().slice(0, 10)
        const today = unwrap(await brief.buildBatchForDay(naturalDay))
        // 今日批次放最前，其余历史批次随后（同一天可能有多条，取最新一条即可）
        const history = unwrap(brief.listBatches()).filter((b) => b.batchId !== today.batchId)
        return [today, ...history]
      },
    },
    memory: {
      listTargets: () => memory.list(),
      createTarget: (target) => {
        unwrap(memory.upsert(target, '', undefined))
        return target
      },
      search: (query, opts) => unwrap(memory.search(query, opts ?? {})),
    },
  }

  const meta = (): AppMeta => ({
    dataDir,
    llm: { source: options.llm === undefined ? selection!.source : 'mock', model: llm.model },
    tools: tools.list().length,
    version: '0.1.0',
  })

  return {
    db,
    memory,
    brief,
    tools,
    invoker,
    agent,
    llm,
    llmSource: options.llm === undefined ? selection!.source : 'mock',
    handlers,
    meta,
    close: () => db.close(),
  }
}
