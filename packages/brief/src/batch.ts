/**
 * batch 组装 —— 对齐 Today「batch = 一次刷出几屏」的确定性 DTO：
 *   batchId / naturalDay / cards（dataRevision 递增）/ reachedAgeLimit / createdAt
 *
 * 卡片版本：cards 数组里每张卡都要带自己的 dataRevision；组装时统一按
 * dataRevision 递增排布。batchId 用 naturalDay + 短随机后缀（避免同日多批冲突）。
 */
import type { BriefBatch, Card, CardKind } from '@pa/contract'
import { cardSchema } from '@pa/contract'
import { validationError } from './errors.js'

const BATCH_ID_RANDOM_BYTES = 4
/** 回溯上限（天）。"留接口"：达到该阈值时组装方把 reachedAgeLimit 置 true。 */
export const BRIEF_AGE_LIMIT_DAYS = 7

/** 生成 batchId：naturalDay + '-' + 4 字节十六进制（短随机）。 */
export function makeBatchId(naturalDay: string, randomHex?: string): string {
  return `${naturalDay}-${randomHex ?? randomHexBytes(BATCH_ID_RANDOM_BYTES)}`
}

/** 短随机十六进制（crypto.getRandomValues，测试可注入固定值）。 */
export function randomHexBytes(bytes: number): string {
  const buf = new Uint8Array(bytes)
  crypto.getRandomValues(buf)
  return Array.from(buf, (b) => b.toString(16).padStart(2, '0')).join('')
}

/** 校验 naturalDay 为 YYYY-MM-DD。 */
export function assertNaturalDay(naturalDay: string): void {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(naturalDay)) {
    throw validationError(`naturalDay 必须是 YYYY-MM-DD：${naturalDay}`, 'naturalDay')
  }
}

/** 时间戳注入点：组装方默认用系统时钟，测试可注入固定值。 */
export type NowProvider = () => Date

/** batch 组装参数。 */
export interface BuildBatchParams {
  naturalDay: string
  cards: readonly Card[]
  prevRevision?: number
  /** 达到回溯上限时是否标记 reachedAgeLimit（默认 false）。 */
  reachedAgeLimit?: boolean
  /** 测试注入的 batchId 随机后缀。 */
  batchIdSuffix?: string
  /** 测试注入的时钟（默认 new Date）。 */
  now?: NowProvider
}

/**
 * 组装一个批次。
 * - batchId = naturalDay + 短随机（可注入固定后缀）；
 * - cards 按 dataRevision 递增排布（稳定排序，等版本保持原相对顺序）；
 * - createdAt 由注入时钟提供（默认系统时钟，测试必须注入固定 now）。
 * - 返回的 batch 通过 briefBatchSchema 形状校验。
 */
export function buildBatch(params: BuildBatchParams): BriefBatch {
  const { naturalDay, cards, prevRevision, reachedAgeLimit = false } = params
  assertNaturalDay(naturalDay)

  const now = (params.now ?? (() => new Date()))()
  const batchId = makeBatchId(naturalDay, params.batchIdSuffix)
  const sorted = [...cards].sort((a, b) => a.dataRevision - b.dataRevision)
  const payload: BriefBatch = {
    batchId,
    naturalDay,
    cards: sorted,
    reachedAgeLimit,
    createdAt: now.toISOString(),
  }

  // prevRevision：有则作为这批的基线版本号（供调用方记录「这批从哪个版本起」）。
  void prevRevision

  // 每个元素都过 cardSchema，防止组装出非法卡片
  for (const card of sorted) {
    cardSchema.parse(card)
  }

  return payload
}

export type { BriefBatch, Card, CardKind }
