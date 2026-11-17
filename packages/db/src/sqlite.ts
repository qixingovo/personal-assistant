/**
 * SQLite 连接封装 —— 唯一允许直接触碰 node:sqlite 的地方。
 * 其余包只通过 Db 接口访问，将来换 better-sqlite3 只改本文件。
 */
import { DatabaseSync } from 'node:sqlite'

/** SQLite 可绑定的标量/二进制值。 */
export type SqlValue = string | number | bigint | null | Uint8Array

/** 行对象（node:sqlite 返回 null-prototype 对象，这里统一成普通结构）。 */
export type Row = Record<string, SqlValue>

export interface DbStatement {
  run(...params: SqlValue[]): { changes: number; lastInsertRowid: number | bigint }
  all<T = Row>(...params: SqlValue[]): T[]
  get<T = Row>(...params: SqlValue[]): T | undefined
}

export interface Db {
  exec(sql: string): void
  prepare(sql: string): DbStatement
  /** 事务：fn 抛错则回滚。不支持嵌套（嵌套调用会当作同一事务）。 */
  transaction<T>(fn: (db: Db) => T): T
  close(): void
  /** 逃生口：需要 node:sqlite 特有能力时才用。 */
  readonly raw: DatabaseSync
}

export interface OpenOptions {
  /** 文件路径；':memory:' 为内存库。 */
  path: string
  /** 打开时执行的 pragma 语句。 */
  pragmas?: readonly string[]
}

const DEFAULT_PRAGMAS = [
  'PRAGMA journal_mode = WAL',
  'PRAGMA foreign_keys = ON',
  'PRAGMA busy_timeout = 5000',
] as const

/** 打开 SQLite 数据库。 */
export function openDb(options: OpenOptions): Db {
  const raw = new DatabaseSync(options.path)
  const pragmas = options.pragmas ?? DEFAULT_PRAGMAS
  for (const pragma of pragmas) {
    // WAL 对 :memory: 无效，失败不致命
    try {
      raw.exec(pragma)
    } catch {
      /* 忽略不支持的 pragma */
    }
  }

  let depth = 0

  const db: Db = {
    raw,
    exec(sql) {
      raw.exec(sql)
    },
    prepare(sql) {
      const stmt = raw.prepare(sql)
      return {
        run: (...params) => {
          const r = stmt.run(...params)
          return { changes: Number(r.changes), lastInsertRowid: r.lastInsertRowid }
        },
        all: <T = Row>(...params: SqlValue[]) => stmt.all(...params) as T[],
        get: <T = Row>(...params: SqlValue[]) => stmt.get(...params) as T | undefined,
      }
    },
    transaction<T>(fn: (d: Db) => T): T {
      if (depth > 0) return fn(db)
      depth += 1
      raw.exec('BEGIN')
      try {
        const value = fn(db)
        raw.exec('COMMIT')
        return value
      } catch (error) {
        try {
          raw.exec('ROLLBACK')
        } catch {
          /* 回滚失败时保留原始错误 */
        }
        throw error
      } finally {
        depth -= 1
      }
    },
    close() {
      raw.close()
    },
  }

  return db
}

/** 打开内存库（测试默认）。 */
export function openMemoryDb(): Db {
  return openDb({ path: ':memory:', pragmas: ['PRAGMA foreign_keys = ON'] })
}
