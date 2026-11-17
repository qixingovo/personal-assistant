import { describe, expect, it } from 'vitest'
import { PairAuth } from '../src/auth.js'

describe('PairAuth', () => {
  it('生成 6 位数字码，默认 5 分钟有效', () => {
    const now = 1_000_000
    const auth = new PairAuth({ now: () => now })
    const pair = auth.createPair()
    expect(pair.code).toMatch(/^\d{6}$/)
    expect(pair.expiresAt).toBe(now + 5 * 60 * 1000)
  })

  it('verify 一次性消费：同一码第二次失败', () => {
    const auth = new PairAuth()
    const { code } = auth.createPair()
    const first = auth.verifyPair(code)
    expect(first).not.toBeNull()
    expect(auth.verifyPair(code)).toBeNull()
  })

  it('过期码不可用', () => {
    let now = 0
    const auth = new PairAuth({ now: () => now, codeTtlMs: 1000 })
    const { code } = auth.createPair()
    now = 1001
    expect(auth.verifyPair(code)).toBeNull()
  })

  it('token 有效期内 isValidToken 为 true，过期后 false', () => {
    let now = 0
    const auth = new PairAuth({ now: () => now, tokenTtlMs: 1000 })
    const { code } = auth.createPair()
    const { token } = auth.verifyPair(code)!
    expect(auth.isValidToken(token)).toBe(true)
    now = 1001
    expect(auth.isValidToken(token)).toBe(false)
  })

  it('未知 code / 未知 token 一律拒绝', () => {
    const auth = new PairAuth()
    expect(auth.verifyPair('000000')).toBeNull()
    expect(auth.isValidToken('nope')).toBe(false)
  })
})
