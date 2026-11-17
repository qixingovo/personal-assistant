import { describe, expect, it, vi } from 'vitest'
import { z } from 'zod'
import { PA_ERROR_CODES } from '@pa/contract'
import { ToolInvoker, ToolRegistry, type ToolRegistration } from '../src/index.js'

/** 用真实 ToolRegistry 组装 invoker（测试门禁与校验靠默认策略 + 注入 gate）。 */
function makeInvoker(registrations: ToolRegistration[]): {
  invoker: ToolInvoker
  registry: ToolRegistry
} {
  const registry = new ToolRegistry()
  for (const reg of registrations) registry.register(reg)
  const invoker = new ToolInvoker({ get: (id) => registry.get(id) })
  return { invoker, registry }
}

describe('ToolInvoker', () => {
  it('正常调用 → ok + result', async () => {
    const { invoker } = makeInvoker([
      {
        entry: { id: 'echo', name: 'echo', description: 'x', riskLevel: 'low' },
        handler: (args: { text: string }) => ({ echoed: args.text }),
      },
    ])
    const result = await invoker.invoke({
      invocationId: 'i1',
      capabilityId: 'echo',
      args: { text: 'hi' },
    })
    expect(result.status).toBe('ok')
    expect(result.result).toEqual({ echoed: 'hi' })
    expect(result.errorCode).toBeUndefined()
    expect(result.durationMs).toBeTypeOf('number')
  })

  it('不存在的工具 → not_found', async () => {
    const { invoker } = makeInvoker([])
    const result = await invoker.invoke({
      invocationId: 'i1',
      capabilityId: 'missing',
      args: {},
    })
    expect(result.status).toBe('error')
    expect(result.errorCode).toBe(PA_ERROR_CODES.tool.notFound)
  })

  it('高风险未确认 → denied', async () => {
    const { invoker } = makeInvoker([
      {
        entry: {
          id: 'danger',
          name: 'danger',
          description: 'x',
          riskLevel: 'high',
          inputSchema: { type: 'object', properties: { target: { type: 'string' } } },
        },
        handler: () => ({ done: true }),
      },
    ])
    const result = await invoker.invoke({
      invocationId: 'i1',
      capabilityId: 'danger',
      args: { target: 'x' },
    })
    expect(result.status).toBe('error')
    expect(result.errorCode).toBe(PA_ERROR_CODES.tool.denied)
  })

  it('门禁放行后高风险可执行', async () => {
    const { invoker } = makeInvoker([
      {
        entry: {
          id: 'danger',
          name: 'danger',
          description: 'x',
          riskLevel: 'high',
          inputSchema: { type: 'object', properties: { target: { type: 'string' } } },
        },
        handler: () => ({ done: true }),
      },
    ])
    invoker.setConfirmationGate(() => true)
    const result = await invoker.invoke({
      invocationId: 'i1',
      capabilityId: 'danger',
      args: { target: 'x' },
    })
    expect(result.status).toBe('ok')
    expect(result.result).toEqual({ done: true })
  })

  it('门禁抛错视为拒绝 → denied', async () => {
    const { invoker } = makeInvoker([
      {
        entry: { id: 'danger', name: 'danger', description: 'x', riskLevel: 'critical' },
        handler: () => ({ done: true }),
      },
    ])
    invoker.setConfirmationGate(() => {
      throw new Error('gate boom')
    })
    const result = await invoker.invoke({
      invocationId: 'i1',
      capabilityId: 'danger',
      args: {},
    })
    expect(result.status).toBe('error')
    expect(result.errorCode).toBe(PA_ERROR_CODES.tool.denied)
  })

  it('参数不合法 → invalid_args（argsSchema 路径）', async () => {
    const { invoker } = makeInvoker([
      {
        entry: {
          id: 'num',
          name: 'num',
          description: 'x',
          riskLevel: 'low',
          inputSchema: {
            type: 'object',
            properties: { n: { type: 'number', minimum: 1 } },
            required: ['n'],
          },
        },
        handler: (args: { n: number }) => ({ n: args.n }),
        argsSchema: z.object({ n: z.number().min(1) }),
      },
    ])
    const result = await invoker.invoke({
      invocationId: 'i1',
      capabilityId: 'num',
      args: { n: 0 },
    })
    expect(result.status).toBe('error')
    expect(result.errorCode).toBe(PA_ERROR_CODES.tool.invalidArgs)
  })

  it('参数不合法 → invalid_args（inputSchema 编译路径）', async () => {
    const { invoker } = makeInvoker([
      {
        entry: {
          id: 'greet',
          name: 'greet',
          description: 'x',
          riskLevel: 'low',
          inputSchema: {
            type: 'object',
            properties: { name: { type: 'string', minLength: 1 } },
            required: ['name'],
          },
        },
        handler: (args: { name: string }) => ({ hi: args.name }),
      },
    ])
    const result = await invoker.invoke({
      invocationId: 'i1',
      capabilityId: 'greet',
      args: { name: '' },
    })
    expect(result.status).toBe('error')
    expect(result.errorCode).toBe(PA_ERROR_CODES.tool.invalidArgs)
  })

  it('缺必填参数 → invalid_args', async () => {
    const { invoker } = makeInvoker([
      {
        entry: {
          id: 'greet',
          name: 'greet',
          description: 'x',
          riskLevel: 'low',
          inputSchema: {
            type: 'object',
            properties: { name: { type: 'string' } },
            required: ['name'],
          },
        },
        handler: () => ({ hi: 'x' }),
      },
    ])
    const result = await invoker.invoke({
      invocationId: 'i1',
      capabilityId: 'greet',
      args: {},
    })
    expect(result.status).toBe('error')
    expect(result.errorCode).toBe(PA_ERROR_CODES.tool.invalidArgs)
  })

  it('handler 抛错 → invocation_failed', async () => {
    const { invoker } = makeInvoker([
      {
        entry: { id: 'boom', name: 'boom', description: 'x', riskLevel: 'low' },
        handler: () => {
          throw new Error('handler blew up')
        },
      },
    ])
    const result = await invoker.invoke({
      invocationId: 'i1',
      capabilityId: 'boom',
      args: {},
    })
    expect(result.status).toBe('error')
    expect(result.errorCode).toBe(PA_ERROR_CODES.tool.invocationFailed)
    expect(result.errorMessage).toContain('handler blew up')
  })

  it('handler 异步 reject → invocation_failed', async () => {
    const { invoker } = makeInvoker([
      {
        entry: { id: 'reject', name: 'reject', description: 'x', riskLevel: 'low' },
        handler: async () => {
          throw new Error('async fail')
        },
      },
    ])
    const result = await invoker.invoke({
      invocationId: 'i1',
      capabilityId: 'reject',
      args: {},
    })
    expect(result.status).toBe('error')
    expect(result.errorCode).toBe(PA_ERROR_CODES.tool.invocationFailed)
  })

  it('超时 → timeout（注入短超时 + 挂起 handler）', async () => {
    const { invoker } = makeInvoker([
      {
        entry: {
          id: 'slow',
          name: 'slow',
          description: 'x',
          riskLevel: 'low',
          timeoutMs: 50,
        },
        handler: async () => {
          await new Promise((resolve) => setTimeout(resolve, 500))
          return { done: true }
        },
      },
    ])
    const result = await invoker.invoke({
      invocationId: 'i1',
      capabilityId: 'slow',
      args: {},
    })
    expect(result.status).toBe('error')
    expect(result.errorCode).toBe(PA_ERROR_CODES.tool.timeout)
  })

  it('请求级 timeoutMs 覆盖清单默认超时', async () => {
    const { invoker } = makeInvoker([
      {
        entry: {
          id: 'slow',
          name: 'slow',
          description: 'x',
          riskLevel: 'low',
          timeoutMs: 5_000,
        },
        handler: async () => {
          await new Promise((resolve) => setTimeout(resolve, 1_000))
          return { done: true }
        },
      },
    ])
    const result = await invoker.invoke({
      invocationId: 'i1',
      capabilityId: 'slow',
      args: {},
      timeoutMs: 10,
    })
    expect(result.status).toBe('error')
    expect(result.errorCode).toBe(PA_ERROR_CODES.tool.timeout)
  })

  it('超时后 handler 迟到的结果被丢弃，不再二次返回', async () => {
    const late = vi.fn(async () => {
      await new Promise((resolve) => setTimeout(resolve, 80))
      return { done: true }
    })
    const { invoker } = makeInvoker([
      {
        entry: { id: 'slow', name: 'slow', description: 'x', riskLevel: 'low', timeoutMs: 10 },
        handler: late,
      },
    ])
    const result = await invoker.invoke({ invocationId: 'i1', capabilityId: 'slow', args: {} })
    expect(result.status).toBe('error')
    expect(result.errorCode).toBe(PA_ERROR_CODES.tool.timeout)
    // 结果只返回一次
    expect(result.result).toBeUndefined()
  })

  it('快速 handler 在默认超时内正常返回', async () => {
    const { invoker } = makeInvoker([
      {
        entry: { id: 'fast', name: 'fast', description: 'x', riskLevel: 'low', timeoutMs: 1_000 },
        handler: () => ({ fast: true }),
      },
    ])
    const result = await invoker.invoke({ invocationId: 'i1', capabilityId: 'fast', args: {} })
    expect(result.status).toBe('ok')
  })

  it('seq 与 capabilityId 原样回显', async () => {
    const { invoker } = makeInvoker([
      {
        entry: { id: 'echo', name: 'echo', description: 'x', riskLevel: 'low' },
        handler: () => ({ ok: 1 }),
      },
    ])
    const result = await invoker.invoke({
      invocationId: 'inv-abc',
      capabilityId: 'echo',
      args: {},
      seq: 7,
    })
    expect(result.invocationId).toBe('inv-abc')
    expect(result.capabilityId).toBe('echo')
  })
})
