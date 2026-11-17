/**
 * 纯函数调度引擎测试 —— 所有用例注入固定 now，不依赖真实系统时间/时区。
 */
import { describe, expect, it } from 'vitest'
import type { BriefSchedule } from '@pa/contract'
import { PA_ERROR_CODES } from '@pa/contract'
import { nextOccurrence, nextOccurrences, ScheduleError, scheduleInvalid } from '../src/index.js'

const dailyShanghai = (time: string): BriefSchedule => ({
  cadence: 'daily',
  time,
  timezone: 'Asia/Shanghai',
})

const weeklyShanghai = (weekday: number, time: string): BriefSchedule => ({
  cadence: 'weekly',
  weekday,
  time,
  timezone: 'Asia/Shanghai',
})

/** 断言调用抛 schedule.invalid，且（可选）定位到指定字段。 */
function expectScheduleInvalid(fn: () => unknown, field?: string): void {
  let caught: unknown = null
  try {
    fn()
  } catch (error) {
    caught = error
  }
  expect(caught).toBeInstanceOf(ScheduleError)
  const err = caught as ScheduleError
  expect(err.code).toBe(PA_ERROR_CODES.schedule.invalid)
  if (field !== undefined) {
    expect(err.info?.field).toBe(field)
  }
}

describe('nextOccurrence · daily', () => {
  it('now 恰好在触发时刻 → 推到次日（严格晚于 now）', () => {
    const now = new Date('2026-11-16T00:00:00.000Z') // 上海 08:00
    expect(nextOccurrence(dailyShanghai('08:00'), now)).toBe('2026-11-17T00:00:00.000Z')
  })

  it('now 在触发前 1 秒 → 当天触发', () => {
    const now = new Date('2026-11-15T23:59:59.000Z')
    expect(nextOccurrence(dailyShanghai('08:00'), now)).toBe('2026-11-16T00:00:00.000Z')
  })

  it('now 已过当天触发点 → 次日触发', () => {
    const now = new Date('2026-11-16T02:00:00.000Z') // 上海 10:00，已过 08:00
    expect(nextOccurrence(dailyShanghai('08:00'), now)).toBe('2026-11-17T00:00:00.000Z')
  })

  it('接受 string / number 形式的 now', () => {
    const iso = '2026-11-16T00:00:00.000Z'
    const expected = '2026-11-17T00:00:00.000Z'
    expect(nextOccurrence(dailyShanghai('08:00'), iso)).toBe(expected)
    expect(nextOccurrence(dailyShanghai('08:00'), Date.parse(iso))).toBe(expected)
  })

  it('非法 now → schedule.invalid', () => {
    expectScheduleInvalid(() => nextOccurrence(dailyShanghai('08:00'), new Date('nope')), 'now')
  })
})

describe('nextOccurrence · 时区边界（Asia/Shanghai = UTC+8）', () => {
  it('00:30 上海 = UTC 前一日的 16:30', () => {
    // 上海 11-16 00:30 = UTC 11-15 16:30
    const before = new Date('2026-11-15T16:29:59.000Z')
    expect(nextOccurrence(dailyShanghai('00:30'), before)).toBe('2026-11-15T16:30:00.000Z')
  })

  it('00:30 上海：now 恰好命中 → 次日', () => {
    const now = new Date('2026-11-15T16:30:00.000Z')
    expect(nextOccurrence(dailyShanghai('00:30'), now)).toBe('2026-11-16T16:30:00.000Z')
  })

  it('00:30 上海：跨日推进仍对得上 UTC', () => {
    const now = new Date('2026-11-16T17:00:00.000Z') // 上海已是 11-17 01:00
    expect(nextOccurrence(dailyShanghai('00:30'), now)).toBe('2026-11-17T16:30:00.000Z')
  })

  it('纽约（EST，UTC-5）：00:30 当地 = UTC 05:30', () => {
    const schedule: BriefSchedule = { cadence: 'daily', time: '00:30', timezone: 'America/New_York' }
    const before = new Date('2026-11-16T05:29:59.000Z')
    expect(nextOccurrence(schedule, before)).toBe('2026-11-16T05:30:00.000Z')
  })

  it('DST 转换日（2026-03-08 纽约春令时）：不存在的 02:30 按 gap 后推', () => {
    const schedule: BriefSchedule = { cadence: 'daily', time: '02:30', timezone: 'America/New_York' }
    // 03-07 02:30 EST = 07:30Z，恰好命中 → 次日 03-08 的 02:30 是跳变缺口（不存在），
    // 确定性后推到 03:30 EDT = 07:30Z（与 moment/Temporal「compatible」约定一致）。
    const now = new Date('2026-03-07T07:30:00.000Z')
    expect(nextOccurrence(schedule, now)).toBe('2026-03-08T07:30:00.000Z')
  })
})

describe('nextOccurrence · weekly', () => {
  const monday9 = weeklyShanghai(1, '09:00') // 周一 09:00 上海 = 01:00 UTC

  it('now 在匹配日触发前 → 当天', () => {
    const now = new Date('2026-11-16T00:00:00.000Z') // 2026-11-16 是周一
    expect(nextOccurrence(monday9, now)).toBe('2026-11-16T01:00:00.000Z')
  })

  it('now 恰好命中 → 下一周', () => {
    const now = new Date('2026-11-16T01:00:00.000Z')
    expect(nextOccurrence(monday9, now)).toBe('2026-11-23T01:00:00.000Z')
  })

  it('now 在非匹配日 → 下个匹配日', () => {
    const now = new Date('2026-11-15T00:00:00.000Z') // 周日
    expect(nextOccurrence(monday9, now)).toBe('2026-11-16T01:00:00.000Z')
  })

  it('周日调度跨周', () => {
    const sunday9 = weeklyShanghai(0, '09:00')
    const now = new Date('2026-11-15T01:00:00.000Z') // 周日恰好命中
    expect(nextOccurrence(sunday9, now)).toBe('2026-11-22T01:00:00.000Z')
  })

  it('跨年推进', () => {
    const sunday9 = weeklyShanghai(0, '09:00')
    const now = new Date('2026-12-31T02:00:00.000Z') // 周四
    expect(nextOccurrence(sunday9, now)).toBe('2027-01-03T01:00:00.000Z')
  })

  it('今天是非匹配日但 time 已过 → 仍顺延到匹配日', () => {
    // 周一 09:00 上海；周六 10:00（time 已过、weekday 不匹配）→ 下周一
    const now = new Date('2026-11-14T02:00:00.000Z') // 2026-11-14 周六，上海 10:00
    expect(nextOccurrence(monday9, now)).toBe('2026-11-16T01:00:00.000Z')
  })
})

describe('nextOccurrence · 非法调度', () => {
  it('cadence 不合法 → schedule.invalid', () => {
    expectScheduleInvalid(() =>
      nextOccurrence({ cadence: 'hourly', time: '08:00', timezone: 'Asia/Shanghai' } as BriefSchedule, new Date()),
      'cadence',
    )
  })

  it('weekly 缺 weekday → schedule.invalid（定位 weekday）', () => {
    expectScheduleInvalid(
      () => nextOccurrence({ cadence: 'weekly', time: '09:00', timezone: 'Asia/Shanghai' } as BriefSchedule, new Date()),
      'weekday',
    )
  })

  it('未知时区 → schedule.invalid（定位 timezone）', () => {
    expectScheduleInvalid(
      () => nextOccurrence({ cadence: 'daily', time: '08:00', timezone: 'Mars/Olympus' } as BriefSchedule, new Date()),
      'timezone',
    )
  })

  it('非法 time 格式 → schedule.invalid（定位 time）', () => {
    expectScheduleInvalid(
      () => nextOccurrence({ cadence: 'daily', time: '25:00', timezone: 'Asia/Shanghai' } as BriefSchedule, new Date()),
      'time',
    )
  })

  it('daily 带 weekday → schedule.invalid', () => {
    expectScheduleInvalid(
      () => nextOccurrence({ cadence: 'daily', weekday: 1, time: '08:00', timezone: 'Asia/Shanghai' } as BriefSchedule, new Date()),
      'weekday',
    )
  })
})

describe('nextOccurrences · 批量', () => {
  it('按锚点严格递增地数 count 次', () => {
    const after = new Date('2026-11-16T00:00:00.000Z')
    const got = nextOccurrences(dailyShanghai('08:00'), after, 3)
    expect(got).toEqual([
      '2026-11-17T00:00:00.000Z',
      '2026-11-18T00:00:00.000Z',
      '2026-11-19T00:00:00.000Z',
    ])
    for (let i = 1; i < got.length; i += 1) {
      expect(Date.parse(got[i] as string)).toBeGreaterThan(Date.parse(got[i - 1] as string))
    }
  })

  it('count 非负整数校验', () => {
    expectScheduleInvalid(() => nextOccurrences(dailyShanghai('08:00'), new Date(), -1), 'count')
  })

  it('count = 0 返回空数组', () => {
    expect(nextOccurrences(dailyShanghai('08:00'), new Date(), 0)).toEqual([])
  })
})

describe('scheduleInvalid 工具', () => {
  it('构造带 field 的 ScheduleError，可序列化', () => {
    const err = scheduleInvalid('time 非法', 'time')
    expect(err.code).toBe(PA_ERROR_CODES.schedule.invalid)
    expect(err.toJSON()).toEqual({ code: PA_ERROR_CODES.schedule.invalid, message: 'time 非法', info: { field: 'time' } })
  })
})
