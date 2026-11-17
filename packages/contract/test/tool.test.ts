import { describe, expect, it } from 'vitest'
import {
  invocationRequestSchema,
  invocationResultSchema,
  requiresConfirmation,
  riskLevelSchema,
  toolManifestEntrySchema,
} from '../src/tool.js'

describe('toolManifest', () => {
  it('接受最小清单项并补默认值', () => {
    const parsed = toolManifestEntrySchema.safeParse({
      id: 'calendar.list',
      name: '列出日程',
      description: '读取指定时间范围的日程',
      riskLevel: 'low',
    })
    expect(parsed.success).toBe(true)
    if (parsed.success) {
      expect(parsed.data.timeoutMs).toBe(30_000)
      expect(parsed.data.inputSchema).toEqual({})
    }
  })

  it('风险等级只有 4 档', () => {
    for (const level of ['low', 'medium', 'high', 'critical']) {
      expect(riskLevelSchema.safeParse(level).success).toBe(true)
    }
    expect(riskLevelSchema.safeParse('extreme').success).toBe(false)
  })

  it('high/critical 需要确认', () => {
    expect(requiresConfirmation('low')).toBe(false)
    expect(requiresConfirmation('medium')).toBe(false)
    expect(requiresConfirmation('high')).toBe(true)
    expect(requiresConfirmation('critical')).toBe(true)
  })
})

describe('invocation', () => {
  it('请求必带 invocationId 与 capabilityId', () => {
    expect(
      invocationRequestSchema.safeParse({ invocationId: 'i1', capabilityId: 'calendar.list' }).success,
    ).toBe(true)
    expect(invocationRequestSchema.safeParse({ capabilityId: 'calendar.list' }).success).toBe(false)
  })

  it('timeoutMs 必须为正', () => {
    expect(
      invocationRequestSchema.safeParse({ invocationId: 'i1', capabilityId: 'c', timeoutMs: 0 }).success,
    ).toBe(false)
  })

  it('error 状态必须带 errorCode', () => {
    expect(
      invocationResultSchema.safeParse({ invocationId: 'i1', capabilityId: 'c', status: 'error' }).success,
    ).toBe(false)
    expect(
      invocationResultSchema.safeParse({
        invocationId: 'i1',
        capabilityId: 'c',
        status: 'error',
        errorCode: 'tool.timeout',
      }).success,
    ).toBe(true)
  })

  it('ok 状态不应带 errorCode', () => {
    expect(
      invocationResultSchema.safeParse({
        invocationId: 'i1',
        capabilityId: 'c',
        status: 'ok',
        errorCode: 'tool.timeout',
      }).success,
    ).toBe(false)
    expect(
      invocationResultSchema.safeParse({ invocationId: 'i1', capabilityId: 'c', status: 'ok', result: { items: [] } })
        .success,
    ).toBe(true)
  })

  it('aborted 是合法终态', () => {
    expect(
      invocationResultSchema.safeParse({ invocationId: 'i1', capabilityId: 'c', status: 'aborted' }).success,
    ).toBe(true)
  })
})
