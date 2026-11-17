import { describe, expect, it } from 'vitest'
import { openMemoryDb } from '../src/sqlite.js'
import { bigrams, createFts5Table, ftsQuery, normalizeText } from '../src/text.js'

describe('bigrams 中文分词', () => {
  it('连续汉字切 2-gram', () => {
    expect(bigrams('你好世界')).toBe('你好 好世 世界')
  })

  it('单字保留原样', () => {
    expect(bigrams('你')).toBe('你')
  })

  it('ASCII 词保留、非字母数字作分隔', () => {
    expect(bigrams('AI 助手')).toBe('ai 助手')
    expect(bigrams('foo_bar123')).toBe('foo_bar123')
  })

  it('全角归一化 + 小写', () => {
    expect(normalizeText('ＡＢＣ')).toBe('abc')
    expect(bigrams('ＡＢＣ')).toBe('abc')
  })

  it('空串与纯符号', () => {
    expect(bigrams('')).toBe('')
    expect(bigrams('   ')).toBe('')
    expect(bigrams('，。！')).toBe('')
  })
})

describe('ftsQuery', () => {
  it('token 间 AND，token 加引号', () => {
    expect(ftsQuery('你好')).toBe('"你好"')
    expect(ftsQuery('天气不错')).toBe('"天气" AND "气不" AND "不错"')
  })

  it('空查询返回空串', () => {
    expect(ftsQuery('')).toBe('')
    expect(ftsQuery('！！')).toBe('')
  })
})

describe('FTS5 中文检索（实测决定性用例）', () => {
  it('两字中文词能命中（这是 unicode61 与 trigram 都做不到的）', () => {
    const db = openMemoryDb()
    createFts5Table(db, 'mem_fts', ['path'])
    const insert = db.prepare('INSERT INTO mem_fts (path, grams) VALUES (?, ?)')

    const docs: Array<[string, string]> = [
      ['/notes/a.md', '你好世界，今天天气不错'],
      ['/person/li.md', '李雷喜欢喝咖啡，周末去爬山'],
    ]
    for (const [path, text] of docs) insert.run(path, bigrams(text))

    const search = (q: string) =>
      db
        .prepare('SELECT path FROM mem_fts WHERE mem_fts MATCH ? ORDER BY rank')
        .all<{ path: string }>(ftsQuery(q))
        .map((r) => r.path)

    expect(search('你好')).toEqual(['/notes/a.md'])
    expect(search('天气')).toEqual(['/notes/a.md'])
    expect(search('世界')).toEqual(['/notes/a.md'])
    expect(search('咖啡')).toEqual(['/person/li.md'])
    expect(search('爬山')).toEqual(['/person/li.md'])
    // 多词 AND：同时要求命中
    expect(search('李雷 咖啡')).toEqual(['/person/li.md'])
    // 不存在
    expect(search('量子力学')).toEqual([])

    db.close()
  })

  it('unicode61 裸用会漏检两字词（记录这个坑，防止有人改回去）', () => {
    const db = openMemoryDb()
    db.exec("CREATE VIRTUAL TABLE plain USING fts5(x, tokenize='unicode61')")
    db.prepare('INSERT INTO plain (x) VALUES (?)').run('你好世界')
    // 整体是一个 token，所以 "世界" 查不到；只有前缀 "你好*" 才行
    expect(db.prepare('SELECT x FROM plain WHERE plain MATCH ?').all('世界')).toHaveLength(0)
    expect(db.prepare('SELECT x FROM plain WHERE plain MATCH ?').all('你好*')).toHaveLength(1)
    db.close()
  })
})
