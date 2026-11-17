/**
 * 配对相关 API。
 * 注意：这两个接口本身不需要 token（verify 就是拿 token 的入口），
 * 所以直接 fetch，不走 lib/api.ts 的拦截逻辑。
 */
import { z } from 'zod'
import type { Envelope } from '@pa/contract'

const verifyResultSchema = z.object({
  token: z.string().min(1),
  expiresAt: z.number(),
})

export type VerifyResult = z.infer<typeof verifyResultSchema>

/** 配对失败的具体原因，供界面区分文案。 */
export type PairFailure = 'invalid_code' | 'network' | 'server' | 'malformed'

export class PairError extends Error {
  readonly reason: PairFailure
  constructor(reason: PairFailure, message: string) {
    super(message)
    this.name = 'PairError'
    this.reason = reason
  }
}

const envelopeShape = z
  .object({
    success: z.boolean(),
    code: z.string(),
    message: z.string(),
    data: z.unknown().nullable().optional(),
  })
  .passthrough()

/** 用 6 位配对码换 token。失败抛 PairError。 */
export async function verifyPairCode(code: string): Promise<VerifyResult> {
  let resp: Response
  try {
    resp = await fetch('/api/auth/verify', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ code }),
    })
  } catch {
    throw new PairError('network', '无法连接，请确认电脑上的服务正在运行')
  }

  const raw = await resp.text()
  let json: unknown
  try {
    json = JSON.parse(raw)
  } catch {
    throw new PairError('malformed', '服务返回了无法解析的内容')
  }

  const parsed = envelopeShape.safeParse(json)
  if (!parsed.success) {
    throw new PairError('malformed', '服务返回格式不正确')
  }
  const env = parsed.data as Envelope<unknown>

  if (!env.success) {
    // server 对无效码返回 401 + code=unauthorized
    if (resp.status === 401) throw new PairError('invalid_code', '配对码无效或已过期')
    throw new PairError('server', env.message.length > 0 ? env.message : '配对失败，请重试')
  }

  const data = verifyResultSchema.safeParse(env.data)
  if (!data.success) {
    throw new PairError('malformed', '服务返回的配对结果不完整')
  }
  return data.data
}
