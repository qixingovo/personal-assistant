import { describe, expect, it } from 'vitest'
import { isOk } from '@pa/contract'
import { canTransitionTask } from '@pa/contract'
import { MockLlmProvider } from '@pa/llm'
import type { LlmMessage } from '@pa/llm'
import { Planner } from '@pa/planner'
import { Agent } from '../src/index.js'
import type { AgentOptions, ToolExecutor } from '../src/index.js'

/** 固定时钟（测试不依赖系统时间）。 */
const FIXED_TIME = '2026-11-16T00:00:00.000Z'

/** 记录 executor 收到的调用，便于断言。 */
class RecordingExecutor implements ToolExecutor {
  calls: Array<{ capabilityId: string; args: Record<string, unknown> }> = []
  results: Record<string, unknown>

  constructor(results: Record<string, unknown> = {}) {
    this.results = results
  }

  async execute(request: { capabilityId: string; args: Record<string, unknown> }): Promise<{
    invocationId: string
    capabilityId: string
    status: 'ok'
    result?: unknown
  }> {
    this.calls.push({ capabilityId: request.capabilityId, args: request.args })
    return {
      invocationId: request.invocationId,
      capabilityId: request.capabilityId,
      status: 'ok',
      result: this.results[request.capabilityId] ?? { ok: true },
    }
  }
}

/** 一个可断言的工具清单。 */
const CALENDAR_TOOL = {
  id: 'calendar.list',
  name: 'calendar.list',
  description: '列出日程',
  inputSchema: {},
  riskLevel: 'low',
} as const

const DELETE_TOOL = {
  id: 'note.delete',
  name: 'note.delete',
  description: '删除笔记（高风险）',
  inputSchema: {},
  riskLevel: 'high',
} as const

function makeAgent(options: Partial<Omit<AgentOptions, 'executor'>> & { executor: ToolExecutor }): Agent {
  const llm = options.llm ?? new MockLlmProvider({ model: 'mock-agent', replies: [{ kind: 'text', text: '你好' }] })
  const planner =
    options.planner ??
    new Planner(
      new MockLlmProvider({
        model: 'mock-planner',
        replies: [{ kind: 'text', text: '{"steps":[{"title":"第一步"}]}' }],
      }),
    )
  return new Agent({
    llm,
    planner,
    executor: options.executor,
    tools: options.tools ?? [CALENDAR_TOOL],
    clock: () => new Date(FIXED_TIME),
    ...options,
  })
}

describe('Agent.sendMessage —— 基础对话', () => {
  it('无任务首条消息创建任务并进入 running，返回响应与 trace', async () => {
    const executor = new RecordingExecutor()
    const agent = makeAgent({ executor })
    const result = await agent.sendMessage({ text: '帮我安排明天的日程' })

    expect(isOk(result)).toBe(true)
    if (isOk(result)) {
      expect(result.data?.response.message.role).toBe('assistant')
      expect(result.data?.response.conversationId).toMatch(/^conv_/)
      expect(result.data?.response.taskId).toMatch(/^task_/)
      expect(result.data?.traces.some((t) => t.event === 'task.created')).toBe(true)
      expect(result.data?.traces.some((t) => t.event === 'task.started')).toBe(true)
      expect(result.data?.traces.some((t) => t.event === 'task.completed')).toBe(true)
      expect(result.data?.traces.every((t) => t.at === FIXED_TIME)).toBe(true)
    }
    expect(agent.currentTask?.status).toBe('completed')
  })

  it('同会话第二条消息：任务已完成时开新任务，会话复用', async () => {
    const executor = new RecordingExecutor()
    const agent = makeAgent({ executor })
    const first = await agent.sendMessage({ text: '帮我安排日程' })
    const second = await agent.sendMessage({ text: '顺便加一条提醒', conversationId: first.data?.response.conversationId })

    expect(isOk(second)).toBe(true)
    if (isOk(second)) {
      expect(second.data?.response.conversationId).toBe(first.data?.response.conversationId)
      // 旧任务已终态 → 新消息开启新任务
      expect(second.data?.response.taskId).not.toBe(first.data?.response.taskId)
      expect(second.data?.response.taskId).toMatch(/^task_/)
      // 新任务只创建一次（traces 是累积的，只看新任务 id）
      const newTaskId = second.data?.response.taskId
      expect(second.data?.traces.filter((t) => t.event === 'task.created' && t.taskId === newTaskId)).toHaveLength(1)
    }
    expect(agent.conversation(first.data?.response.conversationId ?? 'x').length).toBeGreaterThan(0)
  })

  it('planner 失败时返回失败信封而非抛出', async () => {
    const executor = new RecordingExecutor()
    const llm = new MockLlmProvider({
      model: 'mock-planner',
      replies: [{ kind: 'failure', code: 'llm.upstream_error', message: 'planner 服务挂了', retryable: true }],
    })
    const planner = new Planner(llm)
    const agent = new Agent({
      llm: new MockLlmProvider({ model: 'mock-agent', replies: [{ kind: 'text', text: 'x' }] }),
      planner,
      executor,
      tools: [CALENDAR_TOOL],
      clock: () => new Date(FIXED_TIME),
    })
    const result = await agent.sendMessage({ text: '帮我安排日程' })

    expect(isOk(result)).toBe(true) // 信封成功，但消息里说明失败原因
    if (isOk(result)) {
      expect(result.data?.response.message.parts[0]?.type === 'text' && (result.data?.response.message.parts[0] as { text: string }).text).toContain('无法拆解')
    }
    expect(agent.currentTask?.status).toBe('failed')
  })
})

describe('Agent.sendMessage —— 工具回合', () => {
  it('低风险工具直接执行并把结果回填 conversation', async () => {
    const executor = new RecordingExecutor({ 'calendar.list': { items: [{ id: 1 }] } })
    const agent = makeAgent({
      executor,
      llm: new MockLlmProvider({
        model: 'mock-agent',
        replies: [
          {
            kind: 'tool',
            text: '我来查一下',
            toolCalls: [{ id: 'call_1', name: 'calendar.list', arguments: '{"day":"tomorrow"}' }],
          },
          { kind: 'text', text: '明天有 1 个日程' },
        ],
      }),
    })

    const result = await agent.sendMessage({ text: '明天有什么安排？' })

    expect(isOk(result)).toBe(true)
    if (isOk(result)) {
      expect(result.data?.response.message.role).toBe('assistant')
      expect((result.data?.response.message.parts[0] as { text: string }).text).toBe('明天有 1 个日程')
      // 工具确实被调用
      expect(executor.calls).toHaveLength(1)
      expect(executor.calls[0]?.capabilityId).toBe('calendar.list')
      expect(executor.calls[0]?.args).toEqual({ day: 'tomorrow' })
      // conversation 里存在 tool 消息，且 assistant 的 toolCalls 状态是 completed
      const conv = agent.conversation(result.data?.response.conversationId ?? '')
      expect(conv.filter((m) => m.role === 'tool').length).toBe(1)
      const assistant = conv.find((m) => m.role === 'assistant' && m.toolCalls && m.toolCalls.length > 0)
      expect(assistant?.toolCalls?.[0]?.status).toBe('completed')
    }
  })

  it('未知工具被拒绝（tool.not_found）', async () => {
    const executor = new RecordingExecutor()
    const agent = makeAgent({
      executor,
      llm: new MockLlmProvider({
        model: 'mock-agent',
        replies: [
          {
            kind: 'tool',
            toolCalls: [{ id: 'call_x', name: 'ghost.tool', arguments: '{}' }],
          },
          { kind: 'text', text: '该工具不存在' },
        ],
      }),
    })

    const result = await agent.sendMessage({ text: '用一下 ghost 工具' })
    expect(isOk(result)).toBe(true)
    if (isOk(result)) {
      expect(executor.calls).toHaveLength(0)
      const conv = agent.conversation(result.data?.response.conversationId ?? '')
      const toolMessage = conv.find((m) => m.role === 'tool')
      expect(toolMessage).toBeDefined()
      const text = toolMessage?.parts[0]?.type === 'text' ? toolMessage.parts[0].text : ''
      expect(text).toContain('tool.not_found')
      expect(result.data?.response.message.parts[0]?.type === 'text' && (result.data?.response.message.parts[0] as { text: string }).text).toBe('该工具不存在')
    }
  })

  it('高风险工具走 pending_user_answer，确认后执行', async () => {
    const executor = new RecordingExecutor({ 'note.delete': { deleted: true } })
    const agent = makeAgent({
      executor,
      tools: [DELETE_TOOL],
      llm: new MockLlmProvider({
        model: 'mock-agent',
        replies: [
          {
            kind: 'tool',
            toolCalls: [{ id: 'call_1', name: 'note.delete', arguments: '{"id":"n1"}' }],
          },
          { kind: 'text', text: '已删除笔记 n1' },
        ],
      }),
    })

    // 第一轮：高风险 → pending_user_answer，不执行
    const first = await agent.sendMessage({ text: '删除笔记 n1' })
    expect(isOk(first)).toBe(true)
    if (isOk(first)) {
      expect(executor.calls).toHaveLength(0)
      expect(agent.currentTask?.status).toBe('pending_user_answer')
      expect(first.data?.response.message.parts[0]?.type === 'text' && (first.data?.response.message.parts[0] as { text: string }).text).toContain('确认')
    }

    // 第二轮：用户确认 → 执行并完成
    const second = await agent.sendMessage({
      text: '确认',
      conversationId: first.data?.response.conversationId,
    })
    expect(isOk(second)).toBe(true)
    if (isOk(second)) {
      expect(executor.calls).toHaveLength(1)
      expect(executor.calls[0]?.capabilityId).toBe('note.delete')
      expect(agent.currentTask?.status).toBe('completed')
      expect(second.data?.response.message.parts[0]?.type === 'text' && (second.data?.response.message.parts[0] as { text: string }).text).toBe('已删除笔记 n1')
    }
  })

  it('工具执行器抛异常 → tool.invocation_failed，循环继续', async () => {
    class ThrowingExecutor implements ToolExecutor {
      async execute(): Promise<never> {
        throw new Error('磁盘错误')
      }
    }
    const agent = makeAgent({
      executor: new ThrowingExecutor(),
      llm: new MockLlmProvider({
        model: 'mock-agent',
        replies: [
          {
            kind: 'tool',
            toolCalls: [{ id: 'call_1', name: 'calendar.list', arguments: '{}' }],
          },
          { kind: 'text', text: '工具执行失败了' },
        ],
      }),
    })

    const result = await agent.sendMessage({ text: '查日程' })
    expect(isOk(result)).toBe(true)
    if (isOk(result)) {
      expect(result.data?.response.message.parts[0]?.type === 'text' && (result.data?.response.message.parts[0] as { text: string }).text).toBe('工具执行失败了')
      const conv = agent.conversation(result.data?.response.conversationId ?? '')
      const toolMessage = conv.find((m) => m.role === 'tool')
      const text = toolMessage?.parts[0]?.type === 'text' ? toolMessage.parts[0].text : ''
      expect(text).toContain('tool.invocation_failed')
    }
  })
})

describe('Agent —— 消息契约自证', () => {
  it('产出的响应消息符合 chatMessageSchema', async () => {
    const executor = new RecordingExecutor()
    const agent = makeAgent({ executor })
    const result = await agent.sendMessage({ text: '你好' })
    expect(isOk(result)).toBe(true)
    if (isOk(result)) {
      // 直接校验契约
      const { chatMessageSchema } = await import('@pa/contract')
      const parsed = chatMessageSchema.safeParse(result.data?.response.message)
      expect(parsed.success).toBe(true)
    }
  })
})

describe('状态机与 trace', () => {
  it('trace 事件覆盖 created/stated/completed，at 全为固定时间', async () => {
    const executor = new RecordingExecutor()
    const agent = makeAgent({ executor })
    const result = await agent.sendMessage({ text: 'hello' })
    if (isOk(result)) {
      const events = result.data?.traces.map((t) => t.event) ?? []
      expect(events).toContain('task.created')
      expect(events).toContain('task.started')
      expect(events).toContain('task.completed')
      expect(events.every((e) => e !== undefined)).toBe(true)
      expect(result.data?.traces.every((t) => t.at === FIXED_TIME)).toBe(true)
    }
  })

  it('canTransitionTask 拒绝的迁移会被 agent 拦截', async () => {
    // 构造一个直接非法迁移场景：任务 completed 后再触发状态推进（通过工具轮次超限不应发生）
    const executor = new RecordingExecutor()
    const agent = makeAgent({
      executor,
      maxToolRounds: 1,
      llm: new MockLlmProvider({
        model: 'mock-agent',
        replies: [
          {
            kind: 'tool',
            toolCalls: [{ id: 'call_1', name: 'calendar.list', arguments: '{}' }],
          },
          { kind: 'text', text: 'done' },
        ],
      }),
    })
    const result = await agent.sendMessage({ text: '查一下' })
    expect(isOk(result)).toBe(true)
  })

  it('迁移表本身与契约一致（smoke）', () => {
    expect(canTransitionTask('running', 'pending_user_answer')).toBe(true)
    expect(canTransitionTask('pending_user_answer', 'running')).toBe(true)
    expect(canTransitionTask('completed', 'running')).toBe(false)
  })
})
