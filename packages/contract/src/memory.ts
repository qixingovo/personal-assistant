/**
 * 记忆契约 —— 对齐 Today 的「记忆是寻址文件系统」设计：
 *   ai.today.memory.MemoryEditTarget(kind=aboutUser|memoryFile, path)
 *   MemoryEditEnvelope / Snapshot / Limits(maxMarkdownBytes) / Capabilities(canEdit) / Status
 * 编辑模型：取快照（带 revision）→ 改 → 提交（baseRevision 不匹配则 revision_conflict）。
 */
import { z } from 'zod'

/** 记忆目标种类：关于用户（单篇画像）或记忆文件（可寻址路径）。 */
export const MEMORY_TARGET_KINDS = ['aboutUser', 'memoryFile'] as const
export const memoryTargetKindSchema = z.enum(MEMORY_TARGET_KINDS)
export type MemoryTargetKind = z.infer<typeof memoryTargetKindSchema>

const SEGMENT_FORBIDDEN = /(^|\/)\.\.(\/|$)/

/** 记忆文件路径：以 / 开头、不以 / 结尾、无 .. 段、无空段。 */
export function isSafeMemoryPath(path: string): boolean {
  if (!path.startsWith('/') || path.endsWith('/') || path.length < 2) return false
  if (SEGMENT_FORBIDDEN.test(path)) return false
  const segments = path.slice(1).split('/')
  return segments.every((s) => s.length > 0 && s !== '.' && s !== '..')
}

export const memoryTargetSchema = z
  .object({
    kind: memoryTargetKindSchema,
    path: z.string().optional(),
  })
  .strict()
  .superRefine((value, ctx) => {
    if (value.kind === 'aboutUser') {
      if (value.path !== undefined) {
        ctx.addIssue({ code: z.ZodIssueCode.custom, path: ['path'], message: 'aboutUser 不接受 path' })
      }
      return
    }
    if (value.path === undefined) {
      ctx.addIssue({ code: z.ZodIssueCode.custom, path: ['path'], message: 'memoryFile 必须给 path' })
      return
    }
    if (!isSafeMemoryPath(value.path)) {
      ctx.addIssue({
        code: z.ZodIssueCode.custom,
        path: ['path'],
        message: 'path 必须是安全的绝对记忆路径（/ 开头、无 ..）',
      })
    }
  })

export type MemoryTarget = z.infer<typeof memoryTargetSchema>

/** 编辑能力与限制（服务端下发，前端据此决定编辑入口与字数上限）。 */
export const memoryEditCapabilitiesSchema = z.object({ canEdit: z.boolean() }).strict()
export type MemoryEditCapabilities = z.infer<typeof memoryEditCapabilitiesSchema>

export const memoryEditLimitsSchema = z
  .object({ maxMarkdownBytes: z.number().int().positive() })
  .strict()
export type MemoryEditLimits = z.infer<typeof memoryEditLimitsSchema>

/** 快照：带 revision 的当前内容，是编辑的起点。 */
export const memoryEditSnapshotSchema = z
  .object({
    target: memoryTargetSchema,
    revision: z.number().int().nonnegative(),
    contentMarkdown: z.string(),
    updatedAt: z.string().datetime(),
  })
  .strict()
export type MemoryEditSnapshot = z.infer<typeof memoryEditSnapshotSchema>

/** 提交编辑：必须带上快照里拿到的 baseRevision。 */
export const memoryEditRequestSchema = z
  .object({
    target: memoryTargetSchema,
    baseRevision: z.number().int().nonnegative(),
    contentMarkdown: z.string(),
  })
  .strict()
export type MemoryEditRequest = z.infer<typeof memoryEditRequestSchema>

export const memoryEditResultSchema = z
  .object({
    target: memoryTargetSchema,
    revision: z.number().int().nonnegative(),
    contentMarkdown: z.string(),
    updatedAt: z.string().datetime(),
  })
  .strict()
export type MemoryEditResult = z.infer<typeof memoryEditResultSchema>

/** 检索命中（memory 包 FTS5 2-gram 检索返回）。 */
export const memorySearchHitSchema = z
  .object({
    target: memoryTargetSchema,
    snippet: z.string(),
    score: z.number(),
    updatedAt: z.string().datetime(),
  })
  .strict()
export type MemorySearchHit = z.infer<typeof memorySearchHitSchema>

/** MemoryEditStatus —— Today 的错误/结果状态集合。 */
export const MEMORY_EDIT_STATUSES = [
  'ok',
  'not_allowed',
  'revision_conflict',
  'snapshot_expired',
  'outcome_unknown',
  'format_unsupported',
  'too_large',
] as const

export const memoryEditStatusSchema = z.enum(MEMORY_EDIT_STATUSES)
export type MemoryEditStatus = z.infer<typeof memoryEditStatusSchema>
