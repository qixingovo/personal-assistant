/**
 * 配对码鉴权骨架（v1：内存实现，不引入数据库）。
 * pair → 6 位码 + 有效期；verify → 一次性码换 Bearer token；
 * token 存内存 map，默认 24h 过期。
 */
import { randomBytes, randomInt } from 'node:crypto'

export interface PairAuthOptions {
  /** 时钟注入（测试用），默认 Date.now。 */
  now?: () => number
  /** 配对码有效期 ms，默认 5 分钟。 */
  codeTtlMs?: number
  /** token 有效期 ms，默认 24 小时。 */
  tokenTtlMs?: number
  /** 配对码位数，默认 6。 */
  codeLength?: number
}

export interface PairRecord {
  code: string
  expiresAt: number
}

export interface VerifyResult {
  token: string
  expiresAt: number
}

const DEFAULT_CODE_TTL_MS = 5 * 60 * 1000
const DEFAULT_TOKEN_TTL_MS = 24 * 60 * 60 * 1000
const DEFAULT_CODE_LENGTH = 6

export class PairAuth {
  private readonly now: () => number
  private readonly codeTtlMs: number
  private readonly tokenTtlMs: number
  private readonly codeLength: number
  /** code → 记录（verify 成功后一次性删除）。 */
  private readonly pairs = new Map<string, PairRecord>()
  /** token → 过期时间。 */
  private readonly tokens = new Map<string, number>()

  constructor(options: PairAuthOptions = {}) {
    this.now = options.now ?? Date.now
    this.codeTtlMs = options.codeTtlMs ?? DEFAULT_CODE_TTL_MS
    this.tokenTtlMs = options.tokenTtlMs ?? DEFAULT_TOKEN_TTL_MS
    this.codeLength = options.codeLength ?? DEFAULT_CODE_LENGTH
  }

  get ttlSeconds(): number {
    return Math.floor(this.codeTtlMs / 1000)
  }

  createPair(): PairRecord {
    this.purgeExpired()
    const code = this.randomCode()
    const expiresAt = this.now() + this.codeTtlMs
    this.pairs.set(code, { code, expiresAt })
    return { code, expiresAt }
  }

  /** 校验配对码；成功则一次性消费并签发 token。 */
  verifyPair(code: string): VerifyResult | null {
    this.purgeExpired()
    const pair = this.pairs.get(code)
    if (pair === undefined) return null
    this.pairs.delete(code)
    if (pair.expiresAt <= this.now()) return null
    const token = randomBytes(16).toString('hex')
    const expiresAt = this.now() + this.tokenTtlMs
    this.tokens.set(token, expiresAt)
    return { token, expiresAt }
  }

  isValidToken(token: string): boolean {
    this.purgeExpired()
    const expiresAt = this.tokens.get(token)
    return expiresAt !== undefined && expiresAt > this.now()
  }

  private randomCode(): string {
    const n = randomInt(0, 10 ** this.codeLength)
    return n.toString().padStart(this.codeLength, '0')
  }

  private purgeExpired(): void {
    const now = this.now()
    for (const [code, pair] of this.pairs) {
      if (pair.expiresAt <= now) this.pairs.delete(code)
    }
    for (const [token, expiresAt] of this.tokens) {
      if (expiresAt <= now) this.tokens.delete(token)
    }
  }
}
