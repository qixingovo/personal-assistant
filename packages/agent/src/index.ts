/**
 * Agent —— 对话循环 + 工具回合 + 任务推进。
 *
 * 行为约定：
 *  - 每个会话的首条消息会创建一个任务：queued → pending → planning（planner 拆解）→ running；
 *  - llm 每轮返回 tool_calls 时，低/中风险工具直接交给注入的 executor 执行；
 *    高风险（requiresConfirmation）工具进入 pending_user_answer，等用户下一条消息确认后才执行；
 *  - 任务状态迁移全部走 canTransitionTask 校验，非法迁移抛 AgentError（收敛成失败信封）；
 *  - 每次 sendMessage 产出 sendMessageResponse（最后一条 assistant 消息）+ 全部 taskTrace。
 */
import { fail, ok, isOk } from '@pa/contract'
import type { Envelope } from '@pa/contract'
import {
  canTransitionTask,
  chatMessageSchema,
  PA_ERROR_CODES,
  requiresConfirmation,
  sendMessageRequestSchema,
  sendMessageResponseSchema,
} from '@pa/contract'
import type {
  ChatMessage,
  InvocationRequest,
  InvocationResult,
  SendMessageRequest,
  SendMessageResponse,
  TaskItem,
  TaskState,
  TaskTrace,
  ToolCall,
  ToolManifestEntry,
} from '@pa/contract'
import { foldChunks, LlmError } from '@pa/llm'
import type {
  LlmCompletion,
  LlmMessage,
  LlmProvider,
  LlmStreamChunk,
  LlmToolCall,
} from '@pa/llm'
import { Planner } from '@pa/planner'
import {
  tridentCompact,
  ensureToolCallIntegrity,
  type CompactionOptions,
  type CompactionStats,
} from './compaction.js'
export {
  tridentCompact,
  ensureToolCallIntegrity,
  estimateChatMessageTokens,
  estimateConversationTokens,
  type CompactionOptions,
  type CompactionStats,
} from './compaction.js'
export {
  SUBAGENT_ROLE_PROFILES,
  ScopedToolExecutor,
  SubagentRunner,
  type SubagentRole,
  type SubagentRoleProfile,
  type TaskPacket,
  type SubagentReport,
  type SubagentRunnerOptions,
} from './subagent.js'

/** 工具执行器：agent 只负责调度与确认门，真正的副作用在 executor。 */
export interface ToolExecutor {
  execute(request: InvocationRequest): Promise<InvocationResult>
}

/** 回合级实时控制信号：支持运行中 Abort 与 Steer 纠偏指令注入。 */
export interface TurnControlSignal {
  abortSignal?: AbortSignal
  drainSteerMessages?: () => string[]
}

/** Agent 侧工具调用钩子：可在 execute 前后拦截、改写参数或记录审计。 */
export interface AgentToolHooks {
  beforeToolCall?: (
    request: InvocationRequest,
  ) =>
    | Promise<void | { allow: false; reason?: string } | { allow: true; args?: Record<string, unknown> }>
    | void
    | { allow: false; reason?: string }
    | { allow: true; args?: Record<string, unknown> }
  afterToolCall?: (request: InvocationRequest, result: InvocationResult) => Promise<void> | void
}

/**
 * 流式事件（供 SSE 推送）。
 * 与 server 的 ChatStreamEvent 对应，但 agent 不依赖 server，故本地定义一份等价结构；
 * 装配层（wire）负责一对一映射。
 */
export type AgentStreamEvent =
  | { type: 'textDelta'; delta: string }
  | {
      type: 'toolCall'
      callId: string
      capabilityId: string
      status: ToolCall['status']
      args?: Record<string, unknown>
      result?: unknown
      errorCode?: string
    }
  | { type: 'taskState'; taskId: string; state: TaskState }

export type AgentEventSink = (event: AgentStreamEvent) => void

export interface AgentOptions {
  llm: LlmProvider
  planner: Planner
  executor: ToolExecutor
  /** 工具清单：agent 用 riskLevel 决定确认门，并构造 llm tools 声明。 */
  tools: ToolManifestEntry[]
  systemPrompt?: string
  /** 注入时钟（测试用固定时间，不依赖系统时间）。 */
  clock?: () => Date
  maxToolRounds?: number
  /** 流式事件出口（可选）：注入后每个关键节点推事件；不注入时行为完全不变。 */
  onEvent?: AgentEventSink
  /** 可选 Trident 上下文压缩配置：配置后每轮发送给 LLM 前自动执行确定性压缩。 */
  compaction?: CompactionOptions
  /** 可选实时回合控制（AbortSignal / Steer 纠偏注入）。 */
  turnControl?: TurnControlSignal
  /** 可选 Agent 侧工具调用前后钩子。 */
  toolHooks?: AgentToolHooks
}

export interface AgentSendResult {
  response: SendMessageResponse
  traces: TaskTrace[]
}

interface PendingToolCall {
  call: ToolCall
  capabilityId: string
  args: Record<string, unknown>
}

/** agent 内部错误（不逃出 sendMessage，收敛成失败信封）。 */
export class AgentError extends Error {
  readonly code: string

  constructor(code: string, message: string) {
    super(message)
    this.name = 'AgentError'
    this.code = code
  }
}

const DEFAULT_SYSTEM_PROMPT =
  '你是冷静、高效、边界清晰的个人助理。回答直奔主题、表达自然精炼；涉及外部数据读取或写操作时优先按已注册工具精确调用，高风险操作等待用户明确确认，对未知或未核实事实保持诚实，绝不编造工具调用结果。'
const DEFAULT_MAX_TOOL_ROUNDS = 10

export class Agent {
  private readonly llm: LlmProvider
  private readonly planner: Planner
  private readonly executor: ToolExecutor
  private readonly tools: Map<string, ToolManifestEntry>
  private readonly systemPrompt: string
  private readonly clock: () => Date
  private readonly maxToolRounds: number
  private readonly onEvent: AgentEventSink
  private readonly compaction?: CompactionOptions
  private readonly turnControl?: TurnControlSignal
  private readonly toolHooks?: AgentToolHooks
  /** 可切换的事件出口（SSE 每请求一换）；非空时优先于构造时注入的 onEvent。 */
  private activeSink: AgentEventSink | undefined

  private readonly conversations = new Map<string, ChatMessage[]>()
  private readonly tasks = new Map<string, TaskItem>()
  private readonly traces: TaskTrace[] = []
  private currentTaskId: string | undefined
  private pendingCalls: PendingToolCall[] = []
  private readonly steerQueue: string[] = []
  private aborted = false
  private abortReason = ''
  private compactionStats: CompactionStats | undefined
  private idCounter = 0

  constructor(options: AgentOptions) {
    this.llm = options.llm
    this.planner = options.planner
    this.executor = options.executor
    this.tools = new Map(options.tools.map((tool) => [tool.id, tool]))
    this.systemPrompt = options.systemPrompt ?? DEFAULT_SYSTEM_PROMPT
    this.clock = options.clock ?? (() => new Date())
    this.maxToolRounds = options.maxToolRounds ?? DEFAULT_MAX_TOOL_ROUNDS
    this.onEvent = options.onEvent ?? (() => {})
    this.compaction = options.compaction
    this.turnControl = options.turnControl
    this.toolHooks = options.toolHooks
  }

  /** 推一个流式事件（异常不外溢，避免推送失败打断主流程）。 */
  private emit(event: AgentStreamEvent): void {
    const sink = this.activeSink ?? this.onEvent
    try {
      sink(event)
    } catch {
      // 流式通道坏了不该影响任务
    }
  }

  /**
   * 临时接管事件出口（SSE 每请求一换）。
   * 返回还原函数；用 try/finally 保证请求结束即还原，避免串到下一请求。
   */
  captureEvents(sink: AgentEventSink): () => void {
    const previous = this.activeSink
    this.activeSink = sink
    return () => {
      this.activeSink = previous
    }
  }

  /** 当前任务（测试/观测用）。 */
  get currentTask(): TaskItem | undefined {
    return this.currentTaskId === undefined ? undefined : this.tasks.get(this.currentTaskId)
  }

  /** 会话消息（测试/观测用）。 */
  conversation(conversationId: string): readonly ChatMessage[] {
    return this.conversations.get(conversationId) ?? []
  }

  /** 会话 id 列表（观测用）。 */
  get conversationIds(): readonly string[] {
    return [...this.conversations.keys()]
  }

  /**
   * 最近活跃的会话消息（观测/卡片生成用）。
   * 无会话时返回空数组；多会话时取插入顺序里的最后一个。
   */
  latestConversation(): readonly ChatMessage[] {
    const ids = this.conversationIds
    const last = ids[ids.length - 1]
    return last === undefined ? [] : this.conversation(last)
  }

  /** 全部追踪事件（测试/观测用）。 */
  get taskTraces(): readonly TaskTrace[] {
    return [...this.traces]
  }

  /** 最近一次 Trident 上下文压缩统计。 */
  get lastCompactionStats(): CompactionStats | undefined {
    return this.compactionStats
  }

  /** 在当前回合或下一轮 LLM 调用前注入实时纠偏指令（Steer）。 */
  steer(instruction: string): void {
    const trimmed = instruction.trim()
    if (trimmed) {
      this.steerQueue.push(trimmed)
    }
  }

  /** 中止当前进行中的任务/工具回合，确保待执行工具得到合法的 aborted 收尾。 */
  abort(reason = '用户中止任务'): void {
    this.aborted = true
    this.abortReason = reason
  }

  /** 手动触发指定会话的 Trident 上下文压缩（原地更新并确保工具调用配对完整）。 */
  compact(conversationId: string, options?: CompactionOptions): CompactionStats | undefined {
    const conv = this.conversations.get(conversationId)
    if (!conv) {
      return undefined
    }
    const { messages, stats } = tridentCompact(conv, options ?? this.compaction)
    this.conversations.set(conversationId, messages)
    this.compactionStats = stats
    return stats
  }

  private isTurnAborted(): boolean {
    return this.aborted || Boolean(this.turnControl?.abortSignal?.aborted)
  }

  private drainSteerMessages(): string[] {
    const out: string[] = []
    if (this.steerQueue.length > 0) {
      out.push(...this.steerQueue.splice(0, this.steerQueue.length))
    }
    const external = this.turnControl?.drainSteerMessages?.()
    if (external && external.length > 0) {
      for (const item of external) {
        const trimmed = item.trim()
        if (trimmed) out.push(trimmed)
      }
    }
    return out
  }

  private compactForLlm(conversation: ChatMessage[]): ChatMessage[] {
    if (!this.compaction) {
      return ensureToolCallIntegrity(conversation).messages
    }
    const { messages, stats } = tridentCompact(conversation, this.compaction)
    this.compactionStats = stats
    return messages
  }

  private stopTaskIfRunning(reason: string): void {
    const task = this.currentTaskId !== undefined ? this.tasks.get(this.currentTaskId) : undefined
    if (task === undefined || (task.status !== 'running' && task.status !== 'pending_user_answer')) {
      return
    }
    this.transition('stopped')
    task.message = reason
    task.updatedAt = this.now()
    this.trace({ taskId: task.id, event: 'task.cancelled', at: task.updatedAt })
  }

  /** 主入口：接收 sendMessageRequest，产出响应与追踪。 */
  async sendMessage(request: SendMessageRequest): Promise<Envelope<AgentSendResult>> {
    const parsed = sendMessageRequestSchema.safeParse(request)
    if (!parsed.success) {
      return fail(PA_ERROR_CODES.server.validationFailed, 'sendMessageRequest 校验失败')
    }
    const data = parsed.data

    try {
      const conversationId = data.conversationId ?? this.nextId('conv')
      const conversation = this.conversations.get(conversationId) ?? []
      conversation.push(this.makeUserMessage(data))

      // 无当前任务（或已终态）→ 首条消息开启新任务并拆解（同步等待，保证确定性）
      if (this.currentTaskId === undefined || this.isTerminalTask(this.currentTaskId)) {
        this.pendingCalls = []
        await this.startTask(data.text)
      }

      const task = this.currentTaskId !== undefined ? this.tasks.get(this.currentTaskId) : undefined
      if (task?.status === 'failed') {
        // planner 拆解失败：直接答复，不进入 llm 循环
        const reply = this.makeAssistantMessage(`无法拆解你的目标：${task.message ?? '未知错误'}`)
        conversation.push(reply)
        this.conversations.set(conversationId, conversation)
        const response = this.buildResponse(conversationId, reply)
        return ok({ response, traces: [...this.traces] })
      }

      // pending_user_answer 下的用户消息视为确认：执行挂起的工具后继续循环
      if (this.pendingCalls.length > 0 && task?.status === 'pending_user_answer') {
        this.transition('running')
        await this.executePendingCalls(conversation)
      }

      const result = await this.runLoop(conversation, conversationId)
      this.conversations.set(conversationId, conversation)
      return ok({ response: result.response, traces: [...this.traces] })
    } catch (error) {
      if (error instanceof AgentError) {
        return fail(error.code, error.message)
      }
      return fail('agent.internal_error', error instanceof Error ? error.message : String(error))
    }
  }

  // ── 任务生命周期 ──────────────────────────────────────────────

  private async startTask(goal: string): Promise<void> {
    const id = this.nextId('task')
    const now = this.now()
    const task: TaskItem = {
      id,
      title: goal.slice(0, 60),
      status: 'queued',
      steps: [],
      createdAt: now,
      updatedAt: now,
    }
    this.tasks.set(id, task)
    this.currentTaskId = id
    this.trace({ taskId: id, event: 'task.created', at: now })

    this.transition('pending')
    this.transition('planning')
    await this.planAsync(task)
  }

  /** planner 拆解（planning → running / failed）。 */
  private async planAsync(task: TaskItem): Promise<void> {
    const plan = await this.planner.plan({ title: task.title, goal: task.title })
    if (!isOk(plan)) {
      this.transition('failed')
      task.message = plan.message
      task.updatedAt = this.now()
      this.trace({ taskId: task.id, event: 'task.failed', at: this.now() })
      return
    }
    const steps = plan.data?.steps ?? []
    if (steps.length === 0) {
      this.transition('failed')
      task.message = 'planner 没有产出任何步骤'
      task.updatedAt = this.now()
      this.trace({ taskId: task.id, event: 'task.failed', at: this.now() })
      return
    }
    const first = steps[0]
    if (first !== undefined) {
      steps[0] = { ...first, status: 'running', startedAt: this.now() }
    }
    task.steps = steps
    task.updatedAt = this.now()
    this.transition('running')
    this.trace({ taskId: task.id, event: 'task.started', at: this.now() })
    if (first !== undefined) {
      this.trace({ taskId: task.id, event: 'task.step_started', stepId: first.id, at: this.now() })
    }
  }

  /** 状态迁移（canTransitionTask 门禁）。 */
  private transition(to: TaskState): void {
    const task = this.currentTaskId !== undefined ? this.tasks.get(this.currentTaskId) : undefined
    if (task === undefined) throw new AgentError('agent.no_task', '当前没有任务')
    const from = task.status
    if (!canTransitionTask(from, to)) {
      throw new AgentError('task.invalid_transition', `非法状态迁移 ${from} -> ${to}`)
    }
    task.status = to
    task.updatedAt = this.now()
    this.emit({ type: 'taskState', taskId: task.id, state: to })
  }

  private isTerminalTask(taskId: string): boolean {
    const task = this.tasks.get(taskId)
    return task === undefined || task.status === 'completed' || task.status === 'failed' || task.status === 'stopped'
  }

  private finishTaskIfRunning(): void {
    const task = this.currentTaskId !== undefined ? this.tasks.get(this.currentTaskId) : undefined
    if (task === undefined || task.status !== 'running') return
    this.transition('completed')
    const now = this.now()
    task.steps = task.steps.map((step) => ({ ...step, status: 'completed' as const, endedAt: now }))
    task.updatedAt = now
    this.trace({ taskId: task.id, event: 'task.completed', at: now })
  }

  private failTaskIfRunning(message: string): void {
    const task = this.currentTaskId !== undefined ? this.tasks.get(this.currentTaskId) : undefined
    if (task === undefined || task.status !== 'running') return
    this.transition('failed')
    task.message = message
    task.updatedAt = this.now()
    this.trace({ taskId: task.id, event: 'task.failed', at: this.now() })
  }

  // ── 对话循环 ──────────────────────────────────────────────────

  /**
   * 流式取一次模型回复：text_delta 逐个推给事件出口（SSE 逐字输出），
   * 同时汇总成 LlmCompletion 供后续逻辑使用（工具调用、消息落库）。
   */
  private async streamCompletion(messages: LlmMessage[]): Promise<LlmCompletion> {
    const chunks: LlmStreamChunk[] = []
    const options = { tools: this.llmToolDeclarations(), temperature: 0.7 }
    for await (const chunk of this.llm.chatCompletion(messages, options)) {
      chunks.push(chunk)
      if (chunk.kind === 'text_delta' && chunk.text !== undefined && chunk.text !== '') {
        this.emit({ type: 'textDelta', delta: chunk.text })
      }
    }
    return foldChunks(chunks, this.llm.model)
  }

  private async runLoop(
    conversation: ChatMessage[],
    conversationId: string,
  ): Promise<{ response: SendMessageResponse }> {
    for (let round = 0; round < this.maxToolRounds; round += 1) {
      if (this.isTurnAborted()) {
        return this.finishAbortedTurn(conversation, conversationId)
      }

      for (const steerText of this.drainSteerMessages()) {
        conversation.push({
          id: this.nextId('msg'),
          role: 'user',
          parts: [{ type: 'text', text: `[实时纠偏指令] ${steerText}` }],
          createdAt: this.now(),
        })
      }

      const llmMessages = this.buildLlmMessages(this.compactForLlm(conversation))

      let completion: LlmCompletion
      try {
        completion = await this.streamCompletion(llmMessages)
      } catch (error) {
        const message = error instanceof LlmError ? error.message : error instanceof Error ? error.message : String(error)
        const code = error instanceof LlmError ? error.code : 'agent.internal_error'
        const reply = this.makeAssistantMessage(`处理失败（${code}）：${message}`)
        conversation.push(reply)
        this.failTaskIfRunning(message)
        const response = this.buildResponse(conversationId, reply)
        return { response }
      }

      if (this.isTurnAborted()) {
        return this.finishAbortedTurn(conversation, conversationId)
      }

      if (completion.toolCalls.length === 0) {
        const reply = this.makeAssistantMessage(completion.text)
        conversation.push(reply)
        this.finishTaskIfRunning()
        const response = this.buildResponse(conversationId, reply)
        return { response }
      }

      // 工具回合：先落 assistant 消息（toolCalls in_progress）
      const assistant = this.makeAssistantMessage(completion.text, completion.toolCalls)
      conversation.push(assistant)

      const needsConfirmation = await this.dispatchToolCalls(conversation, completion.toolCalls)
      if (this.isTurnAborted()) {
        return this.finishAbortedTurn(conversation, conversationId)
      }
      if (needsConfirmation) {
        const confirm = this.makeAssistantMessage('该操作需要你的确认，请回复「确认」继续。')
        conversation.push(confirm)
        const response = this.buildResponse(conversationId, confirm)
        return { response }
      }
    }

    // 工具轮次超限
    const reply = this.makeAssistantMessage('工具轮次超限，任务终止。')
    conversation.push(reply)
    this.failTaskIfRunning('工具轮次超限')
    const response = this.buildResponse(conversationId, reply)
    return { response }
  }

  private finishAbortedTurn(
    conversation: ChatMessage[],
    conversationId: string,
  ): { response: SendMessageResponse } {
    const repaired = ensureToolCallIntegrity(conversation)
    conversation.splice(0, conversation.length, ...repaired.messages)
    const reason = this.abortReason || '任务已中止'
    this.pendingCalls = []
    this.stopTaskIfRunning(reason)
    const reply = this.makeAssistantMessage(`任务已中止：${reason}`)
    conversation.push(reply)
    const response = this.buildResponse(conversationId, reply)
    return { response }
  }

  // ── 工具调度 ──────────────────────────────────────────────────

  /** 返回 true 表示有高风险工具需要用户确认（进入 pending_user_answer）。 */
  private async dispatchToolCalls(
    conversation: ChatMessage[],
    toolCalls: LlmToolCall[],
  ): Promise<boolean> {
    const pendingList: PendingToolCall[] = []
    const immediate: Array<{ callId: string; capabilityId: string; args: Record<string, unknown> }> = []

    for (const call of toolCalls) {
      const manifest = this.tools.get(call.name)
      if (manifest === undefined) {
        this.appendToolError(conversation, call.id, call.name, PA_ERROR_CODES.tool.notFound, `工具不存在: ${call.name}`)
        continue
      }
      const args = this.tryParseArgs(call.arguments)
      if (args === null) {
        this.appendToolError(conversation, call.id, call.name, PA_ERROR_CODES.tool.invalidArgs, '工具参数不是合法 JSON')
        continue
      }
      const needsConfirm = manifest.requiresConfirmation === true || requiresConfirmation(manifest.riskLevel)
      if (needsConfirm) {
        pendingList.push({
          call: { callId: call.id, capabilityId: call.name, args, status: 'in_progress' },
          capabilityId: call.name,
          args,
        })
      } else {
        immediate.push({ callId: call.id, capabilityId: call.name, args })
      }
    }

    // 即时工具全部执行完再进入下一轮（保证 conversation 顺序确定性）
    for (const item of immediate) {
      await this.executeOne(conversation, item.callId, item.capabilityId, item.args)
    }

    if (pendingList.length > 0) {
      this.pendingCalls = pendingList
      this.transition('pending_user_answer')
      return true
    }
    return false
  }

  private async executePendingCalls(conversation: ChatMessage[]): Promise<void> {
    const pending = this.pendingCalls
    this.pendingCalls = []
    for (const item of pending) {
      await this.executeOne(conversation, item.call.callId, item.capabilityId, item.args)
    }
  }

  private async executeOne(
    conversation: ChatMessage[],
    callId: string,
    capabilityId: string,
    args: Record<string, unknown>,
  ): Promise<void> {
    if (this.isTurnAborted()) {
      const abortedResult: InvocationResult = {
        invocationId: callId,
        capabilityId,
        status: 'error',
        errorCode: PA_ERROR_CODES.task.cancelled,
        errorMessage: this.abortReason || '任务已中止',
      }
      this.emit({ type: 'toolCall', callId, capabilityId, status: 'aborted', args })
      this.appendToolResult(conversation, callId, abortedResult)
      for (const message of conversation) {
        if (message.role !== 'assistant' || message.toolCalls === undefined) continue
        for (const call of message.toolCalls) {
          if (call.callId === callId) {
            call.status = 'aborted'
            call.errorCode = PA_ERROR_CODES.task.cancelled
          }
        }
      }
      return
    }

    const manifest = this.tools.get(capabilityId)
    let request: InvocationRequest = {
      invocationId: callId,
      capabilityId,
      args,
      timeoutMs: manifest?.timeoutMs,
    }
    let result: InvocationResult
    try {
      if (this.toolHooks?.beforeToolCall) {
        const decision = await this.toolHooks.beforeToolCall(request)
        if (decision && decision.allow === false) {
          const denied: InvocationResult = {
            invocationId: callId,
            capabilityId,
            status: 'error',
            errorCode: PA_ERROR_CODES.tool.denied,
            errorMessage: decision.reason ?? `钩子拦截了工具 ${capabilityId}`,
          }
          this.emit({
            type: 'toolCall',
            callId,
            capabilityId,
            status: 'error',
            args,
            errorCode: denied.errorCode,
          })
          this.appendToolResult(conversation, callId, denied)
          this.updateToolCallStatus(conversation, callId, denied)
          await this.toolHooks?.afterToolCall?.(request, denied)
          return
        }
        if (decision && decision.allow === true && decision.args !== undefined) {
          request = { ...request, args: decision.args }
        }
      }

      this.emit({
        type: 'toolCall',
        callId,
        capabilityId,
        status: 'in_progress',
        args: request.args ?? {},
      })
      result = await this.executor.execute(request)
    } catch (error) {
      result = {
        invocationId: callId,
        capabilityId,
        status: 'error',
        errorCode: PA_ERROR_CODES.tool.invocationFailed,
        errorMessage: error instanceof Error ? error.message : String(error),
      }
    }
    if (this.toolHooks?.afterToolCall) {
      await this.toolHooks.afterToolCall(request, result)
    }
    this.emit({
      type: 'toolCall',
      callId,
      capabilityId,
      status: result.status === 'ok' ? 'completed' : 'error',
      args: request.args ?? {},
      ...(result.result === undefined ? {} : { result: result.result }),
      ...(result.errorCode === undefined ? {} : { errorCode: result.errorCode }),
    })
    this.appendToolResult(conversation, callId, result)
    this.updateToolCallStatus(conversation, callId, result)
  }

  // ── 消息构造 / 序列化 ─────────────────────────────────────────

  private buildLlmMessages(conversation: ChatMessage[]): LlmMessage[] {
    const out: LlmMessage[] = [{ role: 'system', content: this.systemPrompt }]
    for (const message of conversation) {
      const text = message.parts
        .filter((part) => part.type === 'text')
        .map((part) => part.text)
        .join('')
      if (message.role === 'user') {
        out.push({ role: 'user', content: text })
      } else if (message.role === 'assistant') {
        out.push({
          role: 'assistant',
          content: text,
          toolCalls: (message.toolCalls ?? []).map((call) => ({
            id: call.callId,
            name: call.capabilityId,
            arguments: JSON.stringify(call.args),
          })),
        })
      } else if (message.role === 'tool') {
        out.push({
          role: 'tool',
          content: text,
          // 工具消息用 targetId 携带 callId（契约内可用字段，避免扩张 schema）
          toolCallId: message.targetId,
        })
      }
    }
    return out
  }

  private llmToolDeclarations(): Array<{ name: string; description: string; parameters: Record<string, unknown> }> {
    return [...this.tools.values()].map((tool) => ({
      name: tool.name,
      description: tool.description,
      parameters: tool.inputSchema,
    }))
  }

  private makeUserMessage(data: SendMessageRequest): ChatMessage {
    return {
      id: this.nextId('msg'),
      role: 'user',
      parts: [{ type: 'text', text: data.text }],
      createdAt: this.now(),
      targetType: data.targetType,
      targetId: data.targetId,
    }
  }

  private makeAssistantMessage(text: string, toolCalls: LlmToolCall[] = []): ChatMessage {
    return {
      id: this.nextId('msg'),
      role: 'assistant',
      parts: [{ type: 'text', text }],
      toolCalls: toolCalls.map((call) => ({
        callId: call.id,
        capabilityId: call.name,
        args: this.tryParseArgs(call.arguments) ?? {},
        status: 'in_progress',
      })),
      createdAt: this.now(),
    }
  }

  private appendToolResult(conversation: ChatMessage[], callId: string, result: InvocationResult): void {
    conversation.push({
      id: this.nextId('msg'),
      role: 'tool',
      parts: [{ type: 'text', text: JSON.stringify(result) }],
      createdAt: this.now(),
      targetId: callId,
    })
  }

  private appendToolError(
    conversation: ChatMessage[],
    callId: string,
    capabilityId: string,
    errorCode: string,
    errorMessage: string,
  ): void {
    const result: InvocationResult = {
      invocationId: callId,
      capabilityId,
      status: 'error',
      errorCode,
      errorMessage,
    }
    this.appendToolResult(conversation, callId, result)
    this.updateToolCallStatus(conversation, callId, result)
  }

  private updateToolCallStatus(conversation: ChatMessage[], callId: string, result: InvocationResult): void {
    for (const message of conversation) {
      if (message.role !== 'assistant' || message.toolCalls === undefined) continue
      for (const call of message.toolCalls) {
        if (call.callId !== callId) continue
        call.status = result.status === 'ok' ? 'completed' : 'error'
        call.result = result.result
        call.errorCode = result.errorCode
      }
    }
  }

  private buildResponse(conversationId: string, message: ChatMessage): SendMessageResponse {
    const response: SendMessageResponse = { conversationId, message, taskId: this.currentTaskId }
    const parsed = sendMessageResponseSchema.safeParse(response)
    if (!parsed.success) {
      throw new AgentError('agent.invalid_response', `响应不符合契约: ${parsed.error.message}`)
    }
    return response
  }

  private trace(event: Omit<TaskTrace, 'at'> & { at?: string }): void {
    this.traces.push({ ...event, at: event.at ?? this.now() })
  }

  private tryParseArgs(raw: string): Record<string, unknown> | null {
    const trimmed = raw.trim()
    if (trimmed === '') return {}
    try {
      const value = JSON.parse(trimmed) as unknown
      if (typeof value === 'object' && value !== null && !Array.isArray(value)) {
        return value as Record<string, unknown>
      }
      return null
    } catch {
      return null
    }
  }

  private nextId(prefix: string): string {
    this.idCounter += 1
    return `${prefix}_${this.idCounter}`
  }

  private now(): string {
    return this.clock().toISOString()
  }
}

/** 便捷构造。 */
export function createAgent(options: AgentOptions): Agent {
  return new Agent(options)
}

/** 校验辅助：agent 产出的消息必须符合聊天契约（测试自证用）。 */
export function assertValidChatMessage(message: ChatMessage): void {
  const parsed = chatMessageSchema.safeParse(message)
  if (!parsed.success) {
    throw new AgentError('agent.invalid_message', `消息不符合契约: ${parsed.error.message}`)
  }
}
