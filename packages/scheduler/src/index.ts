/**
 * 纯函数调度引擎 —— 对齐 Today「调度是数据」。
 * 不依赖系统时钟：now 一律由调用方注入；结果用 UTC ISO string 表达。
 *
 * 时区换算只走 Intl.DateTimeFormat（见 timezone.ts），因此任何机器跑同一输入
 * 都得到同一结果，可固定 now 单测。
 */
import type { BriefSchedule } from '@pa/contract'
import { isValidTimeZone } from '@pa/contract'
import { zonedParts, zonedTimeToEpoch, addDays, weekdayOf } from './timezone.js'
import { scheduleInvalid } from './errors.js'

/** 解析 "HH:mm"，非法（格式/越界）返回 null。 */
function parseTime(time: string): { hour: number; minute: number } | null {
  if (typeof time !== 'string') return null
  const match = /^([01]\d|2[0-3]):([0-5]\d)$/.exec(time)
  if (match === null) return null
  return { hour: Number(match[1]), minute: Number(match[2]) }
}

/**
 * 校验调度配置。合法返回 void；非法 throw code = 'schedule.invalid' 的 ScheduleError
 * （cadence 不合法 / weekly 缺 weekday / time 非法 / 未知时区 / daily 带 weekday）。
 */
export function assertValidSchedule(schedule: BriefSchedule): void {
  if (schedule.cadence !== 'daily' && schedule.cadence !== 'weekly') {
    throw scheduleInvalid('cadence 必须是 daily 或 weekly', 'cadence')
  }
  if (schedule.cadence === 'weekly' && schedule.weekday === undefined) {
    throw scheduleInvalid('weekly 调度必须提供 weekday', 'weekday')
  }
  if (schedule.cadence === 'daily' && schedule.weekday !== undefined) {
    throw scheduleInvalid('daily 调度不接受 weekday', 'weekday')
  }
  if (parseTime(schedule.time) === null) {
    throw scheduleInvalid('time 必须是 HH:mm（00:00–23:59）', 'time')
  }
  if (typeof schedule.timezone !== 'string' || schedule.timezone.length === 0 || !isValidTimeZone(schedule.timezone)) {
    throw scheduleInvalid('未知或不支持的 IANA 时区', 'timezone')
  }
}

/** 校验失败时构造的错误类型。 */
export { ScheduleError, scheduleInvalid, timezoneUnsupported, isScheduleError } from './errors.js'
export type { ScheduleErrorCode } from './errors.js'

/**
 * 下一个触发时刻（严格晚于 now）。
 *
 * 语义：
 * - daily：now 所在自然日（调度时区）的 time 若已过，则看次日；
 * - weekly：只接受与 weekday 匹配的自然日；若匹配日 time 已过，则顺延到下一个匹配日。
 * - 返回 UTC ISO 字符串。
 * - 非法调度 throw ScheduleError（code = PA_ERROR_CODES.schedule.invalid）。
 *
 * 实现只依赖 Intl（时区字段）+ UTC 日历推进，不碰系统本地时区。
 */
export function nextOccurrence(schedule: BriefSchedule, now: Date | string | number): string {
  assertValidSchedule(schedule)

  const at = now instanceof Date ? now : new Date(now)
  if (Number.isNaN(at.getTime())) {
    throw scheduleInvalid('now 不是合法时间', 'now')
  }

  const { hour, minute } = parseTime(schedule.time) as { hour: number; minute: number }
  const wall = zonedParts(at, schedule.timezone)

  // 1) 今天（调度时区自然日）命中且 time 严格晚于 now → 直接返回。
  const isMatchingWeekday = schedule.cadence === 'daily' || wall.weekday === schedule.weekday
  if (isMatchingWeekday) {
    const todayEpoch = zonedTimeToEpoch(wall.year, wall.month, wall.day, hour, minute, schedule.timezone)
    if (todayEpoch > at.getTime()) {
      return new Date(todayEpoch).toISOString()
    }
  }

  // 2) 否则从明天起往后找：daily 每天都是候选；weekly 只找匹配 weekday。
  let cursor = addDays(wall.year, wall.month, wall.day, 1)
  const maxDays = 400 // 按构造必命中，纯防御
  for (let i = 0; i < maxDays; i += 1) {
    if (schedule.cadence === 'weekly' && weekdayOf(cursor.year, cursor.month, cursor.day) !== schedule.weekday) {
      cursor = addDays(cursor.year, cursor.month, cursor.day, 1)
      continue
    }
    const next = zonedTimeToEpoch(cursor.year, cursor.month, cursor.day, hour, minute, schedule.timezone)
    if (next > at.getTime()) {
      return new Date(next).toISOString()
    }
    cursor = addDays(cursor.year, cursor.month, cursor.day, 1)
  }

  // 不可达：daily 一定在 400 天内命中；weekly 的 weekday 也一定出现。
  throw scheduleInvalid('无法计算下一个触发时刻（内部边界）')
}

/**
 * 计算一批「触发时刻」，从 after 之后开始数 count 次。
 * 每次以上一次结果作为新的锚点，保证严格递增。用于排班/列表展示。
 */
export function nextOccurrences(schedule: BriefSchedule, after: Date | string | number, count: number): string[] {
  if (!Number.isInteger(count) || count < 0) {
    throw scheduleInvalid('count 必须是非负整数', 'count')
  }
  const out: string[] = []
  let anchor = after instanceof Date ? after : new Date(after)
  for (let i = 0; i < count; i += 1) {
    const next = new Date(nextOccurrence(schedule, anchor))
    out.push(next.toISOString())
    anchor = next
  }
  return out
}
