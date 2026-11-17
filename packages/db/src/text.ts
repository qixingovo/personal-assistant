/**
 * 中文检索分词 —— FTS5 实测结论（见 re/fts_probe.mjs）：
 *   unicode61 会把连续汉字当单个 token，"世界" 查不到 "你好世界"；
 *   trigram 不支持两字词；
 *   只有手动 2-gram 影子列能稳定命中两字中文词。
 * 因此：写入时把原文 2-gram 化存进影子列，查询时同样 2-gram 化。
 */
const CJK = /[\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff\u3040-\u30ff\uac00-\ud7af]/
const SEGMENT = /[\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff\u3040-\u30ff\uac00-\ud7af]+|[a-zA-Z0-9_]+/g

/** NFKC 归一化 + 小写（ASCII 部分）。 */
export function normalizeText(input: string): string {
  return input.normalize('NFKC').toLowerCase()
}

/**
 * 把文本切成检索 token：
 *   中文/日文/韩文连续段 → 2-gram（单字段保留单字）
 *   ASCII 词 → 原样
 * @example bigrams('你好世界 AI') => '你好 好世 世界 ai'
 */
export function bigrams(input: string): string {
  const text = normalizeText(input)
  const tokens: string[] = []
  for (const match of text.matchAll(SEGMENT)) {
    const segment = match[0]
    if (CJK.test(segment)) {
      if (segment.length === 1) {
        tokens.push(segment)
        continue
      }
      for (let i = 0; i < segment.length - 1; i += 1) {
        tokens.push(segment.slice(i, i + 2))
      }
    } else {
      tokens.push(segment)
    }
  }
  return tokens.join(' ')
}

/** 把查询串转成 FTS5 MATCH 表达式（token 间 AND，token 内引号转义）。 */
export function ftsQuery(input: string): string {
  const tokens = bigrams(input).split(' ').filter((t) => t.length > 0)
  if (tokens.length === 0) return ''
  return tokens.map((t) => `"${t.replace(/"/g, '""')}"`).join(' AND ')
}

/** 建 FTS5 影子表（内容表另行定义 upsert 逻辑）。 */
export function createFts5Table(db: { exec: (sql: string) => void }, name: string, columns: readonly string[]): void {
  const cols = columns.map((c) => `${c} UNINDEXED`).join(', ')
  db.exec(`CREATE VIRTUAL TABLE IF NOT EXISTS ${name} USING fts5(${cols}, grams, tokenize='unicode61')`)
}
