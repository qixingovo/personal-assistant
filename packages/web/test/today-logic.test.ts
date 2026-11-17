import { describe, expect, it } from 'vitest'
import { computeNewerRevisions } from '../src/features/today/TodayView.js'
import type { Card } from '@pa/contract'

function card(id: string, dataRevision: number): Card {
  return {
    id,
    kind: 'widget',
    title: id,
    dataRevision,
    schemaVersion: 1,
    data: {},
  }
}

describe('computeNewerRevisions', () => {
  it('后批次同 id 更高 revision 时标记该卡片旧版本为「有更新」', () => {
    const cards = [
      card('w1', 1), // 旧版本
      card('w1', 2), // 新版本（同一 id 出现在后批次）
      card('w2', 1),
    ]
    const map = computeNewerRevisions(cards)
    expect(map.get('w1')).toBe(true)
    expect(map.get('w2')).toBeUndefined()
  })

  it('同一 id 只有一份时无标记', () => {
    const map = computeNewerRevisions([card('w1', 3)])
    expect(map.get('w1')).toBeUndefined()
  })

  it('空输入返回空表', () => {
    expect(computeNewerRevisions([]).size).toBe(0)
  })
})
