/**
 * 卡片版本 —— updateCard 使 dataRevision+1，用 db 存储保证原子（事务内读改写）。
 * 独立于 BriefService：任何持有卡片表访问权的调用方（batch 组装 / 前端编辑）都能更新。
 */
import type { Db, Row, SqlValue } from '@pa/db'
import type { Card } from '@pa/contract'
import { cardSchema } from '@pa/contract'
import { validationError } from './errors.js'

const CARD_TABLE = 'today_cards'

/** 卡片存储行。 */
export interface CardRow {
  id: string
  kind: string
  widget_id: string | null
  title: string
  data_revision: number
  schema_version: number
  data_json: string
}

/** 行 → Card。 */
export function rowToCard(row: CardRow): Card {
  return {
    id: row.id,
    kind: row.kind as Card['kind'],
    ...(row.widget_id === null ? {} : { widgetId: row.widget_id }),
    title: row.title,
    dataRevision: row.data_revision,
    schemaVersion: row.schema_version,
    data: JSON.parse(row.data_json) as Record<string, unknown>,
  }
}

/** Card → 行（供插入用）。 */
export function cardToRow(card: Card): Omit<CardRow, 'data_revision'> & { data_revision: number } {
  return {
    id: card.id,
    kind: card.kind,
    widget_id: card.widgetId ?? null,
    title: card.title,
    data_revision: card.dataRevision,
    schema_version: card.schemaVersion,
    data_json: JSON.stringify(card.data),
  }
}

/** 建卡片表（幂等）。 */
export function ensureCardTable(db: Db): void {
  db.exec(`
    CREATE TABLE IF NOT EXISTS ${CARD_TABLE} (
      id TEXT PRIMARY KEY,
      kind TEXT NOT NULL,
      widget_id TEXT,
      title TEXT NOT NULL,
      data_revision INTEGER NOT NULL DEFAULT 0,
      schema_version INTEGER NOT NULL DEFAULT 1,
      data_json TEXT NOT NULL DEFAULT '{}'
    )
  `)
}

const SELECT_COLUMNS = 'id, kind, widget_id, title, data_revision, schema_version, data_json'

/**
 * 更新一张卡片的数据（data 整体替换），dataRevision +1。
 * - 卡片不存在 → throw 'card.not_found'（field: id）；
 * - 返回新卡片（含递增后的 dataRevision），全程在事务内完成（原子）。
 */
export function updateCard(db: Db, cardId: string, data: Record<string, unknown>): Card {
  ensureCardTable(db)

  const existing = db
    .prepare(`SELECT ${SELECT_COLUMNS} FROM ${CARD_TABLE} WHERE id = ?`)
    .get<CardRow>(cardId)

  if (existing === undefined) {
    throw validationError(`卡片不存在：${cardId}`, 'cardId')
  }

  let updated: Card | undefined
  db.transaction((d) => {
    const nextRevision = existing.data_revision + 1
    const next: Card = {
      id: existing.id,
      kind: existing.kind as Card['kind'],
      ...(existing.widget_id === null ? {} : { widgetId: existing.widget_id }),
      title: existing.title,
      dataRevision: nextRevision,
      schemaVersion: existing.schema_version,
      data,
    }
    cardSchema.parse(next)
    d.prepare(
      `UPDATE ${CARD_TABLE} SET data_json = ?, data_revision = ? WHERE id = ?`,
    ).run(JSON.stringify(data), nextRevision, cardId)
    updated = next
  })

  return updated as Card
}

/** 插入一张卡片（dataRevision 由调用方给定；不递增）。 */
export function insertCard(db: Db, card: Card): void {
  ensureCardTable(db)
  const row = cardToRow(card)
  db.prepare(
    `INSERT INTO ${CARD_TABLE} (id, kind, widget_id, title, data_revision, schema_version, data_json)
     VALUES (?, ?, ?, ?, ?, ?, ?)`,
  ).run(row.id, row.kind, row.widget_id, row.title, row.data_revision, row.schema_version, row.data_json)
}

/** 按 id 取一张卡片。 */
export function getCard(db: Db, cardId: string): Card | undefined {
  ensureCardTable(db)
  const row = db.prepare(`SELECT ${SELECT_COLUMNS} FROM ${CARD_TABLE} WHERE id = ?`).get<CardRow>(cardId)
  return row === undefined ? undefined : rowToCard(row)
}

/** 全部卡片（按 dataRevision 升序）。 */
export function listCards(db: Db): Card[] {
  ensureCardTable(db)
  return db
    .prepare(`SELECT ${SELECT_COLUMNS} FROM ${CARD_TABLE} ORDER BY data_revision ASC`)
    .all<CardRow>()
    .map(rowToCard)
}

/** 类型重导出（让调用方少 import 一处）。 */
export type { Row, SqlValue }
