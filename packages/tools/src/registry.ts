/**
 * 工具注册表 —— 对齐 Today 的 ToolManifestEntry 注册方式。
 *
 * 职责边界：
 *   1. 只做「清单 + 处理器」的登记与查询，不执行任何工具；
 *   2. 注册时校验 entry 合法（zod schema）、id 唯一、handler 存在、
 *      inputSchema 与 handler 参数契约自洽（见 assertManifestConsistency）。
 *
 * 设计要点：注册即自检。任何不自洽的条目都在注册那一刻炸掉，
 * 而不是等到线上被 agent 选中才失败。
 */
import {
  PA_ERROR_CODES,
  requiresConfirmation,
  toolManifestEntrySchema,
  type ToolManifestEntry,
} from '@pa/contract'
import type { ZodTypeAny } from 'zod'

/** 工具处理器：拿经过校验的参数，返回任意可序列化载荷。 */
export type ToolHandler<TArgs = Record<string, unknown>, TResult = unknown> = (
  args: TArgs,
) => TResult | Promise<TResult>

/** 注册项：清单 + 处理器（+ 可选的参数运行时校验器）。 */
export interface ToolRegistration {
  entry: ToolManifestEntry
  handler: ToolHandler
  /**
   * 可选：与 inputSchema 一一对应的 zod 校验器。
   * 给了就在调用前做真实校验（推荐），不给只能做结构自检。
   */
  argsSchema?: ZodTypeAny
}

/** 注册/查询失败时抛出的领域错误。 */
export class ToolRegistryError extends Error {
  readonly code: string

  constructor(code: string, message: string) {
    super(message)
    this.name = 'ToolRegistryError'
    this.code = code
  }
}

/** inputSchema 里允许出现的 JSON Schema 顶层关键字（白名单）。 */
const ALLOWED_INPUT_SCHEMA_KEYS = new Set([
  'type',
  'properties',
  'required',
  'additionalProperties',
  'description',
  'title',
  'default',
  'examples',
  '$schema',
  'definitions',
  '$defs',
  'anyOf',
  'oneOf',
  'allOf',
  'not',
  'enum',
  'const',
])

/** 每个 property 允许出现的子关键字（白名单）。 */
const ALLOWED_PROPERTY_KEYS = new Set([
  'type',
  'description',
  'title',
  'default',
  'examples',
  'enum',
  'const',
  'items',
  'properties',
  'required',
  'additionalProperties',
  'minimum',
  'maximum',
  'minLength',
  'maxLength',
  'minItems',
  'maxItems',
  'pattern',
  'format',
  'anyOf',
  'oneOf',
  'allOf',
])

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

/**
 * 自检：inputSchema 必须是合法 JSON Schema 片段，且与 handler 的参数契约一致。
 *
 * 「一致」的可判定含义（不依赖运行时反射的玄学）：
 *   - inputSchema.type 若声明，必须是 'object'（handler 收的是 record）；
 *   - properties 与 required 的名字必须能在 args 里取到；
 *   - required 里的每一项都必须出现在 properties 中；
 *   - 给了 argsSchema 时，argsSchema 的 object 形状必须覆盖 inputSchema.properties 的键。
 *
 * 违反任一条即抛 ToolRegistryError('tool.invalid_args')。
 */
export function assertManifestConsistency(reg: ToolRegistration): void {
  const { entry, argsSchema } = reg
  const schema = entry.inputSchema

  if (!isPlainObject(schema)) {
    throw new ToolRegistryError(
      PA_ERROR_CODES.tool.invalidArgs,
      `tool "${entry.id}" 的 inputSchema 必须是对象`,
    )
  }

  for (const key of Object.keys(schema)) {
    if (!ALLOWED_INPUT_SCHEMA_KEYS.has(key)) {
      throw new ToolRegistryError(
        PA_ERROR_CODES.tool.invalidArgs,
        `tool "${entry.id}" 的 inputSchema 含未知关键字 "${key}"`,
      )
    }
  }

  const type = schema['type']
  if (type !== undefined && type !== 'object') {
    throw new ToolRegistryError(
      PA_ERROR_CODES.tool.invalidArgs,
      `tool "${entry.id}" 的 inputSchema.type 必须是 "object"，实际 ${JSON.stringify(type)}`,
    )
  }

  const required = schema['required']
  if (required !== undefined) {
    if (!Array.isArray(required) || required.some((r) => typeof r !== 'string')) {
      throw new ToolRegistryError(
        PA_ERROR_CODES.tool.invalidArgs,
        `tool "${entry.id}" 的 inputSchema.required 必须是字符串数组`,
      )
    }
  }

  const properties = schema['properties']
  if (properties !== undefined && !isPlainObject(properties)) {
    throw new ToolRegistryError(
      PA_ERROR_CODES.tool.invalidArgs,
      `tool "${entry.id}" 的 inputSchema.properties 必须是对象`,
    )
  }

  const propKeys = isPlainObject(properties) ? Object.keys(properties) : []
  const propKeySet = new Set(propKeys)

  for (const name of Array.isArray(required) ? required : []) {
    if (!propKeySet.has(name)) {
      throw new ToolRegistryError(
        PA_ERROR_CODES.tool.invalidArgs,
        `tool "${entry.id}" 的 required 字段 "${name}" 未在 properties 中声明`,
      )
    }
  }

  for (const name of propKeys) {
    const prop = (properties as Record<string, unknown>)[name]
    if (!isPlainObject(prop)) {
      throw new ToolRegistryError(
        PA_ERROR_CODES.tool.invalidArgs,
        `tool "${entry.id}" 的 properties.${name} 必须是对象`,
      )
    }
    for (const key of Object.keys(prop)) {
      if (!ALLOWED_PROPERTY_KEYS.has(key)) {
        throw new ToolRegistryError(
          PA_ERROR_CODES.tool.invalidArgs,
          `tool "${entry.id}" 的 properties.${name} 含未知关键字 "${key}"`,
        )
      }
    }
  }

  // handler 参数契约：给了 argsSchema 就必须是 object 形状，且覆盖 inputSchema 的必填键。
  if (argsSchema !== undefined) {
    if (!(argsSchema instanceof Object) || !('parse' in argsSchema)) {
      throw new ToolRegistryError(
        PA_ERROR_CODES.tool.invalidArgs,
        `tool "${entry.id}" 的 argsSchema 不是 zod schema`,
      )
    }
    const probe = argsSchema.safeParse({})
    if (!probe.success) {
      const missing = probe.error.issues
        .filter((issue) => issue.code === 'invalid_type' || issue.code === 'too_small')
        .map((issue) => issue.path.join('.'))
      const declaredRequired = new Set<string>(Array.isArray(required) ? required : [])
      for (const field of missing) {
        if (field.length > 0 && !declaredRequired.has(field)) {
          throw new ToolRegistryError(
            PA_ERROR_CODES.tool.invalidArgs,
            `tool "${entry.id}" 的 argsSchema 要求 "${field}"，但 inputSchema.required 未声明`,
          )
        }
      }
    }
  }
}

/**
 * 工具注册表。
 *
 * 不变式：注册表一旦建立即只读快照语义 —— list() 返回冻结副本，
 * 外部改数组不会污染注册表。
 */
export class ToolRegistry {
  readonly #items = new Map<string, ToolRegistration>()
  readonly #order: string[] = []

  /** 注册工具：校验清单合法 + id 唯一 + handler/参数契约自洽。 */
  register(reg: ToolRegistration): void {
    const parsed = toolManifestEntrySchema.safeParse(reg.entry)
    if (!parsed.success) {
      throw new ToolRegistryError(
        PA_ERROR_CODES.tool.invalidArgs,
        `tool 清单非法：${parsed.error.issues
          .map((i) => `${i.path.join('.') || '<root>'} ${i.message}`)
          .join('; ')}`,
      )
    }
    if (typeof reg.handler !== 'function') {
      throw new ToolRegistryError(
        PA_ERROR_CODES.tool.notFound,
        `tool "${reg.entry.id}" 缺少 handler`,
      )
    }
    if (this.#items.has(parsed.data.id)) {
      throw new ToolRegistryError(
        PA_ERROR_CODES.tool.invalidArgs,
        `tool id 重复注册：${parsed.data.id}`,
      )
    }

    const normalized: ToolRegistration = {
      // requiresConfirmation 默认由 riskLevel 推导（与 contract.requiresConfirmation 一致）。
      entry: {
        ...parsed.data,
        requiresConfirmation:
          parsed.data.requiresConfirmation ?? requiresConfirmation(parsed.data.riskLevel),
      },
      handler: reg.handler,
    }
    if (reg.argsSchema !== undefined) {
      normalized.argsSchema = reg.argsSchema
    }

    assertManifestConsistency(normalized)

    this.#items.set(normalized.entry.id, normalized)
    this.#order.push(normalized.entry.id)
  }

  /** 全部清单（注册顺序，冻结视图）。 */
  list(): readonly ToolManifestEntry[] {
    return Object.freeze(
      this.#order.map((id) => {
        const found = this.#items.get(id)
        if (found === undefined) {
          throw new ToolRegistryError(PA_ERROR_CODES.tool.notFound, `tool 索引损坏：${id}`)
        }
        return found.entry
      }),
    )
  }

  /** 按 id 取完整注册项（含 handler），不存在返回 undefined。 */
  get(id: string): ToolRegistration | undefined {
    return this.#items.get(id)
  }

  /** 是否存在。 */
  has(id: string): boolean {
    return this.#items.has(id)
  }

  /** 已注册数量。 */
  get size(): number {
    return this.#items.size
  }

  /** 清空（测试用）。 */
  clear(): void {
    this.#items.clear()
    this.#order.length = 0
  }
}
