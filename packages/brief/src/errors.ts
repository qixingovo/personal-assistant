/**
 * brief 领域错误 —— code 与 @pa/contract 对齐（PA_ERROR_CODES.brief.*）。
 * BriefService 的方法以信封（Envelope）返回，不 throw；错误用 fail() 信封表达。
 */
import { PA_ERROR_CODES } from '@pa/contract'
import type { ErrorInfo } from '@pa/contract'

/** brief.* 命名空间下的错误码联合类型。 */
export type BriefErrorCode = (typeof PA_ERROR_CODES.brief)[keyof typeof PA_ERROR_CODES.brief]

export interface BriefErrorShape {
  code: BriefErrorCode
  message: string
  info?: ErrorInfo
}

/** 构造 brief 错误形状（供 fail() 信封使用）。 */
export function briefError(code: BriefErrorCode, message: string, info?: ErrorInfo): BriefErrorShape {
  return info === undefined ? { code, message } : { code, message, info }
}

/** 便捷构造器。 */
export const briefErrors = {
  versionConflict(current: number, expected: number): BriefErrorShape {
    return briefError(
      PA_ERROR_CODES.brief.versionConflict,
      `版本冲突：当前版本 ${current}，期望 ${expected}`,
      { details: { current, expected } },
    )
  },
  preferenceTooLong(length: number, max: number): BriefErrorShape {
    return briefError(
      PA_ERROR_CODES.brief.preferenceTooLong,
      `内容偏好超长：${length} 字符，上限 ${max}`,
      { field: 'contentPreference', details: { length, max } },
    )
  },
  timeConflict(existingId: string, at: string): BriefErrorShape {
    return briefError(
      PA_ERROR_CODES.brief.timeConflict,
      `时间冲突：${existingId} 已占用该触发时刻（${at}）`,
      { details: { existingId, at } },
    )
  },
  scheduleInvalid(reason: string, field?: string): BriefErrorShape {
    return briefError(
      PA_ERROR_CODES.brief.scheduleInvalid,
      `非法调度：${reason}`,
      field === undefined ? undefined : { field },
    )
  },
} as const

/** 断言用 throw 版本：非法输入抛 Error（code = brief.schedule_invalid），供 batch/cards 内部使用。 */
export class BriefValidationError extends Error {
  readonly code: string
  readonly field?: string

  constructor(message: string, field?: string) {
    super(message)
    this.name = 'BriefValidationError'
    this.code = PA_ERROR_CODES.brief.scheduleInvalid
    if (field !== undefined) this.field = field
  }
}

/** 构造断言错误。 */
export function validationError(message: string, field?: string): BriefValidationError {
  return new BriefValidationError(message, field)
}
