import { describe, expect, it } from 'vitest'
import { z } from 'zod'
import {
  ToolRegistry,
  ToolRegistryError,
  registerBuiltinTools,
  createBuiltinRegistration,
  BUILTIN_TOOL_DEFINITIONS,
} from '../src/index.js'

function noopHandler(): Record<string, never> {
  return {}
}

describe('ToolRegistry', () => {
  it('register + list + get 正常流转', () => {
    const registry = new ToolRegistry()
    registry.register({
      entry: {
        id: 'echo',
        name: 'echo',
        description: '回显',
        inputSchema: { type: 'object', properties: { text: { type: 'string' } } },
        riskLevel: 'low',
      },
      handler: noopHandler,
    })

    expect(registry.size).toBe(1)
    expect(registry.has('echo')).toBe(true)

    const listed = registry.list()
    expect(listed).toHaveLength(1)
    expect(listed[0]?.id).toBe('echo')
    // 清单项带默认值
    expect(listed[0]?.timeoutMs).toBe(30_000)
    expect(listed[0]?.requiresConfirmation).toBe(false)

    const got = registry.get('echo')
    expect(got).toBeDefined()
    expect(got?.entry.id).toBe('echo')
    expect(typeof got?.handler).toBe('function')
  })

  it('list 返回冻结副本（防外部污染）', () => {
    const registry = new ToolRegistry()
    registry.register({
      entry: { id: 'a', name: 'a', description: 'a', riskLevel: 'low' },
      handler: noopHandler,
    })
    const listed = registry.list()
    expect(Object.isFrozen(listed)).toBe(true)
    expect(() => {
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      ;(listed as any).push({})
    }).toThrow()
  })

  it('注册时校验清单合法：非法 entry 被拒', () => {
    const registry = new ToolRegistry()
    expect(() =>
      registry.register({
        entry: {
          // @ts-expect-error 故意缺 name
          id: 'x',
          description: '缺 name',
          riskLevel: 'low',
        },
        handler: noopHandler,
      }),
    ).toThrow(ToolRegistryError)

    expect(() =>
      registry.register({
        entry: {
          id: 'y',
          name: 'y',
          description: 'y',
          riskLevel: 'not-a-level',
        },
        handler: noopHandler,
      }),
    ).toThrow(/riskLevel|invalid/)

    expect(() =>
      registry.register({
        entry: { id: 'z', name: 'z', description: 'z', riskLevel: 'low' },
        handler: noopHandler,
      }),
    ).not.toThrow()
  })

  it('id 唯一：重复注册被拒', () => {
    const registry = new ToolRegistry()
    const reg = {
      entry: { id: 'dup', name: 'dup', description: 'dup', riskLevel: 'low' },
      handler: noopHandler,
    }
    registry.register(reg)
    expect(() => registry.register(reg)).toThrow(/重复/)
  })

  it('handler 缺失被拒', () => {
    const registry = new ToolRegistry()
    expect(() =>
      registry.register({
        entry: { id: 'no-handler', name: 'x', description: 'x', riskLevel: 'low' },
        // @ts-expect-error 故意缺 handler
        handler: undefined,
      }),
    ).toThrow(ToolRegistryError)
  })

  it('自检：inputSchema 与 handler 参数契约一致', () => {
    const registry = new ToolRegistry()

    // 1) inputSchema.type 非 object 被拒
    expect(() =>
      registry.register({
        entry: {
          id: 'bad-type',
          name: 'x',
          description: 'x',
          inputSchema: { type: 'string' },
          riskLevel: 'low',
        },
        handler: noopHandler,
      }),
    ).toThrow(/inputSchema/)

    // 2) required 字段未在 properties 声明被拒
    expect(() =>
      registry.register({
        entry: {
          id: 'bad-required',
          name: 'x',
          description: 'x',
          inputSchema: { type: 'object', required: ['ghost'] },
          riskLevel: 'low',
        },
        handler: noopHandler,
      }),
    ).toThrow(/required/)

    // 3) properties 里有非法子键被拒
    expect(() =>
      registry.register({
        entry: {
          id: 'bad-prop-key',
          name: 'x',
          description: 'x',
          inputSchema: {
            type: 'object',
            properties: { a: { type: 'string', evilKey: true } },
          },
          riskLevel: 'low',
        },
        handler: noopHandler,
      }),
    ).toThrow(/未知关键字/)

    // 4) 合法 schema 通过
    expect(() =>
      registry.register({
        entry: {
          id: 'good',
          name: 'x',
          description: 'x',
          inputSchema: {
            type: 'object',
            properties: { a: { type: 'string' }, b: { type: 'number' } },
            required: ['a'],
          },
          riskLevel: 'low',
        },
        handler: noopHandler,
      }),
    ).not.toThrow()
  })

  it('自检：argsSchema 契约与 inputSchema 冲突被拒', () => {
    const registry = new ToolRegistry()
    expect(() =>
      registry.register({
        entry: {
          id: 'conflict',
          name: 'x',
          description: 'x',
          inputSchema: {
            type: 'object',
            properties: { a: { type: 'string' } },
            required: [],
          },
          riskLevel: 'low',
        },
        handler: noopHandler,
        argsSchema: z.object({ mustHave: z.string() }),
      }),
    ).toThrow(/argsSchema|required/)
  })

  it('get 不存在返回 undefined', () => {
    const registry = new ToolRegistry()
    expect(registry.get('nope')).toBeUndefined()
    expect(registry.has('nope')).toBe(false)
  })
})

describe('内置工具示例', () => {
  it('注册内置工具且清单齐全', () => {
    const registry = new ToolRegistry()
    registerBuiltinTools(registry)
    expect(registry.size).toBe(3)
    const ids = registry.list().map((e) => e.id)
    expect(ids).toEqual(['calendar.list', 'memory.search', 'note.save'])
  })

  it('note.save 为 high 风险且 requiresConfirmation=true', () => {
    const reg = createBuiltinRegistration(BUILTIN_TOOL_DEFINITIONS[2]!)
    expect(reg.entry.riskLevel).toBe('high')
    expect(reg.entry.requiresConfirmation).toBe(true)
    const registry = new ToolRegistry()
    registry.register(reg)
    expect(registry.get('note.save')?.entry.requiresConfirmation).toBe(true)
  })

  it('calendar.list / memory.search 为 low 风险', () => {
    const registry = new ToolRegistry()
    registerBuiltinTools(registry)
    for (const id of ['calendar.list', 'memory.search']) {
      expect(registry.get(id)?.entry.riskLevel).toBe('low')
      expect(registry.get(id)?.entry.requiresConfirmation).toBe(false)
    }
  })

  it('占位 handler 注册后可替换为测试桩', () => {
    const registry = new ToolRegistry()
    const handler = () => ({ events: [] })
    registerBuiltinTools(registry, { 'calendar.list': handler })
    expect(registry.get('calendar.list')?.handler).toBe(handler)
  })
})
