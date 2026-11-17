/**
 * 调度错误 —— 与 @pa/contract 的错误码对齐（code 用 PA_ERROR_CODES.schedule.*）。
 * 调度引擎是纯函数库，不外抛裸 Error：调用方据此映射信封。
 */
import { PA_ERROR_CODES } from '@pa/contract'
import type { ErrorInfo } from '@pa/contract'

/** schedule.* 命名空间下的错误码联合类型。 */
export type ScheduleErrorCode = (typeof PA_ERROR_CODES.schedule)[keyof typeof PA_ERROR_CODES.schedule]

/**
 * 调度领域错误。
 * 继承 Error 以便 throw/捕获，同时是可直接序列化进信封的普通对象（code/message/info）。
 */
export class ScheduleError extends Error {
  readonly code: ScheduleErrorCode
  readonly info?: ErrorInfo

  constructor(code: ScheduleErrorCode, message: string, info?: ErrorInfo) {
    super(message)
    this.name = 'ScheduleError'
    this.code = code
    if (info !== undefined) this.info = info
  }

  /** 转成信封可直接消费的普通对象。 */
  toJSON(): { code: ScheduleErrorCode; message: string; info?: ErrorInfo } {
    return this.info === undefined
      ? { code: this.code, message: this.message }
      : { code: this.code, message: this.message, info: this.info }
  }
}

/** 构造 `schedule.invalid`。field 指出非法字段，便于前端定位。 */
export function scheduleInvalid(message: string, field?: string): ScheduleError {
  return new ScheduleError(
    PA_ERROR_CODES.schedule.invalid,
    message,
    field === undefined ? undefined : { field },
  )
}

/** 构造 `schedule.timezone_unsupported`。 */
export function timezoneUnsupported(timezone: string): ScheduleError {
  return new ScheduleError(
    PA_ERROR_CODES.schedule.timezoneUnsupported,
    `不支持的 IANA 时区：${timezone}`,
    { field: 'timezone', details: { timezone } },
  )
}

/** 判断任意值是否是调度错误（不依赖 instanceof，跨包边界更稳）。 */
export function isScheduleError(value: unknown): value is ScheduleError {
  if (value instanceof ScheduleError) return true
  if (typeof value !== 'object' || value === null) return false
  const code = (value as { code?: unknown }).code
  return code === PA_ERROR_CODES.schedule.invalid || code === PA_ERROR_CODES.schedule.timezoneUnsupported
}
