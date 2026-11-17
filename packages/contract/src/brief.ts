/**
 * 今日卡片流 / Brief 契约 —— 对齐 Today 的以下确定性 DTO：
 *   ai.today.cloud.brief.BriefItemDto / BriefScheduleDto / BriefCapabilitiesDto
 *   today-pages/v2 卡片流（batchId + client_card|widget|navigation_card + dataRevision）
 */
import { z } from 'zod'

/** 调度节奏（Today 实际取值 daily/weekly）。 */
export const SCHEDULE_CADENCES = ['daily', 'weekly'] as const
export const scheduleCadenceSchema = z.enum(SCHEDULE_CADENCES)
export type ScheduleCadence = z.infer<typeof scheduleCadenceSchema>

const HHMM = /^([01]\d|2[0-3]):[0-5]\d$/

/** 校验 IANA 时区名是否被运行时支持。 */
export function isValidTimeZone(tz: string): boolean {
  try {
    new Intl.DateTimeFormat('en-US', { timeZone: tz })
    return true
  } catch {
    return false
  }
}

/**
 * 调度配置 —— 纯数据，可序列化、可单测（scheduler 包消费）。
 * weekday: 0=周日 … 6=周六（与 JS Date.getDay 一致），仅 weekly 必填。
 */
export const briefScheduleSchema = z
  .object({
    cadence: scheduleCadenceSchema,
    weekday: z.number().int().min(0).max(6).optional(),
    time: z.string().regex(HHMM, 'time 必须是 HH:mm'),
    timezone: z.string().min(1).refine(isValidTimeZone, '未知的 IANA 时区'),
  })
  .strict()
  .superRefine((value, ctx) => {
    if (value.cadence === 'weekly' && value.weekday === undefined) {
      ctx.addIssue({
        code: z.ZodIssueCode.custom,
        path: ['weekday'],
        message: 'weekly 调度必须给 weekday',
      })
    }
    if (value.cadence === 'daily' && value.weekday !== undefined) {
      ctx.addIssue({
        code: z.ZodIssueCode.custom,
        path: ['weekday'],
        message: 'daily 调度不接受 weekday',
      })
    }
  })

export type BriefSchedule = z.infer<typeof briefScheduleSchema>

/** 单条 brief 的能力声明 —— 前端据此渲染配置入口，服务端据此校验。 */
export const briefCapabilitiesSchema = z
  .object({
    toggle: z.boolean(),
    schedule: z.boolean(),
    contentPreference: z.boolean(),
  })
  .strict()

export type BriefCapabilities = z.infer<typeof briefCapabilitiesSchema>

/** brief 目录项（Today BriefItemDto 同名映射）。 */
export const briefItemSchema = z
  .object({
    id: z.string().min(1),
    templateId: z.string().min(1),
    name: z.string().min(1),
    enabled: z.boolean(),
    schedule: briefScheduleSchema,
    scheduleDisplayText: z.string(),
    capabilities: briefCapabilitiesSchema,
    headerImageUrl: z.string().url().optional(),
    contentPreference: z.string().max(2000).optional(),
  })
  .strict()

export type BriefItem = z.infer<typeof briefItemSchema>

/** 内容偏好长度上限（Today 有 preference_too_long 错误码）。 */
export const BRIEF_PREFERENCE_MAX_LENGTH = 2000

/** 卡片种类（Today 的三类卡片）。 */
export const CARD_KINDS = ['today_page_card', 'client_card', 'navigation_card', 'widget'] as const
export const cardKindSchema = z.enum(CARD_KINDS)
export type CardKind = z.infer<typeof cardKindSchema>

/**
 * 一张卡片。
 * dataRevision 用于前端增量刷新；schemaVersion 用于卡片结构演进。
 */
export const cardSchema = z
  .object({
    id: z.string().min(1),
    kind: cardKindSchema,
    widgetId: z.string().optional(),
    title: z.string(),
    dataRevision: z.number().int().nonnegative(),
    schemaVersion: z.number().int().positive(),
    /** 结构化内容（由各 widget 自行定义 schema）。 */
    data: z.record(z.string(), z.unknown()).default({}),
  })
  .strict()

export type Card = z.infer<typeof cardSchema>

/** 一个卡片批次（Today 的 batch = 一次「刷出几屏」）。 */
export const briefBatchSchema = z
  .object({
    batchId: z.string().min(1),
    /** 自然日 YYYY-MM-DD（展示用，不做跨时区换算）。 */
    naturalDay: z.string().regex(/^\d{4}-\d{2}-\d{2}$/),
    cards: z.array(cardSchema),
    /** 是否已触达回溯上限。 */
    reachedAgeLimit: z.boolean().default(false),
    createdAt: z.string().datetime(),
  })
  .strict()

export type BriefBatch = z.infer<typeof briefBatchSchema>

/** 更新 brief 的调度请求。 */
export const updateBriefScheduleRequestSchema = z
  .object({
    schedule: briefScheduleSchema,
    expectedVersion: z.number().int().nonnegative().optional(),
  })
  .strict()

/** 更新 brief 内容偏好请求。 */
export const updateBriefPreferenceRequestSchema = z
  .object({
    contentPreference: z.string().max(BRIEF_PREFERENCE_MAX_LENGTH, '内容偏好超长'),
  })
  .strict()
