/**
 * 统一响应信封 —— 对齐 Today 的双端约定：所有 API 返回同一外壳。
 * 形状：{ success, code, message, data?, info? }
 * 设计来源：ai.today.memory.MemoryEditEnvelope / 各 DTO 的 envelope 字段。
 */
import { z } from 'zod'

/** 错误附加信息（字段定位 / 可重试 / 详情）。 */
export const errorInfoSchema = z
  .object({
    field: z.string().min(1).optional(),
    retryable: z.boolean().optional(),
    details: z.record(z.string(), z.unknown()).optional(),
  })
  .strict()

export type ErrorInfo = z.infer<typeof errorInfoSchema>

/** 通用错误码（领域级错误码见 error-codes.ts）。 */
export const GENERIC_ERROR_CODES = [
  'ok',
  'invalid_request',
  'unauthorized',
  'not_found',
  'conflict',
  'limit_exceeded',
  'upstream_failed',
  'not_allowed',
  'internal_error',
] as const

export type GenericErrorCode = (typeof GENERIC_ERROR_CODES)[number]

/**
 * 构造信封 schema。
 * data 为 null 表示成功但无载荷；失败时 data 必须缺省或 null。
 */
export function envelopeSchema<T extends z.ZodTypeAny>(data: T) {
  return z
    .object({
      success: z.boolean(),
      code: z.string().min(1),
      message: z.string(),
      data: data.nullable().optional(),
      info: errorInfoSchema.optional(),
    })
    .strict()
}

export type Envelope<T> = {
  success: boolean
  code: string
  message: string
  data?: T | null
  info?: ErrorInfo
}

/** 成功信封。 */
export function ok<T>(data: T, code = 'ok', message = ''): Envelope<T> {
  return { success: true, code, message, data }
}

/** 失败信封。 */
export function fail(code: string, message: string, info?: ErrorInfo): Envelope<never> {
  return info === undefined
    ? { success: false, code, message }
    : { success: false, code, message, info }
}

/** 判断信封是否成功（同时收窄 data 类型不可行，故只做布尔判定）。 */
export function isOk(envelope: Envelope<unknown>): boolean {
  return envelope.success === true
}
