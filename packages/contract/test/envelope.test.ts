import { describe, expect, it } from 'vitest'
import { chatMessageSchema } from '../src/chat.js'
import { envelopeSchema, fail, isOk, ok } from '../src/envelope.js'
import { allErrorCodes, PA_ERROR_CODES } from '../src/error-codes.js'

const messageEnvelope = envelopeSchema(chatMessageSchema)

describe('envelope', () => {
  it('成功信封通过校验', () => {
    const env = ok({ hello: 1 })
    expect(env.success).toBe(true)
    expect(env.code).toBe('ok')
    expect(isOk(env)).toBe(true)
  })

  it('失败信封带 info 可解析', () => {
    const env = fail('brief.time_conflict', '时间冲突', { field: 'schedule', retryable: false })
    expect(env.success).toBe(false)
    expect(env.info?.field).toBe('schedule')
  })

  it('data 为合法载荷时解析成功', () => {
    const parsed = messageEnvelope.safeParse({
      success: true,
      code: 'ok',
      message: '',
      data: {
        id: 'm1',
        role: 'user',
        parts: [{ type: 'text', text: 'hi' }],
        createdAt: '2026-11-16T00:00:00.000Z',
      },
    })
    expect(parsed.success).toBe(true)
  })

  it('data 非法时被 schema 拒绝', () => {
    const parsed = messageEnvelope.safeParse({ success: true, code: 'ok', message: '', data: { id: 'm1' } })
    expect(parsed.success).toBe(false)
  })

  it('拒绝多余字段（strict）', () => {
    const parsed = messageEnvelope.safeParse({ success: true, code: 'ok', message: '', extra: 1 })
    expect(parsed.success).toBe(false)
  })

  it('data 允许 null（成功但无载荷）', () => {
    const parsed = messageEnvelope.safeParse({ success: true, code: 'ok', message: '', data: null })
    expect(parsed.success).toBe(true)
  })
})

describe('error codes', () => {
  it('领域错误码符合 domain.action_reason 命名', () => {
    for (const code of allErrorCodes()) {
      expect(code).toMatch(/^[a-z]+(\.[a-z_]+)+$/)
    }
  })

  it('错误码全局唯一', () => {
    const codes = allErrorCodes()
    expect(new Set(codes).size).toBe(codes.length)
  })

  it('brief 错误码对齐 Today 实测值', () => {
    expect(PA_ERROR_CODES.brief.versionConflict).toBe('brief.version_conflict')
    expect(PA_ERROR_CODES.brief.preferenceTooLong).toBe('brief.preference_too_long')
    expect(PA_ERROR_CODES.brief.timeConflict).toBe('brief.time_conflict')
    expect(PA_ERROR_CODES.brief.scheduleInvalid).toBe('brief.schedule_invalid')
  })

  it('memory 错误码覆盖 Today 实测集合', () => {
    const values = Object.values(PA_ERROR_CODES.memory)
    expect(values).toContain('memory.edit_not_allowed')
    expect(values).toContain('memory.edit_revision_conflict')
    expect(values).toContain('memory.edit_snapshot_expired')
    expect(values).toContain('memory.edit_format_unsupported')
  })
})
