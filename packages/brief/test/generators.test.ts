/**
 * 今日卡片生成器测试。
 * 重点：卡片必须由真实数据驱动，且同一天重复生成不产生重复卡。
 */
import { describe, expect, it } from 'vitest'
import { openDb } from '@pa/db'
import type { MemoryTarget } from '@pa/contract'
import { BriefService } from '../src/service.js'
import { generateCards, cardIdFor } from '../src/generators.js'
import type { CardGenInput } from '../src/generators.js'

const FIXED_NOW = (): Date => new Date('2026-11-16T00:00:00.000Z')

const ABOUT_USER: MemoryTarget = { kind: 'aboutUser' }

function hit(target: MemoryTarget, snippet: string, updatedAt: string) {
  return { target, snippet, score: 1, updatedAt }
}

describe('generateCards', () => {
  it('空输入 → 不产生任何卡（不造占位卡）', () => {
    const cards = generateCards({ naturalDay: '2026-11-16' })
    expect(cards).toEqual([])
  })

  it('有记忆目标 → 产出记忆概览卡，数字来自真实数据', () => {
    const cards = generateCards({
      naturalDay: '2026-11-16',
      memoryTargets: [ABOUT_USER, { kind: 'memoryFile', path: '/projects/pa.md' }],
    })
    const overview = cards.find((c) => c.widgetId === 'memory.overview')
    expect(overview).toBeDefined()
    expect(overview?.data.total).toBe(2)
    expect(overview?.data.aboutUser).toBe(1)
    expect(overview?.data.files).toBe(1)
    expect(String(overview?.data.caption)).toContain('共 2 条记忆')
  })

  it('记忆命中 → 记忆回顾卡最多展示 3 条', () => {
    const input: CardGenInput = {
      naturalDay: '2026-11-16',
      recentMemories: [
        hit(ABOUT_USER, '我喝咖啡不加糖', '2026-11-16T01:00:00.000Z'),
        hit(ABOUT_USER, '我用 Windows', '2026-11-16T00:30:00.000Z'),
        hit(ABOUT_USER, '我早上七点起', '2026-11-16T00:20:00.000Z'),
        hit(ABOUT_USER, '第四条应该被丢掉', '2026-11-16T00:10:00.000Z'),
      ],
    }
    const cards = generateCards(input)
    const recall = cards.find((c) => c.widgetId === 'memory.recall')
    const items = recall?.data.items as Array<{ name: string; snippet: string }>
    expect(items).toHaveLength(3)
    expect(items[0]?.snippet).toBe('我喝咖啡不加糖')
    expect(items[0]?.name).toBe('关于我')
  })

  it('长文本被截断，不把卡片撑爆', () => {
    const long = '很长的一段话'.repeat(100)
    const cards = generateCards({
      naturalDay: '2026-11-16',
      recentMemories: [hit(ABOUT_USER, long, '2026-11-16T01:00:00.000Z')],
    })
    const recall = cards.find((c) => c.widgetId === 'memory.recall')
    const items = recall?.data.items as Array<{ snippet: string }>
    expect(items[0]?.snippet.length).toBeLessThanOrEqual(81) // 80 + 省略号
    expect(items[0]?.snippet.endsWith('…')).toBe(true)
  })

  it('计划步骤 → 计划卡，seq 从 0 连续', () => {
    const cards = generateCards({
      naturalDay: '2026-11-16',
      plannedSteps: ['读懂需求', '查记忆', '给建议'],
    })
    const plan = cards.find((c) => c.widgetId === 'plan.steps')
    const steps = plan?.data.steps as Array<{ seq: number; title: string }>
    expect(steps.map((s) => s.seq)).toEqual([0, 1, 2])
    expect(steps[0]?.title).toBe('读懂需求')
  })

  it('对话消息 → 对话摘要卡只取最后 3 条，但记录总数', () => {
    const cards = generateCards({
      naturalDay: '2026-11-16',
      recentMessages: ['一', '二', '三', '四', '五'],
    })
    const conv = cards.find((c) => c.widgetId === 'chat.recent')
    expect(conv?.data.items).toEqual(['三', '四', '五'])
    expect(conv?.data.count).toBe(5)
  })

  it('同一自然日同一槽位 → 卡片 id 稳定（幂等）', () => {
    expect(cardIdFor('2026-11-16', 'memory-overview')).toBe(cardIdFor('2026-11-16', 'memory-overview'))
    expect(cardIdFor('2026-11-16', 'a')).not.toBe(cardIdFor('2026-11-17', 'a'))
  })

  it('纯标点消息（如输入法失败的 "??"）不进对话摘要卡', () => {
    const cards = generateCards({
      naturalDay: '2026-11-16',
      recentMessages: ['你好', '??', '在的'],
    })
    const conv = cards.find((c) => c.widgetId === 'chat.recent')
    expect(conv?.data.items).toEqual(['你好', '在的'])
    expect(conv?.data.count).toBe(2)
  })

  it('重复消息在对话摘要卡里只出现一次', () => {
    const cards = generateCards({
      naturalDay: '2026-11-16',
      recentMessages: ['同一句', '另一句', '同一句'],
    })
    const conv = cards.find((c) => c.widgetId === 'chat.recent')
    expect(conv?.data.items).toEqual(['同一句', '另一句'])
    // count 记录的是有效消息总数（去重前）
    expect(conv?.data.count).toBe(3)
  })

  it('全是噪声消息时不生成对话摘要卡', () => {
    const cards = generateCards({
      naturalDay: '2026-11-16',
      recentMessages: ['??', '  ', '！？'],
    })
    expect(cards.find((c) => c.widgetId === 'chat.recent')).toBeUndefined()
  })

  it('全部规则都有数据 → 四张卡按固定顺序排列', () => {
    const cards = generateCards({
      naturalDay: '2026-11-16',
      plannedSteps: ['一步'],
      recentMemories: [hit(ABOUT_USER, '片段', '2026-11-16T01:00:00.000Z')],
      memoryTargets: [ABOUT_USER],
      recentMessages: ['你好'],
    })
    expect(cards.map((c) => c.widgetId)).toEqual([
      'plan.steps',
      'memory.recall',
      'memory.overview',
      'chat.recent',
    ])
  })
})

describe('BriefService + cardSource：真实数据驱动批次', () => {
  function makeService(source: () => Partial<CardGenInput>): BriefService {
    const db = openDb({ path: ':memory:' })
    return new BriefService(db, { now: FIXED_NOW, cardSource: source })
  }

  it('cardSource 提供数据 → 批次里真的有卡片', async () => {
    const svc = makeService(() => ({ memoryTargets: [ABOUT_USER] }))
    svc.createBrief({
      id: 'brief-1',
      templateId: 'morning_brief',
      name: '晨间简报',
      enabled: true,
      schedule: { cadence: 'daily', time: '08:00', timezone: 'Asia/Shanghai' },
      scheduleDisplayText: '每天 08:00（Asia/Shanghai）',
      capabilities: { toggle: true, schedule: true, contentPreference: true },
    })

    const env = await svc.buildBatchForDay('2026-11-16')
    expect(env.success).toBe(true)
    expect(env.data?.cards.length).toBeGreaterThan(0)
    expect(env.data?.cards[0]?.widgetId).toBe('memory.overview')
  })

  it('重复调用不产生重复卡片（同 id 跳过）', async () => {
    const svc = makeService(() => ({ memoryTargets: [ABOUT_USER] }))
    await svc.buildBatchForDay('2026-11-16')
    const first = svc.listCards()
    const countAfterFirst = first.data?.length ?? 0

    await svc.buildBatchForDay('2026-11-16')
    const second = svc.listCards()
    expect(second.data?.length).toBe(countAfterFirst)
  })

  it('已存在同 id 卡片不被覆盖（保护用户编辑）', async () => {
    const svc = makeService(() => ({ memoryTargets: [ABOUT_USER] }))
    await svc.buildBatchForDay('2026-11-16')

    const cardId = cardIdFor('2026-11-16', 'memory-overview')
    const before = svc.getCard(cardId)
    expect(before.success).toBe(true)

    // 用户改过卡片
    svc.updateCard(cardId, { total: 99, aboutUser: 99, files: 0, caption: '用户改过' })

    // 再次生成不应抹掉用户改动
    await svc.buildBatchForDay('2026-11-16')
    const after = svc.getCard(cardId)
    expect(after.data?.data.caption).toBe('用户改过')
    expect(after.data?.dataRevision).toBe((before.data?.dataRevision ?? 0) + 1)
  })

  it('cardSource 异步也能正常工作', async () => {
    const svc = makeService(async () => {
      await Promise.resolve()
      return { plannedSteps: ['异步步骤'] }
    })
    const env = await svc.buildBatchForDay('2026-11-16')
    expect(env.data?.cards[0]?.widgetId).toBe('plan.steps')
  })
})
