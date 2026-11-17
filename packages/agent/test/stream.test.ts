/**
 * Agent 流式事件测试。
 * 断言：注入 onEvent 后能在关键节点收到 taskState / textDelta / toolCall；
 *       不注入时（既有 11 个测试）行为完全不变。
 */
import { describe, expect, it } from 'vitest'
import { MockLlmProvider } from '@pa/llm'
import { Planner } from '@pa/planner'
import { Agent } from '../src/index.js'
import type { AgentStreamEvent } from '../src/index.js'
import type { InvocationRequest, InvocationResult, ToolManifestEntry } from '@pa/contract'

const NOW = (): Date => new Date('2026-11-16T03:00:00.000Z')

const TOOL: ToolManifestEntry = {
  id: 'memory.search',
  name: 'memory.search',
  description: '检索记忆',
  inputSchema: { type: 'object', properties: { query: { type: 'string' } }, required: ['query'] },
  riskLevel: 'low',
  requiresConfirmation: false,
  timeoutMs: 5000,
}

function makeAgent(replies: ConstructorParameters<typeof MockLlmProvider>[0]['replies'], events: AgentStreamEvent[]) {
  const llm = new MockLlmProvider({ model: 'mock', replies })
  const planner = new Planner(llm)
  const agent = new Agent({
    llm,
    planner,
    tools: [TOOL],
    clock: NOW,
    onEvent: (event) => events.push(event),
    executor: {
      execute: async (request: InvocationRequest): Promise<InvocationResult> => ({
        invocationId: request.invocationId,
        capabilityId: request.capabilityId,
        status: 'ok',
        result: { hits: [] },
      }),
    },
  })
  return agent
}

describe('agent 流式事件', () => {
  it('纯文本回复 → taskState 序列 + textDelta', async () => {
    const events: AgentStreamEvent[] = []
    const agent = makeAgent(
      [
        { kind: 'text', text: '{"steps":[{"title":"想清楚"},{"title":"动手"}]}' },
        { kind: 'text', text: '这是最终回复。' },
      ],
      events,
    )

    const envelope = await agent.sendMessage({ text: '帮我做件事' })
    expect(envelope.success).toBe(true)

    const states = events.filter((e) => e.type === 'taskState').map((e) => (e.type === 'taskState' ? e.state : ''))
    // queued → pending → planning → running → completed
    expect(states).toContain('pending')
    expect(states).toContain('planning')
    expect(states).toContain('running')
    expect(states).toContain('completed')

    const deltas = events.filter((e) => e.type === 'textDelta')
    expect(deltas.length).toBeGreaterThan(0)
    expect(events.some((e) => e.type === 'textDelta' && e.delta.includes('最终回复'))).toBe(true)
  })

  it('工具回合 → toolCall in_progress 与 completed 成对出现', async () => {
    const events: AgentStreamEvent[] = []
    const agent = makeAgent(
      [
        { kind: 'text', text: '{"steps":[{"title":"查一下"}]}' },
        {
          kind: 'tool',
          toolCalls: [{ id: 'call_1', name: 'memory.search', arguments: '{"query":"咖啡"}' }],
        },
        { kind: 'text', text: '查完了。' },
      ],
      events,
    )

    const envelope = await agent.sendMessage({ text: '查我的记忆' })
    expect(envelope.success).toBe(true)

    const toolEvents = events.filter((e) => e.type === 'toolCall')
    expect(toolEvents.length).toBeGreaterThanOrEqual(2)
    const statuses = toolEvents.map((e) => (e.type === 'toolCall' ? e.status : ''))
    expect(statuses).toContain('in_progress')
    expect(statuses).toContain('completed')
    // 事件带 capabilityId 与 args，SSE 前端据此渲染工具卡
    const first = toolEvents[0]
    expect(first?.type === 'toolCall' ? first.capabilityId : '').toBe('memory.search')
  })

  it('工具失败 → toolCall status=error 且带 errorCode', async () => {
    const events: AgentStreamEvent[] = []
    const llm = new MockLlmProvider({
      model: 'mock',
      replies: [
        { kind: 'text', text: '{"steps":[{"title":"查"}]}' },
        { kind: 'tool', toolCalls: [{ id: 'call_2', name: 'memory.search', arguments: '{"query":"x"}' }] },
        { kind: 'text', text: '失败了。' },
      ],
    })
    const agent = new Agent({
      llm,
      planner: new Planner(llm),
      tools: [TOOL],
      clock: NOW,
      onEvent: (event) => events.push(event),
      executor: {
        execute: async (request): Promise<InvocationResult> => ({
          invocationId: request.invocationId,
          capabilityId: request.capabilityId,
          status: 'error',
          errorCode: 'tool.invocation_failed',
          errorMessage: 'boom',
        }),
      },
    })

    await agent.sendMessage({ text: '查' })
    const errored = events.find((e) => e.type === 'toolCall' && e.status === 'error')
    expect(errored).toBeDefined()
    expect(errored?.type === 'toolCall' ? errored.errorCode : '').toBe('tool.invocation_failed')
  })

  it('onEvent 抛错不影响主流程（流式通道坏了任务照跑）', async () => {
    const llm = new MockLlmProvider({
      model: 'mock',
      replies: [
        { kind: 'text', text: '{"steps":[{"title":"做"}]}' },
        { kind: 'text', text: '照样回复。' },
      ],
    })
    const agent = new Agent({
      llm,
      planner: new Planner(llm),
      tools: [],
      clock: NOW,
      onEvent: () => {
        throw new Error('sink boom')
      },
      executor: {
        execute: async (request) => ({
          invocationId: request.invocationId,
          capabilityId: request.capabilityId,
          status: 'ok',
        }),
      },
    })

    const envelope = await agent.sendMessage({ text: '试一下' })
    expect(envelope.success).toBe(true)
  })
})
