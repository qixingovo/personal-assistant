import { z } from 'zod'
import type { Envelope, ErrorInfo } from '@pa/contract'
import { clearToken, getToken } from './auth.js'

/**
 * 统一信封的运行时形状（与 contract envelopeSchema 一致，轻量收窄用）。
 * 具体 data 由各调用方用 contract schema 校验。
 */
const envelopeShape = z
  .object({
    success: z.boolean(),
    code: z.string().min(1),
    message: z.string(),
    data: z.unknown().nullable().optional(),
    info: z
      .object({
        field: z.string().optional(),
        retryable: z.boolean().optional(),
        details: z.record(z.string(), z.unknown()).optional(),
      })
      .optional(),
  })
  .strict()

export type ParsedEnvelope<T> = Envelope<T>

/** 业务错误：信封 success=false 时抛出，带稳定错误码供 UI 映射。 */
export class ApiError extends Error {
  readonly code: string
  readonly info: ErrorInfo | undefined
  readonly status: number

  constructor(status: number, code: string, message: string, info?: ErrorInfo) {
    super(message)
    this.name = 'ApiError'
    this.code = code
    this.info = info
    this.status = status
  }
}

function parseEnvelope<T>(status: number, raw: string): Envelope<T> {
  let json: unknown
  try {
    json = JSON.parse(raw)
  } catch {
    throw new ApiError(status, 'response.invalid_json', '响应不是合法 JSON')
  }
  const parsed = envelopeShape.safeParse(json)
  if (!parsed.success) {
    throw new ApiError(status, 'response.malformed_envelope', '响应不符合统一信封格式')
  }
  const env = parsed.data as Envelope<T>
  if (!env.success) {
    throw new ApiError(status, env.code, env.message, env.info)
  }
  return env
}

async function request<T>(path: string, init: RequestInit = {}): Promise<T> {
  const token = getToken()
  const headers: Record<string, string> = {
    'content-type': 'application/json',
    ...(init.headers as Record<string, string> | undefined),
  }
  if (token !== null) headers.authorization = `Bearer ${token}`

  const resp = await fetch(path, { ...init, headers })
  const raw = await resp.text()

  // 401：token 失效/过期 → 丢掉本地 token，让界面回到配对屏。
  // 不在这里重试，避免多个并发请求各自重试造成风暴。
  if (resp.status === 401) {
    clearToken()
    const env = parseEnvelope<T>(resp.status, raw)
    throw new ApiError(resp.status, env.code, env.message, env.info)
  }

  const env = parseEnvelope<T>(resp.status, raw)
  if (env.data === undefined || env.data === null) {
    throw new ApiError(resp.status, env.code, env.message ?? '空响应载荷')
  }
  return env.data
}

/** GET + 信封 → data。 */
export function apiGet<T>(path: string): Promise<T> {
  return request<T>(path)
}

/** POST JSON + 信封 → data。 */
export function apiPost<T>(path: string, body: unknown): Promise<T> {
  return request<T>(path, { method: 'POST', body: JSON.stringify(body) })
}
