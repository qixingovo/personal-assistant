import { describe, expect, it } from 'vitest'
import { migrate } from '../src/migrations.js'
import { openMemoryDb } from '../src/sqlite.js'

describe('sqlite 封装', () => {
  it('建表 / 插入 / 查询闭环', () => {
    const db = openMemoryDb()
    db.exec('CREATE TABLE t (id TEXT PRIMARY KEY, n INTEGER NOT NULL)')
    const stmt = db.prepare('INSERT INTO t (id, n) VALUES (?, ?)')
    expect(stmt.run('a', 1).changes).toBe(1)
    stmt.run('b', 2)
    expect(db.prepare('SELECT n FROM t WHERE id = ?').get<{ n: number }>('a')).toEqual({ n: 1 })
    expect(db.prepare('SELECT COUNT(*) AS c FROM t').get<{ c: number }>()?.c).toBe(2)
    db.close()
  })

  it('事务提交与回滚', () => {
    const db = openMemoryDb()
    db.exec('CREATE TABLE t (id TEXT PRIMARY KEY)')
    db.transaction((d) => {
      d.prepare('INSERT INTO t (id) VALUES (?)').run('x')
    })
    expect(db.prepare('SELECT COUNT(*) AS c FROM t').get<{ c: number }>()?.c).toBe(1)

    expect(() =>
      db.transaction((d) => {
        d.prepare('INSERT INTO t (id) VALUES (?)').run('y')
        throw new Error('boom')
      }),
    ).toThrow('boom')
    expect(db.prepare('SELECT COUNT(*) AS c FROM t').get<{ c: number }>()?.c).toBe(1)
    db.close()
  })

  it('外键约束生效（foreign_keys pragma）', () => {
    const db = openMemoryDb()
    db.exec('CREATE TABLE parent (id TEXT PRIMARY KEY)')
    db.exec('CREATE TABLE child (id TEXT PRIMARY KEY, pid TEXT REFERENCES parent(id))')
    expect(() => db.prepare('INSERT INTO child (id, pid) VALUES (?, ?)').run('c1', 'missing')).toThrow()
    db.prepare('INSERT INTO parent (id) VALUES (?)').run('p1')
    expect(db.prepare('INSERT INTO child (id, pid) VALUES (?, ?)').run('c1', 'p1').changes).toBe(1)
    db.close()
  })

  it('sqlite 版本足够新（>= 3.40）', () => {
    const db = openMemoryDb()
    const v = db.prepare('SELECT sqlite_version() AS v').get<{ v: string }>()?.v ?? '0'
    const [major = 0, minor = 0] = v.split('.').map(Number)
    expect(major * 100 + minor).toBeGreaterThanOrEqual(340)
    db.close()
  })
})

describe('migrations', () => {
  it('按序应用且幂等', () => {
    const db = openMemoryDb()
    const migrations = [
      { id: '001_a', up: (d: typeof db) => d.exec('CREATE TABLE a (id TEXT)') },
      { id: '002_b', up: (d: typeof db) => d.exec('CREATE TABLE b (id TEXT)') },
    ]
    const first = migrate(db, migrations)
    expect(first.applied).toEqual(['001_a', '002_b'])
    expect(first.skipped).toEqual([])

    const second = migrate(db, migrations)
    expect(second.applied).toEqual([])
    expect(second.skipped).toEqual(['001_a', '002_b'])
    db.close()
  })

  it('迁移失败不写入记录（事务回滚）', () => {
    const db = openMemoryDb()
    expect(() =>
      migrate(db, [
        { id: '001_ok', up: (d) => d.exec('CREATE TABLE ok (id TEXT)') },
        {
          id: '002_bad',
          up: (d) => {
            d.exec('CREATE TABLE bad (id TEXT)')
            throw new Error('migration failed')
          },
        },
      ]),
    ).toThrow('migration failed')

    const applied = db.prepare('SELECT id FROM _migrations').all<{ id: string }>()
    expect(applied.map((r) => r.id)).toEqual(['001_ok'])
    // 失败迁移里建的表被回滚
    expect(db.prepare("SELECT name FROM sqlite_master WHERE name = 'bad'").get()).toBeUndefined()
    db.close()
  })
})
