import { describe, expect, it } from 'vitest'
import {
  isSafeMemoryPath,
  memoryEditRequestSchema,
  memoryEditSnapshotSchema,
  memoryTargetSchema,
  memoryEditStatusSchema,
} from '../src/memory.js'

describe('memoryTarget', () => {
  it('接受 aboutUser 且不带 path', () => {
    expect(memoryTargetSchema.safeParse({ kind: 'aboutUser' }).success).toBe(true)
  })

  it('aboutUser 带 path 被拒', () => {
    expect(memoryTargetSchema.safeParse({ kind: 'aboutUser', path: '/x' }).success).toBe(false)
  })

  it('memoryFile 必须有合法 path', () => {
    expect(memoryTargetSchema.safeParse({ kind: 'memoryFile', path: '/person/li.md' }).success).toBe(true)
    expect(memoryTargetSchema.safeParse({ kind: 'memoryFile' }).success).toBe(false)
  })

  it('拒绝危险路径（穿越 / 相对 / 尾斜杠）', () => {
    for (const path of ['person/x.md', '/person/../secret', '/person/', '/a//b', '/']) {
      expect(isSafeMemoryPath(path)).toBe(false)
    }
    expect(isSafeMemoryPath('/person/li.md')).toBe(true)
    expect(isSafeMemoryPath('/a/b/c.markdown')).toBe(true)
  })
})

describe('memory 编辑模型', () => {
  const target = { kind: 'memoryFile', path: '/notes/idea.md' } as const

  it('快照必须是完整形态', () => {
    const snap = {
      target,
      revision: 3,
      contentMarkdown: '# 想法',
      updatedAt: '2026-11-16T02:00:00.000Z',
    }
    expect(memoryEditSnapshotSchema.safeParse(snap).success).toBe(true)
  })

  it('编辑请求必须带 baseRevision（冲突检测的锚点）', () => {
    expect(
      memoryEditRequestSchema.safeParse({ target, baseRevision: 3, contentMarkdown: 'x' }).success,
    ).toBe(true)
    expect(memoryEditRequestSchema.safeParse({ target, contentMarkdown: 'x' }).success).toBe(false)
  })

  it('baseRevision 不能为负', () => {
    expect(
      memoryEditRequestSchema.safeParse({ target, baseRevision: -1, contentMarkdown: 'x' }).success,
    ).toBe(false)
  })

  it('编辑状态枚举对齐 Today', () => {
    for (const s of ['ok', 'not_allowed', 'revision_conflict', 'snapshot_expired', 'outcome_unknown', 'format_unsupported', 'too_large']) {
      expect(memoryEditStatusSchema.safeParse(s).success).toBe(true)
    }
    expect(memoryEditStatusSchema.safeParse('weird').success).toBe(false)
  })
})
