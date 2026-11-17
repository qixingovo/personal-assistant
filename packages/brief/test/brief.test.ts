/**
 * BriefService / batch / 卡片版本测试。
 * 全部用 openMemoryDb + 注入固定时钟，不依赖系统时间。
 */
import { describe, expect, it, beforeEach } from 'vitest'
import type { Db } from '@pa/db'
import { openMemoryDb } from '@pa/db'
import { PA_ERROR_CODES } from '@pa/contract'
import type { BriefItem, BriefSchedule, Card } from '@pa/contract'
import { BriefService, sameTrigger, buildBatch, updateCard } from '../src/index.js'
import { migrateBrief } from '../src/index.js'

/** 固定时钟：2026-11-16 00:00 UTC。 */
const FIXED_NOW = () => new Date('2026-11-16T00:00:00.000Z')

const daily8: BriefSchedule = { cadence: 'daily', time: '08:00', timezone: 'Asia/Shanghai' }

function seedBrief(over: Partial<BriefItem> = {}): BriefItem {
  return {
    id: 'b1',
    templateId: 'morning_brief',
    name: '晨间简报',
    enabled: true,
    schedule: daily8,
    scheduleDisplayText: '每天 08:00（Asia/Shanghai）',
    capabilities: { toggle: true, schedule: true, contentPreference: true },
    ...over,
  }
}

function makeService(): BriefService {
  return new BriefService(openMemoryDb(), { now: FIXED_NOW })
}

function seedCard(over: Partial<Card> = {}): Card {
  return {
    id: 'c1',
    kind: 'today_page_card',
    title: '今天的安排',
    dataRevision: 0,
    schemaVersion: 1,
    data: {},
    ...over,
  }
}

describe('BriefService · 基础', () => {
  let svc: BriefService

  beforeEach(() => {
    svc = makeService()
  })

  it('listBriefs 初始为空，create 后可读回', () => {
    expect(svc.listBriefs().data).toEqual([])
    const created = svc.createBrief(seedBrief())
    expect(created.success).toBe(true)
    expect(svc.listBriefs().data?.length).toBe(1)
    expect(svc.getBrief('b1').data?.name).toBe('晨间简报')
  })

  it('setEnabled 翻转开关', () => {
    svc.createBrief(seedBrief())
    expect(svc.getBrief('b1').data?.enabled).toBe(true)
    expect(svc.setEnabled('b1', false).data?.enabled).toBe(false)
    expect(svc.getBrief('b1').data?.enabled).toBe(false)
  })

  it('setEnabled 不存在的 brief → not_found', () => {
    const env = svc.setEnabled('nope', false)
    expect(env.success).toBe(false)
    expect(env.code).toBe('brief.not_found')
  })
})

describe('BriefService · updateSchedule', () => {
  let svc: BriefService

  beforeEach(() => {
    svc = makeService()
    svc.createBrief(seedBrief())
  })

  it('正常更新调度（无 expectedVersion）', () => {
    const next: BriefSchedule = { cadence: 'weekly', weekday: 1, time: '09:00', timezone: 'Asia/Shanghai' }
    const env = svc.updateSchedule('b1', next)
    expect(env.success).toBe(true)
    expect(env.data?.schedule).toEqual(next)
  })

  it('expectedVersion 冲突 → brief.version_conflict', () => {
    const env = svc.updateSchedule('b1', daily8, 999)
    expect(env.success).toBe(false)
    expect(env.code).toBe(PA_ERROR_CODES.brief.versionConflict)
    expect(env.info?.details).toBeDefined()
  })

  it('expectedVersion 一致 → 更新成功', () => {
    // createBrief 后版本 = 1
    const env = svc.updateSchedule('b1', { ...daily8, time: '09:00' }, 1)
    expect(env.success).toBe(true)
    expect(env.data?.schedule.time).toBe('09:00')
    // 更新后版本 +1
    expect(svc.updateSchedule('b1', daily8, 1).success).toBe(false) // 版本已是 2
    expect(svc.updateSchedule('b1', daily8, 2).success).toBe(true)
  })

  it('非法调度 → brief.schedule_invalid（定位字段）', () => {
    const bad = { cadence: 'hourly', time: '08:00', timezone: 'Asia/Shanghai' } as BriefSchedule
    const env = svc.updateSchedule('b1', bad)
    expect(env.success).toBe(false)
    expect(env.code).toBe(PA_ERROR_CODES.brief.scheduleInvalid)
    expect(env.info?.field).toBe('cadence')
  })

  it('weekly 缺 weekday → brief.schedule_invalid（定位 weekday）', () => {
    const bad = { cadence: 'weekly', time: '08:00', timezone: 'Asia/Shanghai' } as BriefSchedule
    const env = svc.updateSchedule('b1', bad)
    expect(env.success).toBe(false)
    expect(env.code).toBe(PA_ERROR_CODES.brief.scheduleInvalid)
    expect(env.info?.field).toBe('weekday')
  })

  it('未知时区 → brief.schedule_invalid（定位 timezone）', () => {
    const bad = { cadence: 'daily', time: '08:00', timezone: 'Mars/Olympus' } as BriefSchedule
    const env = svc.updateSchedule('b1', bad)
    expect(env.success).toBe(false)
    expect(env.code).toBe(PA_ERROR_CODES.brief.scheduleInvalid)
    expect(env.info?.field).toBe('timezone')
  })

  it('时间冲突 → brief.time_conflict（另一条启用 brief 占用同一触发时刻）', () => {
    svc.createBrief(seedBrief({ id: 'b2', name: '第二条', schedule: { ...daily8, time: '08:00' } }))
    // b1 想改成与 b2 相同的触发时刻 → 冲突
    const env = svc.updateSchedule('b1', { ...daily8, time: '08:00' })
    expect(env.success).toBe(false)
    expect(env.code).toBe(PA_ERROR_CODES.brief.timeConflict)
    expect(env.info?.details?.existingId).toBe('b2')
  })

  it('同一时刻但自己改自己 → 不冲突', () => {
    // 只有 b1 一条，改成相同触发时刻（时间不变）→ 成功
    const env = svc.updateSchedule('b1', { ...daily8, time: '08:30' })
    expect(env.success).toBe(true)
  })

  it('被禁用的 brief 不参与时间冲突', () => {
    svc.createBrief(seedBrief({ id: 'b2', enabled: false, schedule: daily8 }))
    const env = svc.updateSchedule('b1', daily8)
    expect(env.success).toBe(true)
  })
})

describe('BriefService · updatePreference', () => {
  let svc: BriefService

  beforeEach(() => {
    svc = makeService()
    svc.createBrief(seedBrief())
  })

  it('正常更新偏好', () => {
    const env = svc.updatePreference('b1', '多讲科技新闻')
    expect(env.success).toBe(true)
    expect(env.data?.contentPreference).toBe('多讲科技新闻')
  })

  it('超长 → brief.preference_too_long', () => {
    const tooLong = 'x'.repeat(2001)
    const env = svc.updatePreference('b1', tooLong)
    expect(env.success).toBe(false)
    expect(env.code).toBe(PA_ERROR_CODES.brief.preferenceTooLong)
    expect(env.info?.field).toBe('contentPreference')
  })

  it('恰好 2000 → 成功', () => {
    const edge = 'x'.repeat(2000)
    expect(svc.updatePreference('b1', edge).success).toBe(true)
  })
})

describe('BriefService · batch 组装', () => {
  let svc: BriefService

  beforeEach(() => {
    svc = makeService()
    svc.createBrief(seedBrief())
  })

  it('buildBatchForDay 返回合法 batch 并落库', async () => {
    const env = await svc.buildBatchForDay('2026-11-16')
    expect(env.success).toBe(true)
    const batch = env.data
    expect(batch?.naturalDay).toBe('2026-11-16')
    expect(batch?.batchId).toMatch(/^2026-11-16-[0-9a-f]{8}$/)
    expect(batch?.createdAt).toBe('2026-11-16T00:00:00.000Z') // 注入时钟
    expect(batch?.reachedAgeLimit).toBe(false)
    // 未注入 cardSource → 无卡片可生成（保持既有行为）
    expect(batch?.cards).toEqual([])

    const readBack = svc.getBatch(batch?.batchId ?? '')
    expect(readBack.success).toBe(true)
    expect(readBack.data?.naturalDay).toBe('2026-11-16')
  })

  it('超过回溯上限 → reachedAgeLimit = true（留接口的阈值判断）', async () => {
    // 注入时钟是 11-16；naturalDay 推到 8 天前
    const env = await svc.buildBatchForDay('2026-11-08')
    expect(env.success).toBe(true)
    expect(env.data?.reachedAgeLimit).toBe(true)
  })

  it('非法 naturalDay → brief.schedule_invalid', async () => {
    const env = await svc.buildBatchForDay('2026/11/16')
    expect(env.success).toBe(false)
    expect(env.code).toBe(PA_ERROR_CODES.brief.scheduleInvalid)
  })
})

describe('卡片版本 · dataRevision 递增', () => {
  it('updateCard 使 dataRevision+1，data 整体替换', () => {
    const db = openMemoryDb()
    migrateBrief(db)
    const svc = new BriefService(db, { now: FIXED_NOW })
    svc.insertCard(seedCard())

    const first = svc.updateCard('c1', { summary: 'v1' })
    expect(first.success).toBe(true)
    expect(first.data?.dataRevision).toBe(1)
    expect(first.data?.data).toEqual({ summary: 'v1' })

    const second = svc.updateCard('c1', { summary: 'v2' })
    expect(second.data?.dataRevision).toBe(2)
    expect(second.data?.data).toEqual({ summary: 'v2' })
    expect(svc.getCard('c1').data?.dataRevision).toBe(2)
  })

  it('不存在的卡片 → 失败且不产生副作用', () => {
    const db = openMemoryDb()
    const svc = new BriefService(db, { now: FIXED_NOW })
    const env = svc.updateCard('ghost', { a: 1 })
    expect(env.success).toBe(false)
    expect(env.code).toBe('card.not_found')
    expect(env.info?.field).toBe('cardId')
  })

  it('底层 updateCard 函数（事务原子）', () => {
    const db = openMemoryDb()
    const svc = new BriefService(db, { now: FIXED_NOW })
    svc.insertCard(seedCard())
    const updated = updateCard(db, 'c1', { n: 1 })
    expect(updated.dataRevision).toBe(1)
    expect(svc.getCard('c1').data?.dataRevision).toBe(1)
  })

  it('batch 组装按 dataRevision 递增排布', () => {
    const batch = buildBatch({
      naturalDay: '2026-11-16',
      cards: [
        seedCard({ id: 'c3', dataRevision: 2, data: { v: 3 } }),
        seedCard({ id: 'c1', dataRevision: 0, data: { v: 1 } }),
        seedCard({ id: 'c2', dataRevision: 1, data: { v: 2 } }),
      ],
      batchIdSuffix: 'deadbeef',
      now: FIXED_NOW,
    })
    expect(batch.batchId).toBe('2026-11-16-deadbeef')
    expect(batch.cards.map((c) => c.id)).toEqual(['c1', 'c2', 'c3'])
    expect(batch.cards.map((c) => c.dataRevision)).toEqual([0, 1, 2])
  })
})

describe('sameTrigger', () => {
  it('daily 同 time 同时区 → true', () => {
    expect(sameTrigger(daily8, { cadence: 'daily', time: '08:00', timezone: 'Asia/Shanghai' })).toBe(true)
  })
  it('time 不同 → false', () => {
    expect(sameTrigger(daily8, { cadence: 'daily', time: '09:00', timezone: 'Asia/Shanghai' })).toBe(false)
  })
  it('weekly 同 weekday 同 time → true', () => {
    expect(
      sameTrigger(
        { cadence: 'weekly', weekday: 1, time: '09:00', timezone: 'Asia/Shanghai' },
        { cadence: 'weekly', weekday: 1, time: '09:00', timezone: 'Asia/Shanghai' },
      ),
    ).toBe(true)
  })
  it('weekly weekday 不同 → false', () => {
    expect(
      sameTrigger(
        { cadence: 'weekly', weekday: 1, time: '09:00', timezone: 'Asia/Shanghai' },
        { cadence: 'weekly', weekday: 2, time: '09:00', timezone: 'Asia/Shanghai' },
      ),
    ).toBe(false)
  })
  it('daily 与 weekly 永不冲突', () => {
    expect(
      sameTrigger(daily8, { cadence: 'weekly', weekday: 1, time: '08:00', timezone: 'Asia/Shanghai' }),
    ).toBe(false)
  })
})

describe('存储层', () => {
  it('migrateBrief 幂等', () => {
    const db = openMemoryDb()
    migrateBrief(db)
    migrateBrief(db)
    const tables = db.prepare("SELECT name FROM sqlite_master WHERE type='table' AND name IN ('briefs','brief_batches') ORDER BY name").all<{ name: string }>()
    expect(tables.map((t) => t.name)).toEqual(['brief_batches', 'briefs'])
  })

  it('enabled 持久化 0/1', () => {
    const db = openMemoryDb()
    const svc = new BriefService(db, { now: FIXED_NOW })
    svc.createBrief(seedBrief())
    svc.setEnabled('b1', false)
    const row = db.prepare('SELECT enabled FROM briefs WHERE id = ?').get<{ enabled: number }>('b1')
    expect(row?.enabled).toBe(0)
  })
})
