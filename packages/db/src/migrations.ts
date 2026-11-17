/**
 * 迁移器 —— 按 id 顺序执行，已执行的记录在 _migrations 表里，可重复调用（幂等）。
 */
import type { Db } from './sqlite.js'

export interface Migration {
  /** 唯一 id，建议 '001_init' 这类可排序字符串。 */
  id: string
  up: (db: Db) => void
}

const BOOTSTRAP = `
CREATE TABLE IF NOT EXISTS _migrations (
  id TEXT PRIMARY KEY,
  applied_at TEXT NOT NULL
)
`

export interface MigrateResult {
  applied: string[]
  skipped: string[]
}

/** 执行迁移；返回本次实际应用的 id 列表。 */
export function migrate(db: Db, migrations: readonly Migration[]): MigrateResult {
  // 同一包内 id 重复 → 直接报错（否则后一个会被静默跳过）
  const seen = new Set<string>()
  for (const migration of migrations) {
    if (seen.has(migration.id)) {
      throw new Error(`迁移 id 在同一组内重复：${migration.id}`)
    }
    seen.add(migration.id)
  }

  db.exec(BOOTSTRAP)

  const done = new Set(
    db.prepare('SELECT id FROM _migrations').all<{ id: string }>().map((row) => row.id),
  )

  const applied: string[] = []
  const skipped: string[] = []

  for (const migration of migrations) {
    if (done.has(migration.id)) {
      skipped.push(migration.id)
      continue
    }
    db.transaction(() => {
      migration.up(db)
      db.prepare('INSERT INTO _migrations (id, applied_at) VALUES (?, ?)').run(
        migration.id,
        new Date().toISOString(),
      )
    })
    applied.push(migration.id)
  }

  return { applied, skipped }
}
