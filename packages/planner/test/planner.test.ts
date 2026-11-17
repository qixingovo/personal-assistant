import { describe, expect, it } from 'vitest'
import { isOk } from '@pa/contract'
import { taskStepSchema } from '@pa/contract'
import { MockLlmProvider } from '@pa/llm'
import type { LlmMessage } from '@pa/llm'
import { Planner } from '../src/index.js'

describe('Planner.plan', () => {
  it('把目标拆成步骤（mock 文本回复）', async () => {
    const llm = new MockLlmProvider({
      model: 'mock-planner',
      replies: [{ kind: 'text', text: '{"steps":[{"title":"收集"},{"title":"整理"},{"title":"输出"}]}' }],
    })
    const planner = new Planner(llm)
    const result = await planner.plan({ title: '周报', goal: '写一份本周周报' })

    expect(isOk(result)).toBe(true)
    if (isOk(result)) {
      expect(result.data?.steps).toHaveLength(3)
      for (const step of result.data?.steps ?? []) {
        expect(taskStepSchema.safeParse(step).success).toBe(true)
      }
      expect(result.data?.steps.map((s) => s.seq)).toEqual([0, 1, 2])
      // 请求确实把 goal 传给了 llm
      const messages = result.data?.messages as LlmMessage[]
      expect(messages.some((m) => m.content.includes('周报'))).toBe(true)
    }
  })

  it('llm 失败返回失败信封（不抛）', async () => {
    const llm = new MockLlmProvider({
      model: 'mock-planner',
      replies: [{ kind: 'failure', code: 'llm.upstream_error', message: '服务不可用', retryable: true }],
    })
    const planner = new Planner(llm)
    const result = await planner.plan({ title: 'x', goal: 'y' })

    expect(isOk(result)).toBe(false)
    if (!isOk(result)) {
      expect(result.code).toBe('llm.upstream_error')
      expect(result.info?.retryable).toBe(true)
    }
  })

  it('llm 返回垃圾文本 → 失败信封 malformed_response', async () => {
    const llm = new MockLlmProvider({
      model: 'mock-planner',
      replies: [{ kind: 'text', text: '我不会拆解。' }],
    })
    const planner = new Planner(llm)
    const result = await planner.plan({ title: 'x', goal: 'y' })

    expect(isOk(result)).toBe(false)
    if (!isOk(result)) {
      expect(result.code).toBe('planner.malformed_response')
    }
  })

  it('llm 返回非法步骤 → 失败信封 invalid_step', async () => {
    const llm = new MockLlmProvider({
      model: 'mock-planner',
      replies: [{ kind: 'text', text: '{"steps":[{"nope":true}]}' }],
    })
    const planner = new Planner(llm)
    const result = await planner.plan({ title: 'x', goal: 'y' })

    expect(isOk(result)).toBe(false)
    if (!isOk(result)) {
      expect(result.code).toBe('planner.invalid_step')
    }
  })

  it('自定义 stepIdPrefix 生效', async () => {
    const llm = new MockLlmProvider({
      model: 'mock-planner',
      replies: [{ kind: 'text', text: '{"steps":[{"title":"A"}]}' }],
    })
    const planner = new Planner(llm, { stepIdPrefix: 's_' })
    const result = await planner.plan({ title: 'x', goal: 'y' })

    if (isOk(result)) {
      expect(result.data?.steps[0]?.id.startsWith('s_')).toBe(true)
    }
  })

  it('plan 不抛出（所有路径收敛到信封）', async () => {
    const llm = new MockLlmProvider({ model: 'mock-planner', replies: [] })
    const planner = new Planner(llm)
    const result = await planner.plan({ title: 'x', goal: 'y' })
    expect(isOk(result)).toBe(false)
  })
})
