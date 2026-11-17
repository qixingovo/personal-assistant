/**
 * memory 迁移 —— memory_001_init：内容表 + FTS5 2-gram 影子表。
 * FTS5 中文检索必须用 2-gram 影子列（unicode61 裸列漏检两字词，见 packages/db/test/text.test.ts）。
 * 影子表内容由仓库层在事务里双写（INSERT OR REPLACE），见 MemoryRepository.upsert。
 *
 * 迁移 id 必须带包前缀：多个包共用一个 _migrations 表，裸 '001_init' 会互相顶掉
 * （memory 先跑后 brief 的同名迁移被跳过 → brief 表缺失，实测踩过）。
 */
import { createFts5Table, type Db } from '@pa/db'

export const migrations = [
  {
    id: 'memory_001_init',
    up(db: Db) {
      db.exec(`
        CREATE TABLE IF NOT EXISTS memory_targets (
          target_id        TEXT PRIMARY KEY,
          kind             TEXT NOT NULL CHECK (kind IN ('aboutUser', 'memoryFile')),
          path             TEXT NOT NULL DEFAULT '',
          content_markdown TEXT NOT NULL DEFAULT '',
          revision         INTEGER NOT NULL DEFAULT 0,
          updated_at       TEXT NOT NULL
        )
      `)
      db.exec(`
        CREATE UNIQUE INDEX IF NOT EXISTS idx_memory_targets_kind_path
          ON memory_targets (kind, path)
      `)
      // FTS5 影子表：target_id/kind/path UNINDEXED，只索引 2-gram 化的 grams 列。
      createFts5Table(db, 'mem_fts', ['target_id', 'kind', 'path'])
    },
  },
] as const
