/**
 * MemoryRepository —— 记忆是寻址文件系统：
 *   aboutUser 单篇（路径恒为 'about-user'），memoryFile 可寻址（/ 开头安全路径）。
 * 编辑模型：快照取 revision → 提交带 baseRevision，不匹配 → revision_conflict。
 * 中文检索：FTS5 2-gram 影子列（db 的 bigrams/ftsQuery 已实测固化）。
 */
import {
  PA_ERROR_CODES,
  fail,
  isSafeMemoryPath,
  memoryEditCapabilitiesSchema,
  memoryEditLimitsSchema,
  memoryEditResultSchema,
  memoryEditSnapshotSchema,
  memorySearchHitSchema,
  ok,
  type Envelope,
  type MemoryEditCapabilities,
  type MemoryEditLimits,
  type MemoryEditResult,
  type MemoryEditSnapshot,
  type MemorySearchHit,
  type MemoryTarget,
  type MemoryTargetKind,
} from '@pa/contract'
import { bigrams, ftsQuery, migrate, type Db } from '@pa/db'
import { migrations } from './migrations.js'

/** 单篇画像在内容表中的固定路径。 */
export const ABOUT_USER_PATH = 'about-user'

/** 默认编辑限制：单篇记忆最多 64 KiB 的 UTF-8 字节。 */
export const DEFAULT_MAX_MARKDOWN_BYTES = 64 * 1024

/** 内部错误：携带错误码与附加信息，向上折叠成失败信封。 */
export class MemoryError extends Error {
  readonly code: string
  readonly info?: Record<string, unknown>

  constructor(code: string, message: string, info?: Record<string, unknown>) {
    super(message)
    this.name = 'MemoryError'
    this.code = code
    this.info = info
  }
}

export interface MemoryRepositoryOptions {
  /** 编辑限制（maxMarkdownBytes），默认 64 KiB。 */
  limits?: MemoryEditLimits
  /** 编辑能力，默认 canEdit: true。 */
  capabilities?: MemoryEditCapabilities
  /** 时钟注入（测试用），默认 () => new Date().toISOString()。 */
  now?: () => string
}

interface TargetRow {
  target_id: string
  kind: string
  path: string
  content_markdown: string
  revision: number
  updated_at: string
}

interface FtsRow {
  target_id: string
  kind: string
  path: string
  content_markdown: string
  score: number
  updated_at: string
}

export class MemoryRepository {
  readonly limits: MemoryEditLimits
  readonly capabilities: MemoryEditCapabilities
  private readonly db: Db
  private readonly now: () => string

  constructor(db: Db, options: MemoryRepositoryOptions = {}) {
    this.db = db
    this.limits = memoryEditLimitsSchema.parse(options.limits ?? { maxMarkdownBytes: DEFAULT_MAX_MARKDOWN_BYTES })
    this.capabilities = memoryEditCapabilitiesSchema.parse(options.capabilities ?? { canEdit: true })
    this.now = options.now ?? (() => new Date().toISOString())
    migrate(db, migrations)
  }

  // ---- target 编址 ----

  /** 把目标规范化成内存中的 key：aboutUser → 'about-user'；memoryFile → 其 path。 */
  private targetKey(target: MemoryTarget): string {
    if (target.kind === 'aboutUser') return ABOUT_USER_PATH
    if (target.path === undefined) {
      throw new MemoryError('internal_error', `memoryFile 目标缺少 path：${JSON.stringify(target)}`)
    }
    return target.path
  }

  /** 由内容表主键还原目标。 */
  private targetFromRow(row: TargetRow): MemoryTarget {
    if (row.kind === 'aboutUser') return { kind: 'aboutUser' }
    return { kind: 'memoryFile', path: row.path }
  }

  /** 目标 → 稳定 id（kind + 路径）。aboutUser 与 memoryFile 互不冲突。 */
  private targetId(target: MemoryTarget): string {
    return `${target.kind}:${this.targetKey(target)}`
  }

  /** 校验目标并解析（拒绝非法 kind / 非法路径）。 */
  private parseTarget(target: MemoryTarget): MemoryTarget {
    if (target === null || typeof target !== 'object') {
      throw new MemoryError(PA_ERROR_CODES.memory.editNotAllowed, '记忆目标不合法', { field: 'target' })
    }
    const kind = (target as { kind?: unknown }).kind
    if (kind !== 'aboutUser' && kind !== 'memoryFile') {
      throw new MemoryError(PA_ERROR_CODES.memory.editNotAllowed, '未知记忆目标种类', { field: 'target' })
    }
    if (kind === 'aboutUser') {
      if (target.path !== undefined) {
        // 契约语义：aboutUser 不接受 path —— 结构不合法（edit_not_allowed）
        throw new MemoryError(PA_ERROR_CODES.memory.editNotAllowed, 'aboutUser 不接受 path', { field: 'target' })
      }
      return { kind: 'aboutUser' }
    }
    const path = (target as { path?: unknown }).path
    if (path === undefined) {
      // 契约语义：memoryFile 必须给 path —— 结构不合法（edit_not_allowed）
      throw new MemoryError(PA_ERROR_CODES.memory.editNotAllowed, 'memoryFile 必须给 path', { field: 'target' })
    }
    if (typeof path !== 'string' || !isSafeMemoryPath(path)) {
      throw new MemoryError(PA_ERROR_CODES.memory.invalidPath, '非法记忆路径', { field: 'path' })
    }
    return { kind: 'memoryFile', path }
  }

  // ---- 枚举 ----

  /** 列出全部记忆目标（无固定顺序，可先 sortTargets 排序）。 */
  list(): MemoryTarget[] {
    const rows = this.db.prepare('SELECT * FROM memory_targets').all<TargetRow>()
    return rows.map((row) => this.targetFromRow(row))
  }

  /** 按寻址顺序排序：单篇画像在前，记忆文件按路径字典序。 */
  sortTargets(targets: readonly MemoryTarget[]): MemoryTarget[] {
    const rank = (t: MemoryTarget): number => (t.kind === 'aboutUser' ? 0 : 1)
    return [...targets].sort((a, b) => {
      const ra = rank(a)
      const rb = rank(b)
      if (ra !== rb) return ra - rb
      return this.targetKey(a).localeCompare(this.targetKey(b))
    })
  }

  /** 读取快照（带 revision）；目标不存在返回 undefined。非法目标抛 MemoryError。 */
  getSnapshot(target: MemoryTarget): MemoryEditSnapshot | undefined {
    const parsed = this.parseTarget(target)
    const row = this.db
      .prepare('SELECT * FROM memory_targets WHERE target_id = ?')
      .get<TargetRow>(this.targetId(parsed))
    if (row === undefined) return undefined
    const snapshot = {
      target: this.targetFromRow(row),
      revision: row.revision,
      contentMarkdown: row.content_markdown,
      updatedAt: row.updated_at,
    }
    return memoryEditSnapshotSchema.parse(snapshot)
  }

  /** 取快照包装成信封。 */
  getSnapshotEnvelope(target: MemoryTarget): Envelope<MemoryEditSnapshot | null> {
    try {
      const parsed = this.parseTarget(target)
      const snapshot = this.getSnapshot(parsed)
      if (snapshot === undefined) {
        return fail('not_found', '记忆目标不存在', { field: 'target' })
      }
      return ok(snapshot)
    } catch (error) {
      return asMemoryEnvelope(error)
    }
  }

  // ---- 编辑（快照 → 改 → 提交） ----

  /**
   * 创建或更新记忆内容。
   * @param baseRevision 快照里拿到的 revision；目标不存在时须省略（新建），
   *   存在时必须匹配当前 revision，否则 revision_conflict。
   */
  upsert(target: MemoryTarget, contentMarkdown: string, baseRevision?: number): Envelope<MemoryEditResult> {
    if (!this.capabilities.canEdit) {
      return fail(PA_ERROR_CODES.memory.editNotAllowed, '记忆编辑不可用', { field: 'target' })
    }
    try {
      const parsed = this.parseTarget(target)

      const bytes = Buffer.byteLength(contentMarkdown, 'utf8')
      if (bytes > this.limits.maxMarkdownBytes) {
        return fail(PA_ERROR_CODES.memory.tooLarge, `内容超过上限 ${this.limits.maxMarkdownBytes} 字节`, {
          field: 'contentMarkdown',
          details: { bytes, maxMarkdownBytes: this.limits.maxMarkdownBytes },
        })
      }

      const key = this.targetKey(parsed)
      const id = this.targetId(parsed)

      const result = this.db.transaction(() => {
        const existing = this.db
          .prepare('SELECT revision FROM memory_targets WHERE target_id = ?')
          .get<{ revision: number }>(id)
        if (existing === undefined) {
          if (baseRevision !== undefined) {
            throw new MemoryError(PA_ERROR_CODES.memory.revisionConflict, '目标不存在，创建时不能带 baseRevision', {
              field: 'baseRevision',
            })
          }
          const now = this.now()
          this.db
            .prepare(
              'INSERT INTO memory_targets (target_id, kind, path, content_markdown, revision, updated_at) VALUES (?, ?, ?, ?, 0, ?)',
            )
            .run(id, parsed.kind, key, contentMarkdown, now)
        } else {
          if (baseRevision === undefined || baseRevision !== existing.revision) {
            throw new MemoryError(PA_ERROR_CODES.memory.revisionConflict, 'baseRevision 与当前 revision 不匹配', {
              field: 'baseRevision',
              details: { expected: existing.revision, actual: baseRevision ?? null },
            })
          }
          this.db
            .prepare(
              'UPDATE memory_targets SET content_markdown = ?, revision = revision + 1, updated_at = ? WHERE target_id = ?',
            )
            .run(contentMarkdown, this.now(), id)
        }
        const row = this.db.prepare('SELECT * FROM memory_targets WHERE target_id = ?').get<TargetRow>(id)
        if (row === undefined) {
          throw new MemoryError('internal_error', '写入后读回失败')
        }
        // FTS5 双写：INSERT OR REPLACE 重灌该行的 2-gram 影子列
        this.db
          .prepare('INSERT OR REPLACE INTO mem_fts (target_id, kind, path, grams) VALUES (?, ?, ?, ?)')
          .run(id, row.kind, row.path, bigrams(contentMarkdown))
        return row
      })
      const resultValue = {
        target: this.targetFromRow(result),
        revision: result.revision,
        contentMarkdown: result.content_markdown,
        updatedAt: result.updated_at,
      }
      return ok(memoryEditResultSchema.parse(resultValue))
    } catch (error) {
      return asMemoryEnvelope(error)
    }
  }

  /** 删除记忆目标；返回是否实际删除了内容（含影子行）。 */
  delete(target: MemoryTarget): Envelope<{ deleted: boolean }> {
    try {
      const parsed = this.parseTarget(target)
      const id = this.targetId(parsed)
      const result = this.db.transaction(() => {
        const changes = this.db.prepare('DELETE FROM memory_targets WHERE target_id = ?').run(id).changes
        this.db.prepare('DELETE FROM mem_fts WHERE target_id = ?').run(id)
        return changes > 0
      })
      return ok({ deleted: result })
    } catch (error) {
      return asMemoryEnvelope(error)
    }
  }

  // ---- 检索 ----

  /**
   * FTS5 2-gram 检索：按 rank（BM25）升序，截断 topN。
   * 命中按 updated_at 降序排列（最新优先）；不足 topN 按分数降序补足。
   */
  search(query: string, options: { limit?: number; orderByUpdatedAt?: boolean } = {}): Envelope<MemorySearchHit[]> {
    const { limit = 10, orderByUpdatedAt = true } = options
    const match = ftsQuery(query)
    if (match === '') return ok([])

    const rows = this.db
      .prepare(
        `SELECT mem_fts.target_id AS target_id, mem_fts.kind AS kind, mem_fts.path AS path,
                memory_targets.content_markdown AS content_markdown, memory_targets.updated_at AS updated_at,
                bm25(mem_fts) AS score
         FROM mem_fts
         JOIN memory_targets ON memory_targets.target_id = mem_fts.target_id
         WHERE mem_fts MATCH ?
         ORDER BY score
         LIMIT ?`,
      )
      .all<FtsRow>(match, Math.max(0, Math.floor(limit)))

    // bm25() 返回负数（越小越相关）；对外暴露为正分数，越大越相关。
    const hits = rows.map((row) => this.hitFromRow({ ...row, score: -row.score }))
    if (orderByUpdatedAt) hits.sort((a, b) => b.updatedAt.localeCompare(a.updatedAt))
    return ok(hits.map((h) => memorySearchHitSchema.parse(h)))
  }

  /** 检索包装成信封。 */
  searchEnvelope(query: string, options?: { limit?: number }): Envelope<MemorySearchHit[]> {
    return this.search(query, options)
  }

  /** 由 FTS 行构造命中（snippet 取内容首段，最多约 120 字）。 */
  private hitFromRow(row: FtsRow): MemorySearchHit {
    const raw = row.content_markdown ?? ''
    const text = raw.replace(/\s+/g, ' ').trim()
    const snippet = text.length > 120 ? `${text.slice(0, 120)}…` : text
    return {
      target: { kind: row.kind as MemoryTargetKind, path: row.kind === 'memoryFile' ? row.path : undefined },
      snippet,
      score: row.score,
      updatedAt: row.updated_at,
    }
  }
}

/** 把仓库内部错误折叠成失败信封（保持错误码与 info 结构）。 */
function asMemoryEnvelope(error: unknown): Envelope<never> {
  if (error instanceof MemoryError) return fail(error.code, error.message, error.info)
  if (error instanceof Error) {
    // 结构校验失败（非法 target 等）折叠成 edit_not_allowed
    return fail(PA_ERROR_CODES.memory.editNotAllowed, error.message)
  }
  return fail('internal_error', '记忆仓库内部错误')
}
