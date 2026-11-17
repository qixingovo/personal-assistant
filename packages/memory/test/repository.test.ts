import { describe, expect, it } from 'vitest'
import { PA_ERROR_CODES, isOk, memoryEditResultSchema, memorySearchHitSchema } from '@pa/contract'
import { openMemoryDb } from '@pa/db'
import { DEFAULT_MAX_MARKDOWN_BYTES, MemoryRepository } from '../src/index.js'

describe('MemoryRepository 基本行为', () => {
  it('aboutUser 单篇：快照 → 改 → 提交，revision 递增', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db)

    const created = repo.upsert({ kind: 'aboutUser' }, '# 用户画像\n\n- 姓名：李雷')
    expect(isOk(created)).toBe(true)
    expect(created.data).toMatchObject({ revision: 0 })
    expect(created.data?.contentMarkdown).toBe('# 用户画像\n\n- 姓名：李雷')
    expect(created.data?.target).toEqual({ kind: 'aboutUser' })

    const snapshot = repo.getSnapshot({ kind: 'aboutUser' })
    expect(snapshot).toBeDefined()
    expect(snapshot?.revision).toBe(0)
    expect(snapshot?.updatedAt).toMatch(/^\d{4}-\d{2}-\d{2}T/)

    const edited = repo.upsert({ kind: 'aboutUser' }, '# 用户画像\n\n- 姓名：李雷\n- 职业：工程师', snapshot?.revision)
    expect(isOk(edited)).toBe(true)
    expect(edited.data?.revision).toBe(1)

    const after = repo.getSnapshot({ kind: 'aboutUser' })
    expect(after?.revision).toBe(1)
    expect(after?.contentMarkdown).toContain('工程师')

    db.close()
  })

  it('memoryFile 可寻址：不同路径互不干扰', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db)

    const a = repo.upsert({ kind: 'memoryFile', path: '/notes/a.md' }, '# A 笔记')
    const b = repo.upsert({ kind: 'memoryFile', path: '/notes/b.md' }, '# B 笔记')
    expect(isOk(a)).toBe(true)
    expect(isOk(b)).toBe(true)
    expect(a.data?.revision).toBe(0)
    expect(b.data?.revision).toBe(0)

    const snapshotA = repo.getSnapshot({ kind: 'memoryFile', path: '/notes/a.md' })
    expect(snapshotA?.contentMarkdown).toBe('# A 笔记')
    expect(repo.getSnapshot({ kind: 'memoryFile', path: '/notes/b.md' })?.contentMarkdown).toBe('# B 笔记')

    db.close()
  })

  it('list 返回全部目标，sortTargets 把 aboutUser 排前、路径按字典序', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db)

    repo.upsert({ kind: 'memoryFile', path: '/notes/z.md' }, 'z')
    repo.upsert({ kind: 'aboutUser' }, '画像')
    repo.upsert({ kind: 'memoryFile', path: '/notes/a.md' }, 'a')

    const sorted = repo.sortTargets(repo.list())
    expect(sorted).toEqual([
      { kind: 'aboutUser' },
      { kind: 'memoryFile', path: '/notes/a.md' },
      { kind: 'memoryFile', path: '/notes/z.md' },
    ])

    db.close()
  })

  it('delete 删除内容并清掉影子行', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db)

    repo.upsert({ kind: 'memoryFile', path: '/notes/a.md' }, '咖啡因')
    expect(repo.getSnapshot({ kind: 'memoryFile', path: '/notes/a.md' })).toBeDefined()

    const del = repo.delete({ kind: 'memoryFile', path: '/notes/a.md' })
    expect(isOk(del)).toBe(true)
    expect(del.data).toEqual({ deleted: true })
    expect(repo.getSnapshot({ kind: 'memoryFile', path: '/notes/a.md' })).toBeUndefined()
    expect(repo.search('咖啡因').data).toHaveLength(0)

    const delAgain = repo.delete({ kind: 'memoryFile', path: '/notes/a.md' })
    expect(delAgain.data).toEqual({ deleted: false })

    db.close()
  })

  it('getSnapshot 不存在返回 undefined，信封为 not_found', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db)
    expect(repo.getSnapshot({ kind: 'memoryFile', path: '/nope.md' })).toBeUndefined()
    const env = repo.getSnapshotEnvelope({ kind: 'memoryFile', path: '/nope.md' })
    expect(env.success).toBe(false)
    expect(env.code).toBe('not_found')
    db.close()
  })
})

describe('revision 编辑模型', () => {
  it('baseRevision 不匹配 → revision_conflict', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db)
    repo.upsert({ kind: 'aboutUser' }, 'v0')

    const env = repo.upsert({ kind: 'aboutUser' }, 'v1-stale', 42)
    expect(env.success).toBe(false)
    expect(env.code).toBe(PA_ERROR_CODES.memory.revisionConflict)
    expect(env.info?.field).toBe('baseRevision')

    db.close()
  })

  it('创建时带 baseRevision → revision_conflict', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db)
    const env = repo.upsert({ kind: 'memoryFile', path: '/new.md' }, 'hi', 0)
    expect(env.success).toBe(false)
    expect(env.code).toBe(PA_ERROR_CODES.memory.revisionConflict)
    db.close()
  })

  it('并发编辑：两个快照同 revision，第二个提交冲突', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db)
    repo.upsert({ kind: 'memoryFile', path: '/doc.md' }, 'base')

    const s1 = repo.getSnapshot({ kind: 'memoryFile', path: '/doc.md' })
    const s2 = repo.getSnapshot({ kind: 'memoryFile', path: '/doc.md' })
    expect(s1?.revision).toBe(0)
    expect(s2?.revision).toBe(0)

    expect(isOk(repo.upsert({ kind: 'memoryFile', path: '/doc.md' }, 'first-edit', s1?.revision))).toBe(true)
    const conflict = repo.upsert({ kind: 'memoryFile', path: '/doc.md' }, 'second-edit', s2?.revision)
    expect(conflict.success).toBe(false)
    expect(conflict.code).toBe(PA_ERROR_CODES.memory.revisionConflict)

    const after = repo.getSnapshot({ kind: 'memoryFile', path: '/doc.md' })
    expect(after?.contentMarkdown).toBe('first-edit')
    expect(after?.revision).toBe(1)

    db.close()
  })

  it('编辑结果符合 memoryEditResultSchema', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db)
    const env = repo.upsert({ kind: 'memoryFile', path: '/doc.md' }, 'ok content', undefined)
    expect(isOk(env)).toBe(true)
    expect(() => memoryEditResultSchema.parse(env.data)).not.toThrow()
    db.close()
  })
})

describe('编辑限制与能力', () => {
  it('超过 maxMarkdownBytes → too_large', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db, {
      limits: { maxMarkdownBytes: 16 },
    })
    const env = repo.upsert({ kind: 'aboutUser' }, 'x'.repeat(17))
    expect(env.success).toBe(false)
    expect(env.code).toBe(PA_ERROR_CODES.memory.tooLarge)
    expect(env.info?.details).toMatchObject({ bytes: 17, maxMarkdownBytes: 16 })
    db.close()
  })

  it('中文多字节按 UTF-8 字节数计算上限', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db, { limits: { maxMarkdownBytes: 3 } })
    // '中' = 3 字节：恰好通过
    expect(isOk(repo.upsert({ kind: 'aboutUser' }, '中'))).toBe(true)
    // '中中' = 6 字节：超过
    const env = repo.upsert({ kind: 'aboutUser' }, '中中', 0)
    expect(env.success).toBe(false)
    expect(env.code).toBe(PA_ERROR_CODES.memory.tooLarge)
    db.close()
  })

  it('默认上限 64 KiB', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db)
    expect(repo.limits.maxMarkdownBytes).toBe(DEFAULT_MAX_MARKDOWN_BYTES)
    db.close()
  })

  it('canEdit=false → edit_not_allowed', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db, { capabilities: { canEdit: false } })
    const env = repo.upsert({ kind: 'aboutUser' }, '任何内容')
    expect(env.success).toBe(false)
    expect(env.code).toBe(PA_ERROR_CODES.memory.editNotAllowed)
    db.close()
  })
})

describe('非法目标与路径', () => {
  it('非法 path → invalid_path', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db)

    for (const path of ['notes/a.md', '/', '/notes/', '/notes/../a.md', '/a//b.md', '/a/.', '/a/..']) {
      const env = repo.upsert({ kind: 'memoryFile', path }, 'x')
      expect(env.success, `path=${path}`).toBe(false)
      expect(env.code, `path=${path}`).toBe(PA_ERROR_CODES.memory.invalidPath)
    }
    db.close()
  })

  it('aboutUser 带 path / memoryFile 缺 path → edit_not_allowed（结构校验失败）', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db)

    const bad1 = repo.upsert({ kind: 'aboutUser', path: '/x.md' } as never, 'x')
    expect(bad1.success).toBe(false)
    expect(bad1.code).toBe(PA_ERROR_CODES.memory.editNotAllowed)

    const bad2 = repo.upsert({ kind: 'memoryFile' } as never, 'x')
    expect(bad2.success).toBe(false)
    expect(bad2.code).toBe(PA_ERROR_CODES.memory.editNotAllowed)

    db.close()
  })

  it('未知 kind → edit_not_allowed', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db)
    const env = repo.upsert({ kind: 'bogus' } as never, 'x')
    expect(env.success).toBe(false)
    expect(env.code).toBe(PA_ERROR_CODES.memory.editNotAllowed)
    db.close()
  })
})

describe('FTS5 2-gram 中文检索', () => {
  function seeded(): { db: ReturnType<typeof openMemoryDb>; repo: MemoryRepository } {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db)
    repo.upsert({ kind: 'memoryFile', path: '/notes/a.md' }, '你好世界，今天天气不错')
    repo.upsert({ kind: 'memoryFile', path: '/person/li.md' }, '李雷喜欢喝咖啡，周末去爬山')
    repo.upsert({ kind: 'aboutUser' }, '我叫王小明，喜欢编程和咖啡')
    return { db, repo }
  }

  it('两字中文词命中（unicode61 裸列做不到的）', () => {
    const { db, repo } = seeded()

    expect(repo.search('你好').data?.map((h) => h.target.path)).toEqual(['/notes/a.md'])
    expect(repo.search('天气').data?.map((h) => h.target.path)).toEqual(['/notes/a.md'])
    expect(repo.search('世界').data?.map((h) => h.target.path)).toEqual(['/notes/a.md'])
    expect(repo.search('爬山').data?.map((h) => h.target.path)).toEqual(['/person/li.md'])
    // 咖啡同时命中 memoryFile（李雷）与 aboutUser（王小明）
    const coffeeHits = repo.search('咖啡').data ?? []
    expect(coffeeHits).toHaveLength(2)
    const coffeeKinds = coffeeHits.map((h) => h.target.kind).sort()
    expect(coffeeKinds).toEqual(['aboutUser', 'memoryFile'])

    db.close()
  })

  it('aboutUser 与 memoryFile 均可命中', () => {
    const { db, repo } = seeded()
    const hits = repo.search('王小明').data ?? []
    expect(hits).toHaveLength(1)
    expect(hits[0]?.target).toEqual({ kind: 'aboutUser' })
    db.close()
  })

  it('多词 AND：必须同时命中', () => {
    const { db, repo } = seeded()
    const hits = repo.search('李雷 咖啡').data ?? []
    expect(hits.map((h) => h.target.path)).toEqual(['/person/li.md'])
    db.close()
  })

  it('无命中返回空数组', () => {
    const { db, repo } = seeded()
    expect(repo.search('量子力学').data).toEqual([])
    expect(repo.search('！！').data).toEqual([])
    db.close()
  })

  it('命中符合 memorySearchHitSchema（snippet/score/updatedAt）', () => {
    const { db, repo } = seeded()
    const env = repo.search('咖啡')
    expect(env.success).toBe(true)
    for (const hit of env.data ?? []) {
      expect(() => memorySearchHitSchema.parse(hit)).not.toThrow()
      expect(hit.snippet.length).toBeGreaterThan(0)
      expect(hit.score).toBeGreaterThan(0)
      expect(hit.updatedAt).toMatch(/^\d{4}-\d{2}-\d{2}T/)
    }    db.close()
  })

  it('limit 生效', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db)
    repo.upsert({ kind: 'memoryFile', path: '/1.md' }, '苹果')
    repo.upsert({ kind: 'memoryFile', path: '/2.md' }, '苹果')
    repo.upsert({ kind: 'memoryFile', path: '/3.md' }, '苹果')

    expect(repo.search('苹果', { limit: 2 }).data).toHaveLength(2)
    db.close()
  })
})

describe('迁移幂等', () => {
  it('重复 migrate / 重复构造仓库不报错', () => {
    const db = openMemoryDb()
    const repo1 = new MemoryRepository(db)
    const repo2 = new MemoryRepository(db)
    expect(repo1).toBeInstanceOf(MemoryRepository)
    expect(repo2).toBeInstanceOf(MemoryRepository)
    expect(isOk(repo2.upsert({ kind: 'memoryFile', path: '/x.md' }, 'x'))).toBe(true)
    db.close()
  })
})

describe('时钟注入', () => {
  it('注入固定时间戳用于 updatedAt', () => {
    const db = openMemoryDb()
    const repo = new MemoryRepository(db, { now: () => '2026-01-01T00:00:00.000Z' })
    const env = repo.upsert({ kind: 'memoryFile', path: '/t.md' }, 't')
    expect(env.data?.updatedAt).toBe('2026-01-01T00:00:00.000Z')
    expect(repo.getSnapshot({ kind: 'memoryFile', path: '/t.md' })?.updatedAt).toBe('2026-01-01T00:00:00.000Z')
    db.close()
  })
})
