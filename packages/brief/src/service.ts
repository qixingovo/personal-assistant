/**
 * BriefService —— 今日卡片流领域服务。
 * 数据全部落 @pa/db（briefs + brief_batches + today_cards）。
 * 所有方法返回信封（Envelope）：成功 ok(...)，失败 fail(PA_ERROR_CODES.brief.*)。
 */
import type { Db } from '@pa/db'
import { fail, ok } from '@pa/contract'
import type { Envelope, BriefItem, BriefSchedule, BriefBatch, Card } from '@pa/contract'
import { BRIEF_PREFERENCE_MAX_LENGTH } from '@pa/contract'
import { assertValidSchedule } from '@pa/scheduler'
import { briefErrors } from './errors.js'
import { migrateBrief, rowToBrief } from './storage.js'
import type { BriefRow } from './storage.js'
import { buildBatch, BRIEF_AGE_LIMIT_DAYS } from './batch.js'
import type { NowProvider } from './batch.js'
import { updateCard, getCard, listCards, insertCard, ensureCardTable } from './cards.js'
import { generateCards } from './generators.js'
import type { CardGenInput } from './generators.js'

/** 时间戳注入点：默认系统时钟；测试必须注入固定 now。 */
export interface BriefServiceOptions {
  now?: NowProvider
  /**
   * 卡片内容来源：每次组装批次时回调，返回真实数据供生成器使用。
   * 不注入时只用手上已有的卡片（保持既有行为：空库 → 空批次）。
   * 之所以用回调而不是让 brief 依赖 memory/agent：保持包依赖单向。
   */
  cardSource?: (naturalDay: string) => Partial<CardGenInput> | Promise<Partial<CardGenInput>>
}

export class BriefService {
  private readonly db: Db
  private readonly now: NowProvider
  private readonly cardSource?: BriefServiceOptions['cardSource']

  constructor(db: Db, options: BriefServiceOptions = {}) {
    this.db = db
    this.now = options.now ?? (() => new Date())
    this.cardSource = options.cardSource
    migrateBrief(db)
    ensureCardTable(db)
  }

  private isoNow(): string {
    return this.now().toISOString()
  }

  /** 由校验抛错（scheduler 的 ScheduleError / 本包 BriefValidationError）转信封。 */
  private scheduleFailure(err: unknown): Envelope<never> {
    const message = err instanceof Error ? err.message : String(err)
    const topField = typeof err === 'object' && err !== null ? (err as { field?: unknown }).field : undefined
    const infoField = typeof err === 'object' && err !== null ? (err as { info?: { field?: unknown } }).info?.field : undefined
    const field = typeof topField === 'string' ? topField : typeof infoField === 'string' ? infoField : undefined
    return fail(
      briefErrors.scheduleInvalid(message, field).code,
      briefErrors.scheduleInvalid(message, field).message,
      { field: field ?? 'schedule' },
    )
  }

  private notFound(id: string, label: string): Envelope<never> {
    return fail('brief.not_found', `${label}不存在：${id}`, { field: 'id' })
  }

  /** 列表。 */
  listBriefs(): Envelope<BriefItem[]> {
    const rows = this.db.prepare('SELECT * FROM briefs ORDER BY id ASC').all<BriefRow>()
    return ok(rows.map(rowToBrief))
  }

  /** 单条。 */
  getBrief(id: string): Envelope<BriefItem> {
    const row = this.db.prepare('SELECT * FROM briefs WHERE id = ?').get<BriefRow>(id)
    if (row === undefined) return this.notFound(id, 'brief')
    return ok(rowToBrief(row))
  }

  /** 新建（内部使用：seed 测试夹具）。 */
  createBrief(input: BriefItem): Envelope<BriefItem> {
    const now = this.isoNow()
    this.db
      .prepare(
        `INSERT INTO briefs (id, template_id, name, enabled, schedule, schedule_display_text, content_preference, version, created_at, updated_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?, ?)`,
      )
      .run(
        input.id,
        input.templateId,
        input.name,
        input.enabled ? 1 : 0,
        JSON.stringify(input.schedule),
        input.scheduleDisplayText,
        input.contentPreference ?? null,
        now,
        now,
      )
    return this.getBrief(input.id)
  }

  /** 开关。 */
  setEnabled(id: string, enabled: boolean): Envelope<BriefItem> {
    const row = this.db.prepare('SELECT * FROM briefs WHERE id = ?').get<BriefRow>(id)
    if (row === undefined) return this.notFound(id, 'brief')
    this.db
      .prepare('UPDATE briefs SET enabled = ?, version = version + 1, updated_at = ? WHERE id = ?')
      .run(enabled ? 1 : 0, this.isoNow(), id)
    return this.getBrief(id)
  }

  /**
   * 更新调度。
   * - expectedVersion 冲突 → brief.version_conflict；
   * - 非法调度 → brief.schedule_invalid（含字段定位）；
   * - 时间冲突 → brief.time_conflict（同一触发时刻已有其他启用的 brief）。
   */
  updateSchedule(id: string, schedule: BriefSchedule, expectedVersion?: number): Envelope<BriefItem> {
    const row = this.db.prepare('SELECT * FROM briefs WHERE id = ?').get<BriefRow>(id)
    if (row === undefined) return this.notFound(id, 'brief')
    if (expectedVersion !== undefined && row.version !== expectedVersion) {
      return fail(
        briefErrors.versionConflict(row.version, expectedVersion).code,
        briefErrors.versionConflict(row.version, expectedVersion).message,
        briefErrors.versionConflict(row.version, expectedVersion).info,
      )
    }

    // 先做语法/字段校验（scheduler 纯函数，抛 ScheduleError）
    try {
      assertValidSchedule(schedule)
    } catch (err) {
      return this.scheduleFailure(err)
    }

    // 时间冲突：同一触发时刻（cadence+weekday+time+timezone）已有其他启用的 brief
    const rows = this.db.prepare('SELECT * FROM briefs WHERE enabled = 1 AND id != ?').all<BriefRow>(id)
    for (const other of rows) {
      const otherSchedule = JSON.parse(other.schedule) as BriefSchedule
      if (sameTrigger(otherSchedule, schedule)) {
        return fail(
          briefErrors.timeConflict(other.id, describeTrigger(schedule)).code,
          briefErrors.timeConflict(other.id, describeTrigger(schedule)).message,
          briefErrors.timeConflict(other.id, describeTrigger(schedule)).info,
        )
      }
    }

    this.db
      .prepare('UPDATE briefs SET schedule = ?, version = version + 1, updated_at = ? WHERE id = ?')
      .run(JSON.stringify(schedule), this.isoNow(), id)
    return this.getBrief(id)
  }

  /**
   * 更新内容偏好。
   * - 超长 → brief.preference_too_long；
   * - 非字符串 → brief.schedule_invalid。
   */
  updatePreference(id: string, contentPreference: string): Envelope<BriefItem> {
    const row = this.db.prepare('SELECT * FROM briefs WHERE id = ?').get<BriefRow>(id)
    if (row === undefined) return this.notFound(id, 'brief')
    if (contentPreference.length > BRIEF_PREFERENCE_MAX_LENGTH) {
      return fail(
        briefErrors.preferenceTooLong(contentPreference.length, BRIEF_PREFERENCE_MAX_LENGTH).code,
        briefErrors.preferenceTooLong(contentPreference.length, BRIEF_PREFERENCE_MAX_LENGTH).message,
        briefErrors.preferenceTooLong(contentPreference.length, BRIEF_PREFERENCE_MAX_LENGTH).info,
      )
    }
    this.db
      .prepare('UPDATE briefs SET content_preference = ?, version = version + 1, updated_at = ? WHERE id = ?')
      .run(contentPreference, this.isoNow(), id)
    return this.getBrief(id)
  }

  /**
   * 组装一个批次（今日卡片流）。
   *
   * 卡片来源两级：
   *  1) 若注入了 cardSource，则先按真实数据生成卡片（同一天幂等 id，已存在则复用已有卡片，
   *     保证不会每次轮询都新增重复卡）；生成结果落库后再统一读库。
   *  2) 最终一律用库里的全部卡片（dataRevision 升序）。
   *
   * reachedAgeLimit 由 ageLimitDays 判断：批次与「今天」的间隔超过回溯上限 → true。
   */
  async buildBatchForDay(naturalDay: string, prevRevision?: number): Promise<Envelope<BriefBatch>> {
    try {
      await this.materializeCards(naturalDay)
      const batch = buildBatch({
        naturalDay,
        cards: listCards(this.db),
        prevRevision,
        reachedAgeLimit: this.isReachedAgeLimit(naturalDay),
        now: this.now,
      })
      this.db
        .prepare(
          `INSERT INTO brief_batches (batch_id, natural_day, cards_json, reached_age_limit, created_at)
           VALUES (?, ?, ?, ?, ?)`,
        )
        .run(batch.batchId, batch.naturalDay, JSON.stringify(batch.cards), batch.reachedAgeLimit ? 1 : 0, batch.createdAt)
      return ok(batch)
    } catch (err) {
      return this.scheduleFailure(err)
    }
  }

  /**
   * 按真实数据生成并落库卡片。
   * 已存在的同 id 卡片跳过（不覆盖）——卡片可由用户 editCard 改过，重新生成不该抹掉。
   */
  private async materializeCards(naturalDay: string): Promise<void> {
    if (this.cardSource === undefined) return
    const partial = await this.cardSource(naturalDay)
    const cards = generateCards({ naturalDay, ...partial })
    for (const card of cards) {
      if (getCard(this.db, card.id) !== undefined) continue
      insertCard(this.db, card)
    }
  }

  /** naturalDay 距今是否超过回溯上限（用注入时钟，避免系统时间依赖）。 */
  isReachedAgeLimit(naturalDay: string): boolean {
    return this.daysSince(naturalDay) > BRIEF_AGE_LIMIT_DAYS
  }

  /** naturalDay 距注入时钟「今天」的天数（未来日期为负，不触发上限）。 */
  private daysSince(naturalDay: string): number {
    const today = this.now()
    const target = new Date(`${naturalDay}T00:00:00Z`)
    return Math.floor((today.getTime() - target.getTime()) / 86_400_000)
  }

  /** 取已存批次。 */
  getBatch(batchId: string): Envelope<BriefBatch> {
    const row = this.db.prepare('SELECT * FROM brief_batches WHERE batch_id = ?').get<{
      batch_id: string
      natural_day: string
      cards_json: string
      reached_age_limit: number
      created_at: string
    }>(batchId)
    if (row === undefined) {
      return fail('brief.not_found', `批次不存在：${batchId}`, { field: 'batchId' })
    }
    return ok({
      batchId: row.batch_id,
      naturalDay: row.natural_day,
      cards: JSON.parse(row.cards_json) as Card[],
      reachedAgeLimit: row.reached_age_limit === 1,
      createdAt: row.created_at,
    })
  }

  /** 更新卡片数据（dataRevision+1，事务原子）。 */
  updateCard(cardId: string, data: Record<string, unknown>): Envelope<Card> {
    try {
      return ok(updateCard(this.db, cardId, data))
    } catch (err) {
      // 卡片不存在 → card.not_found；其余校验错误 → brief.schedule_invalid
      const message = err instanceof Error ? err.message : String(err)
      if (typeof err === 'object' && err !== null && 'field' in err && (err as { field?: unknown }).field === 'cardId') {
        return fail('card.not_found', message, { field: 'cardId' })
      }
      return this.scheduleFailure(err)
    }
  }

  getCard(cardId: string): Envelope<Card> {
    const card = getCard(this.db, cardId)
    return card === undefined ? fail('card.not_found', `卡片不存在：${cardId}`, { field: 'cardId' }) : ok(card)
  }

  listCards(): Envelope<Card[]> {
    return ok(listCards(this.db))
  }

  insertCard(card: Card): Envelope<Card> {
    try {
      insertCard(this.db, card)
      return ok(card)
    } catch (err) {
      return this.scheduleFailure(err)
    }
  }

  /**
   * 已存批次列表（按 created_at 降序）。
   * 供 today-pages 批量游标使用：客户端按 batchId 往回翻页。
   */
  listBatches(): Envelope<BriefBatch[]> {
    const rows = this.db
      .prepare('SELECT * FROM brief_batches ORDER BY created_at DESC, batch_id DESC')
      .all<{
        batch_id: string
        natural_day: string
        cards_json: string
        reached_age_limit: number
        created_at: string
      }>()
    return ok(
      rows.map((row) => ({
        batchId: row.batch_id,
        naturalDay: row.natural_day,
        cards: JSON.parse(row.cards_json) as Card[],
        reachedAgeLimit: row.reached_age_limit === 1,
        createdAt: row.created_at,
      })),
    )
  }
}

/** 两个调度是否命中同一触发时刻（用于时间冲突判定）。 */
export function sameTrigger(a: BriefSchedule, b: BriefSchedule): boolean {
  if (a.cadence !== b.cadence || a.time !== b.time || a.timezone !== b.timezone) return false
  if (a.cadence === 'weekly' && b.cadence === 'weekly') {
    return a.weekday === b.weekday
  }
  return true
}

/** 触发时刻的人类可读描述（冲突提示用）。 */
export function describeTrigger(s: BriefSchedule): string {
  if (s.cadence === 'weekly') {
    return `每周 ${s.weekday} ${s.time}（${s.timezone}）`
  }
  return `每天 ${s.time}（${s.timezone}）`
}
