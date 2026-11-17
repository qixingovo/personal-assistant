/**
 * 参数校验 —— inputSchema(JSON Schema 片段) → zod 校验器。
 *
 * 为什么要自己写：注册表只声明 JSON Schema（给 LLM 看），
 * 而运行时需要真实的、能拒绝坏参数的校验。两者必须同源，
 * 否则「清单说必填」和「实际放行」会漂移。
 */
import { z, type ZodTypeAny } from 'zod'

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

/** 单个 property 的 JSON Schema 片段 → zod。无法识别的关键字忽略（放宽而非收紧）。 */
function propertySchema(prop: unknown): ZodTypeAny {
  if (!isPlainObject(prop)) return z.unknown()

  if (Array.isArray(prop['enum'])) {
    const values = prop['enum'].filter((v): v is string => typeof v === 'string')
    if (values.length === prop['enum'].length && values.length > 0) {
      const [first, ...rest] = values
      if (first !== undefined) return z.enum([first, ...rest] as [string, ...string[]])
    }
  }

  const type = prop['type']
  switch (type) {
    case 'string': {
      let s = z.string()
      if (typeof prop['minLength'] === 'number') s = s.min(prop['minLength'])
      if (typeof prop['maxLength'] === 'number') s = s.max(prop['maxLength'])
      if (typeof prop['pattern'] === 'string') s = s.regex(new RegExp(prop['pattern']))
      return s
    }
    case 'number': {
      let n = z.number()
      if (typeof prop['minimum'] === 'number') n = n.min(prop['minimum'])
      if (typeof prop['maximum'] === 'number') n = n.max(prop['maximum'])
      return n
    }
    case 'integer': {
      let n = z.number().int()
      if (typeof prop['minimum'] === 'number') n = n.min(prop['minimum'])
      if (typeof prop['maximum'] === 'number') n = n.max(prop['maximum'])
      return n
    }
    case 'boolean':
      return z.boolean()
    case 'array': {
      const item = propertySchema(prop['items'])
      let a = z.array(item)
      if (typeof prop['minItems'] === 'number') a = a.min(prop['minItems'])
      if (typeof prop['maxItems'] === 'number') a = a.max(prop['maxItems'])
      return a
    }
    case 'object':
      return objectSchema(prop)
    default:
      return z.unknown()
  }
}

/** object 形状的 JSON Schema 片段 → z.object（默认拒绝未知键，对齐 .strict()）。 */
export function objectSchema(schema: Record<string, unknown>): ZodTypeAny {
  const properties = isPlainObject(schema['properties']) ? schema['properties'] : {}
  const required = new Set<string>(
    Array.isArray(schema['required'])
      ? schema['required'].filter((r): r is string => typeof r === 'string')
      : [],
  )

  const shape: Record<string, ZodTypeAny> = {}
  for (const [name, prop] of Object.entries(properties)) {
    const base = propertySchema(prop)
    shape[name] = required.has(name) ? base : base.optional()
  }

  // 空 properties（未声明任何字段）：放行任意对象（宽松，不误伤无参数工具）。
  if (Object.keys(shape).length === 0) {
    return z.record(z.string(), z.unknown())
  }

  const obj = z.object(shape)
  return schema['additionalProperties'] === true ? obj.passthrough() : obj.strict()
}

/** 从 inputSchema 生成运行时校验器。 */
export function compileInputSchema(inputSchema: Record<string, unknown>): ZodTypeAny {
  return objectSchema(inputSchema)
}
