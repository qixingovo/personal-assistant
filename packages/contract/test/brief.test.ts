import { describe, expect, it } from 'vitest'
import {
  briefCapabilitiesSchema,
  briefItemSchema,
  briefScheduleSchema,
  cardSchema,
  isValidTimeZone,
  updateBriefPreferenceRequestSchema,
  BRIEF_PREFERENCE_MAX_LENGTH,
} from '../src/brief.js'

const shanghaiDaily = { cadence: 'daily', time: '08:00', timezone: 'Asia/Shanghai' } as const

describe('briefSchedule', () => {
  it('接受 valid daily 调度', () => {
    expect(briefScheduleSchema.safeParse(shanghaiDaily).success).toBe(true)
  })

  it('weekly 必须有 weekday', () => {
    const r = briefScheduleSchema.safeParse({ cadence: 'weekly', time: '09:30', timezone: 'Asia/Shanghai' })
    expect(r.success).toBe(false)
  })

  it('daily 不接受 weekday', () => {
    const r = briefScheduleSchema.safeParse({ ...shanghaiDaily, weekday: 1 })
    expect(r.success).toBe(false)
  })

  it('weekly 接受 0..6', () => {
    for (const weekday of [0, 3, 6]) {
      const r = briefScheduleSchema.safeParse({ cadence: 'weekly', weekday, time: '09:30', timezone: 'Asia/Shanghai' })
      expect(r.success).toBe(true)
    }
    expect(briefScheduleSchema.safeParse({ cadence: 'weekly', weekday: 7, time: '09:30', timezone: 'Asia/Shanghai' }).success).toBe(false)
  })

  it('拒绝非法时间格式', () => {
    for (const time of ['8:00', '24:00', '08:60', '0800']) {
      expect(briefScheduleSchema.safeParse({ ...shanghaiDaily, time }).success).toBe(false)
    }
  })

  it('拒绝未知时区', () => {
    expect(briefScheduleSchema.safeParse({ ...shanghaiDaily, timezone: 'Mars/Olympus' }).success).toBe(false)
    expect(isValidTimeZone('Asia/Shanghai')).toBe(true)
    expect(isValidTimeZone('UTC')).toBe(true)
  })
})

describe('briefItem', () => {
  it('接受完整 brief 项', () => {
    const item = {
      id: 'b1',
      templateId: 'morning_brief',
      name: '晨间简报',
      enabled: true,
      schedule: shanghaiDaily,
      scheduleDisplayText: '每天 08:00',
      capabilities: { toggle: true, schedule: true, contentPreference: true },
    }
    expect(briefItemSchema.safeParse(item).success).toBe(true)
  })

  it('capabilities 三字段必填', () => {
    const r = briefCapabilitiesSchema.safeParse({ toggle: true, schedule: true })
    expect(r.success).toBe(false)
  })
})

describe('card stream', () => {
  it('卡片 dataRevision 非负、schemaVersion 为正', () => {
    const asCard = (over: Record<string, unknown>) => ({
      id: 'c1',
      kind: 'today_page_card',
      title: '今天的安排',
      dataRevision: 0,
      schemaVersion: 1,
      data: {},
      ...over,
    })
    expect(cardSchema.safeParse(asCard({})).success).toBe(true)
    expect(cardSchema.safeParse(asCard({ dataRevision: -1 })).success).toBe(false)
    expect(cardSchema.safeParse(asCard({ schemaVersion: 0 })).success).toBe(false)
    expect(cardSchema.safeParse(asCard({ kind: 'unknown_card' })).success).toBe(false)
  })
})

describe('preference 限制', () => {
  it('超过上限被拒（对应 brief.preference_too_long）', () => {
    const tooLong = 'x'.repeat(BRIEF_PREFERENCE_MAX_LENGTH + 1)
    expect(updateBriefPreferenceRequestSchema.safeParse({ contentPreference: tooLong }).success).toBe(false)
    expect(updateBriefPreferenceRequestSchema.safeParse({ contentPreference: '简短偏好' }).success).toBe(true)
  })
})
