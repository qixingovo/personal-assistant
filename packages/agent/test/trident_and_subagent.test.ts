import { describe, expect, it } from 'vitest'
import type { ChatMessage, InvocationRequest, InvocationResult, ToolManifestEntry } from '@pa/contract'
import { PA_ERROR_CODES } from '@pa/contract'
import { MockLlmProvider } from '@pa/llm'
import { Planner } from '@pa/planner'
import {
  Agent,
  SubagentRunner,
  ensureToolCallIntegrity,
  tridentCompact,
  type ToolExecutor,
} from '../src/index.js'

const READ_TOOL: ToolManifestEntry = {
  id: 'file.read',
  name: 'file.read',
  description: '读取文件',
  riskLevel: 'low',
  inputSchema: { type: 'object', properties: { path: { type: 'string' } } },
  timeoutMs: 30_000,
}

const WRITE_TOOL: ToolManifestEntry = {
  id: 'file.write',
  name: 'file.write',
  description: '写入文件',
  riskLevel: 'high',
  requiresConfirmation: true,
  inputSchema: {
    type: 'object',
    properties: { path: { type: 'string' }, content: { type: 'string' } },
  },
  timeoutMs: 30_000,
}

const FIXED_TIME = '2026-11-27T10:00:00.000Z'

function makeToolPairMessages(): ChatMessage[] {
  return [
    { id: 'm1', role: 'user', parts: [{ type: 'text', text: '读取日志' }], createdAt: FIXED_TIME },
    {
      id: 'm2',
      role: 'assistant',
      parts: [{ type: 'text', text: '' }],
      toolCalls: [{ callId: 'c1', capabilityId: 'file.read', args: { path: 'a.log' }, status: 'completed' }],
      createdAt: FIXED_TIME,
    },
    {
      id: 'm3',
      role: 'tool',
      parts: [{ type: 'text', text: `{"ok":true,"data":"${'A'.repeat(2000)}"}` }],
      createdAt: FIXED_TIME,
      targetId: 'c1',
    },
    {
      id: 'm4',
      role: 'assistant',
      parts: [{ type: 'text', text: '' }],
      toolCalls: [{ callId: 'c2', capabilityId: 'file.read', args: { path: 'a.log' }, status: 'completed' }],
      createdAt: FIXED_TIME,
    },
    {
      id: 'm5',
      role: 'tool',
      parts: [{ type: 'text', text: '{"ok":true,"data":"latest content"}' }],
      createdAt: FIXED_TIME,
      targetId: 'c2',
    },
    { id: 'm6', role: 'user', parts: [{ type: 'text', text: '继续' }], createdAt: FIXED_TIME },
    { id: 'm7', role: 'assistant', parts: [{ type: 'text', text: '好的，已完成。' }], createdAt: FIXED_TIME },
  ]
}

describe('Trident compaction & tool-pair integrity', () => {
  it('supersedes stale duplicate tool outputs and preserves valid pairs under tight budget', () => {
    const msgs = makeToolPairMessages()
    const { messages, stats } = tridentCompact(msgs, {
      tokenBudget: 180,
      keepRecentMessages: 2,
      maxToolResultChars: 300,
    })

    expect(stats.estimatedTokensAfter).toBeLessThan(stats.estimatedTokensBefore)
    // Stage 3 压缩后不应残留孤立 tool 消息
    const orphanTools = messages.filter((m, idx) => {
      if (m.role !== 'tool') return false
      const hasPrevAssistant = messages
        .slice(0, idx)
        .some((prev) => prev.role === 'assistant' && prev.toolCalls?.some((c) => c.callId === m.targetId))
      return !hasPrevAssistant
    })
    expect(orphanTools).toHaveLength(0)
  })

  it('repairs orphan tool results and missing aborted tool calls', () => {
    const broken: ChatMessage[] = [
      { id: 'orphan', role: 'tool', parts: [{ type: 'text', text: 'orphan' }], createdAt: FIXED_TIME, targetId: 'none' },
      {
        id: 'pending_asst',
        role: 'assistant',
        parts: [{ type: 'text', text: '' }],
        toolCalls: [{ callId: 'c99', capabilityId: 'file.read', args: {}, status: 'in_progress' }],
        createdAt: FIXED_TIME,
      },
    ]
    const repaired = ensureToolCallIntegrity(broken)
    expect(repaired.repairedCount).toBe(2)
    expect(repaired.messages.some((m) => m.id === 'orphan')).toBe(false)
    const toolReply = repaired.messages.find((m) => m.role === 'tool' && m.targetId === 'c99')
    expect(toolReply).toBeDefined()
    const asst = repaired.messages.find((m) => m.id === 'pending_asst')
    expect(asst?.toolCalls?.[0]?.status).toBe('aborted')
  })
})

describe('Agent steer / abort & SubagentRunner', () => {
  it('injects live steer instruction between tool rounds and supports clean abort', async () => {
    const seenPrompts: string[] = []
    const plannerLlm = new MockLlmProvider({
      model: 'mock-plan',
      replies: [{ kind: 'text', text: '{"steps":[{"title":"执行文件读取"}]}' }],
    })
    const llm = new MockLlmProvider({
      model: 'mock-steer',
      hook: ({ messages }) => {
        seenPrompts.push(messages.map((m) => `${m.role}:${m.content}`).join('\n'))
      },
      replies: [
        {
          kind: 'tool',
          toolCalls: [{ id: 'tc1', name: 'file.read', arguments: '{"path":"a.txt"}' }],
        },
        { kind: 'text', text: '收到纠偏并完成' },
      ],
    })

    const planner = new Planner(plannerLlm)
    let agent!: Agent
    const executor: ToolExecutor = {
      async execute(req: InvocationRequest): Promise<InvocationResult> {
        agent.steer('请改查 b.txt')
        return { invocationId: req.invocationId, capabilityId: req.capabilityId, status: 'ok', result: { ok: true } }
      },
    }

    agent = new Agent({ llm, planner, executor, tools: [READ_TOOL, WRITE_TOOL] })
    const res = await agent.sendMessage({ text: '读取文件', conversationId: 'conv-steer' })
    expect(res.success).toBe(true)
    if (res.success && res.data) {
      expect(res.data.response.message.parts[0]).toEqual({ type: 'text', text: '收到纠偏并完成' })
    }
    expect(seenPrompts[1]).toContain('[实时纠偏指令] 请改查 b.txt')

    // Abort mid-turn via AbortSignal
    const controller = new AbortController()
    const abortAgent = new Agent({
      llm: new MockLlmProvider({
        model: 'mock-abort',
        hook: () => {
          controller.abort()
        },
        replies: [
          {
            kind: 'tool',
            toolCalls: [{ id: 'tc_ab', name: 'file.read', arguments: '{"path":"x"}' }],
          },
        ],
      }),
      planner,
      executor,
      tools: [READ_TOOL],
      turnControl: { abortSignal: controller.signal },
    })
    const abortedRes = await abortAgent.sendMessage({ text: '测试中止' })
    expect(abortedRes.success).toBe(true)
    expect(abortAgent.currentTask?.status).toBe('stopped')
  })

  it('enforces read-only role isolation and runs explore -> implement pipeline', async () => {
    const calls: string[] = []
    const executor: ToolExecutor = {
      async execute(req: InvocationRequest): Promise<InvocationResult> {
        calls.push(`${req.capabilityId}:${JSON.stringify(req.args)}`)
        return { invocationId: req.invocationId, capabilityId: req.capabilityId, status: 'ok', result: { done: true } }
      },
    }

    const plannerLlm = new MockLlmProvider({
      model: 'mock-plan-sub',
      replies: [{ kind: 'text', text: '{"steps":[{"title":"执行子任务"}]}' }],
    })
    const llm = new MockLlmProvider({
      model: 'mock-sub',
      replies: [
        {
          kind: 'tool',
          // 同时测试：1) file.write 在 explore 阶段被隐藏不可调用；2) 越出 scopePaths 的 file.read 被 ScopedToolExecutor 拦截记录
          toolCalls: [
            { id: 's1', name: 'file.write', arguments: '{"path":"src/a.ts","content":"x"}' },
            { id: 's2', name: 'file.read', arguments: '{"path":"outside/secret.txt"}' },
          ],
        },
        { kind: 'text', text: 'Explore 完成' },
        { kind: 'text', text: 'Implement 完成' },
      ],
    })

    const planner = new Planner(plannerLlm)
    const runner = new SubagentRunner({ llm, planner, executor, tools: [READ_TOOL, WRITE_TOOL] })

    const pipeline = await runner.runPipeline([
      { taskId: 't1', role: 'explore', goal: '调研代码结构', scopePaths: ['src'] },
      { taskId: 't2', role: 'implement', goal: '实施改动', scopePaths: ['src'] },
    ])

    expect(pipeline.allSucceeded).toBe(true)
    expect(pipeline.reports).toHaveLength(2)
    expect(pipeline.reports[0]!.deniedCalls).toHaveLength(1)
    expect(pipeline.reports[0]!.deniedCalls[0]!.capabilityId).toBe('file.read')
    expect(calls).toHaveLength(0)
    expect(PA_ERROR_CODES.tool.denied).toBe('tool.denied')
  })
})
