/**
 * IANA 时区换算 —— 只用 Intl.DateTimeFormat 拿「某时刻在目标时区的墙钟字段」，
 * 不用系统本地时区（process.env.TZ / Date 本地方法），因此结果与跑测机器无关。
 */

/** 一个时刻在指定时区的墙钟快照。 */
export interface ZonedParts {
  year: number
  month: number
  /** 1..12 */
  day: number
  hour: number
  minute: number
  second: number
  /** 0=周日 … 6=周六 */
  weekday: number
}

const HOUR_MS = 3_600_000
const MINUTE_MS = 60_000
const DAY_MS = 86_400_000

// 构造 formatter 可能抛（未知时区），调用方负责先校验。
const formatterCache = new Map<string, Intl.DateTimeFormat>()

function formatterFor(timeZone: string): Intl.DateTimeFormat {
  const cached = formatterCache.get(timeZone)
  if (cached !== undefined) return cached
  const formatter = new Intl.DateTimeFormat('en-US', {
    timeZone,
    hourCycle: 'h23',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
  })
  formatterCache.set(timeZone, formatter)
  return formatter
}

/** 读某个 Date 在 timeZone 下的墙钟字段。未知时区由 Intl 抛错，外层负责转换。 */
export function zonedParts(at: Date, timeZone: string): ZonedParts {
  const parts = formatterFor(timeZone).formatToParts(at)
  const read = (type: Intl.DateTimeFormatPartTypes): number => {
    const found = parts.find((p) => p.type === type)
    // hourCycle h23 下 hour 不会是 '24'；防御性处理缺字段
    return found === undefined ? 0 : Number(found.value)
  }
  const year = read('year')
  const month = read('month')
  const day = read('day')
  const hour = read('hour')
  const minute = read('minute')
  const second = read('second')
  // 用 UTC 日期做星期计算，避免受系统本地时区影响
  const weekday = new Date(Date.UTC(year, month - 1, day)).getUTCDay()
  return { year, month, day, hour, minute, second, weekday }
}

/**
 * 把「某个自然日 + 墙钟时分」解释成 timeZone 时区的绝对时刻（UTC 毫秒）。
 *
 * 做法：先用 UTC 拼一个候选时刻，再用该时刻的时区偏移校正两次，
 * 这样跨日、跨月、跨年、DST 都能收敛（对无 DST 的 Asia/Shanghai 一次即中）。
 */
export function zonedTimeToEpoch(year: number, month: number, day: number, hour: number, minute: number, timeZone: string): number {
  const naive = Date.UTC(year, month - 1, day, hour, minute, 0, 0)
  let candidate = naive
  for (let i = 0; i < 3; i += 1) {
    const parts = zonedParts(new Date(candidate), timeZone)
    const wallAsUtc = Date.UTC(parts.year, parts.month - 1, parts.day, parts.hour, parts.minute, parts.second, 0)
    // 偏移 = 墙钟（当成 UTC 解读） - 真实时刻；用于把理想墙钟压回真实时刻
    const offset = wallAsUtc - candidate
    const next = naive - offset
    const settled = Math.abs(next - candidate) < 1000
    candidate = next
    if (settled) break
  }
  return candidate
}

/** 自然日 +delta 天（按 UTC 日历推进，不受本地时区影响）。 */
export function addDays(year: number, month: number, day: number, delta: number): { year: number; month: number; day: number } {
  const shifted = new Date(Date.UTC(year, month - 1, day) + delta * DAY_MS)
  return {
    year: shifted.getUTCFullYear(),
    month: shifted.getUTCMonth() + 1,
    day: shifted.getUTCDate(),
  }
}

/** 该墙钟日期（UTC 日历）的星期（0=周日）。 */
export function weekdayOf(year: number, month: number, day: number): number {
  return new Date(Date.UTC(year, month - 1, day)).getUTCDay()
}

export const TIME_CONSTANTS = { HOUR_MS, MINUTE_MS, DAY_MS } as const
