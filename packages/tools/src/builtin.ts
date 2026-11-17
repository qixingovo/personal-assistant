/**
 * 内置工具示例 —— calendar.list / memory.search / note.save。
 *
 * handler 由测试注入（任务要求：不依赖真实服务），
 * 这里只提供「清单 + 空 handler 占位」骨架；registerBuiltinTools 的
 * 最后一个参数允许替换 handler，便于测试桩注入。
 */
import { requiresConfirmation, type RiskLevel, type ToolManifestEntry } from '@pa/contract'
import type { ToolHandler, ToolRegistration } from './registry.js'

/** 内置工具清单定义（handler 为占位，注册时替换）。 */
export const BUILTIN_TOOL_DEFINITIONS: ReadonlyArray<{
  entry: Omit<ToolManifestEntry, 'requiresConfirmation'>
  handler: ToolHandler
}> = [
  {
    entry: {
      id: 'calendar.list',
      name: 'calendar.list',
      description: '列出指定日期范围内的日历事件。',
      inputSchema: {
        type: 'object',
        properties: {
          from: { type: 'string', description: '起始日期，ISO 8601（如 2026-01-01）' },
          to: { type: 'string', description: '结束日期，ISO 8601（如 2026-01-31）' },
          limit: { type: 'integer', minimum: 1, maximum: 200, description: '最多返回条数' },
        },
        required: ['from', 'to'],
      },
      outputSchema: {
        type: 'object',
        properties: {
          events: { type: 'array', items: { type: 'object' } },
        },
      },
      riskLevel: 'low',
      timeoutMs: 15_000,
    },
    handler: async () => {
      throw new Error('calendar.list 占位 handler：测试注入真实 handler')
    },
  },
  {
    entry: {
      id: 'memory.search',
      name: 'memory.search',
      description: '在记忆库里检索与关键词相关的条目。',
      inputSchema: {
        type: 'object',
        properties: {
          query: { type: 'string', minLength: 1, description: '检索关键词' },
          limit: { type: 'integer', minimum: 1, maximum: 100, description: '最多返回条数' },
        },
        required: ['query'],
      },
      outputSchema: {
        type: 'object',
        properties: {
          hits: { type: 'array', items: { type: 'object' } },
        },
      },
      riskLevel: 'low',
      timeoutMs: 15_000,
    },
    handler: async () => {
      throw new Error('memory.search 占位 handler：测试注入真实 handler')
    },
  },
  {
    entry: {
      id: 'note.save',
      name: 'note.save',
      description: '保存一条笔记（写入用户笔记存储）。',
      inputSchema: {
        type: 'object',
        properties: {
          title: { type: 'string', minLength: 1, description: '笔记标题' },
          body: { type: 'string', minLength: 1, description: '笔记正文' },
        },
        required: ['title', 'body'],
      },
      outputSchema: {
        type: 'object',
        properties: {
          id: { type: 'string' },
        },
      },
      // 写操作：默认 high，需要确认（示例演示风险门禁）。
      riskLevel: 'high',
      timeoutMs: 10_000,
    },
    handler: async () => {
      throw new Error('note.save 占位 handler：测试注入真实 handler')
    },
  },
]

/** 把内置工具定义转成可注册的 ToolRegistration，可替换 handler。 */
export function createBuiltinRegistration(
  definition: (typeof BUILTIN_TOOL_DEFINITIONS)[number],
  handler: ToolHandler = definition.handler,
): ToolRegistration {
  const entry: ToolManifestEntry = {
    ...definition.entry,
    requiresConfirmation: requiresConfirmation(definition.entry.riskLevel as RiskLevel),
  }
  return { entry, handler }
}

/** 把全部内置工具注册进注册表。 */
export function registerBuiltinTools(
  registry: { register(reg: ToolRegistration): void },
  handlers?: Partial<Record<string, ToolHandler>>,
): void {
  for (const definition of BUILTIN_TOOL_DEFINITIONS) {
    const injected = handlers?.[definition.entry.id]
    registry.register(createBuiltinRegistration(definition, injected ?? definition.handler))
  }
}
