/**
 * brief 存储层 —— 只负责 001_init 迁移与 briefs 表读写。
 * 卡片存储（today_cards / brief_batches 的数据载荷）放在 batch.ts 里，由 BriefService 组装调用。
 */
import type { Db } from '@pa/db'
import { migrate } from '@pa/db'
import type { BriefItem, BriefSchedule } from '@pa/contract'

export interface BriefRow {
  id: string
  template_id: string
  name: string
  enabled: number
  schedule: string
  schedule_display_text: string
  content_preference: string | null
  version: number
  created_at: string
  updated_at: string
}

/** 领域对象（BriefItem）→ 存储行（JSON 序列化 schedule / preference 可为空）。 */
export function rowToBrief(row: BriefRow): BriefItem {
  const base: BriefItem = {
    id: row.id,
    templateId: row.template_id,
    name: row.name,
    enabled: row.enabled === 1,
    schedule: JSON.parse(row.schedule) as BriefSchedule,
    scheduleDisplayText: row.schedule_display_text,
    capabilities: { toggle: true, schedule: true, contentPreference: true },
  }
  if (row.content_preference !== null) {
    base.contentPreference = row.content_preference
  }
  return base
}

/** 存储行 → 领域对象。 */
export function briefToRow(brief: BriefItem): Omit<BriefRow, 'enabled' | 'schedule' | 'content_preference' | 'version' | 'created_at' | 'updated_at'> & {
  enabled: number
  schedule: string
  content_preference: string | null
  version: number
  created_at: string
  updated_at: string
} {
  const now = new Date().toISOString()
  return {
    id: brief.id,
    template_id: brief.templateId,
    name: brief.name,
    enabled: brief.enabled ? 1 : 0,
    schedule: JSON.stringify(brief.schedule),
    schedule_display_text: brief.scheduleDisplayText,
    content_preference: brief.contentPreference ?? null,
    version: 1,
    created_at: now,
    updated_at: now,
  }
}

/** brief_001_init：briefs 表 + brief_batches 表（批次元信息）。卡片数据存 cards_json。 */
export function migrateBrief(db: Db): void {
  migrate(db, [
    {
      id: 'brief_001_init',
      up: (d) => {
        d.exec(`
          CREATE TABLE IF NOT EXISTS briefs (
            id TEXT PRIMARY KEY,
            template_id TEXT NOT NULL,
            name TEXT NOT NULL,
            enabled INTEGER NOT NULL DEFAULT 1,
            schedule TEXT NOT NULL,
            schedule_display_text TEXT NOT NULL,
            content_preference TEXT,
            version INTEGER NOT NULL DEFAULT 1,
            created_at TEXT NOT NULL,
            updated_at TEXT NOT NULL
          )
        `)
        d.exec(`
          CREATE TABLE IF NOT EXISTS brief_batches (
            batch_id TEXT PRIMARY KEY,
            natural_day TEXT NOT NULL,
            cards_json TEXT NOT NULL,
            reached_age_limit INTEGER NOT NULL DEFAULT 0,
            created_at TEXT NOT NULL
          )
        `)
      },
    },
  ])
}
