import { ok, fail } from '@pa/contract'
import type { BriefBatch, Card } from '@pa/contract'
import type { ChatMessage, MessagePart, SendMessageResponse } from '@pa/contract'
import type { MemoryEditSnapshot, MemoryTarget } from '@pa/contract'

/** mock 内存态（每个测试可 resetMockDb 恢复初始）。 */

const today = '2026-11-16'
// z.string().datetime() 默认只接受 Z 结尾的 UTC；用 UTC 格式避免校验失败
const now = '2026-11-16T03:12:18.000Z'

function card(kind: Card['kind'], title: string, dataRevision: number, data: Record<string, unknown>): Card {
  return {
    id: `${kind}-${title}`,
    kind,
    title,
    dataRevision,
    schemaVersion: 1,
    data,
  }
}

export function initialBatchCards(): Card[] {
  return [
    card('widget', '今日天气', 1, {
      summary: '晴，18°C',
      detail: '空气质量优，适合散步。',
    }),
    card('client_card', '待办清单', 1, {
      items: [
        { id: 't1', text: '回复邮件', done: false },
        { id: 't2', text: '买牛奶', done: true },
      ],
    }),
    card('navigation_card', '快捷入口', 1, {
      links: [
        { id: 'l1', label: '聊天', href: '/chat' },
        { id: 'l2', label: '记忆', href: '/memories' },
      ],
    }),
  ]
}

export const initialBatches: BriefBatch[] = [
  {
    batchId: 'batch-1',
    naturalDay: today,
    cards: initialBatchCards(),
    reachedAgeLimit: false,
    createdAt: now,
  },
  {
    batchId: 'batch-2',
    naturalDay: today,
    cards: [
      card('widget', '今日日程', 2, {
        summary: '2 个会议',
        detail: '14:00 周会 / 16:30 设计评审',
      }),
      card('client_card', '阅读清单', 3, {
        items: [
          { id: 'r1', text: 'React 19 发布说明', done: false },
          { id: 'r2', text: 'Tailwind v4 迁移指南', done: false },
        ],
      }),
    ],
    reachedAgeLimit: false,
    createdAt: now,
  },
  {
    batchId: 'batch-3',
    naturalDay: today,
    cards: [
      card('widget', '本周回顾', 1, {
        summary: '完成 12 项任务',
        detail: '产出 3 篇文档、修复 8 个问题。',
      }),
    ],
    reachedAgeLimit: true,
    createdAt: now,
  },
]

export interface MockConnector {
  id: string
  kind: 'calendar' | 'notes' | 'mail'
  name: string
  status: 'connected' | 'disconnected'
}

export const initialConnectors: MockConnector[] = [
  { id: 'calendar', kind: 'calendar', name: '日历', status: 'connected' },
  { id: 'notes', kind: 'notes', name: '笔记', status: 'disconnected' },
  { id: 'mail', kind: 'mail', name: '邮件', status: 'disconnected' },
]

export const initialMemoryTargets: MemoryTarget[] = [
  { kind: 'aboutUser' },
  { kind: 'memoryFile', path: '/memory/work' },
  { kind: 'memoryFile', path: '/memory/family' },
]

export const initialSnapshots: Record<string, MemoryEditSnapshot> = {
  aboutUser: {
    target: { kind: 'aboutUser' },
    revision: 3,
    contentMarkdown: '# 关于我\n\n- 住在上海\n- 喜欢 React 与咖啡\n',
    updatedAt: now,
  },
  '/memory/work': {
    target: { kind: 'memoryFile', path: '/memory/work' },
    revision: 7,
    contentMarkdown: '# 工作\n\n- 正在做 PA 项目\n- 下周交付 M4\n',
    updatedAt: now,
  },
  '/memory/family': {
    target: { kind: 'memoryFile', path: '/memory/family' },
    revision: 1,
    contentMarkdown: '# 家庭\n\n- 周末家庭聚餐\n',
    updatedAt: now,
  },
}

export interface MockDb {
  batches: BriefBatch[]
  connectors: MockConnector[]
  targets: MemoryTarget[]
  snapshots: Record<string, MemoryEditSnapshot>
  chatMessages: ChatMessage[]
  conversationId: string | null
  chatStreamCount: number
}

export function createMockDb(): MockDb {
  return {
    batches: initialBatches.map((b) => ({ ...b, cards: b.cards.map((c) => ({ ...c, data: { ...c.data } })) })),
    connectors: initialConnectors.map((c) => ({ ...c })),
    targets: initialMemoryTargets.map((t) => ({ ...t })),
    snapshots: Object.fromEntries(
      Object.entries(initialSnapshots).map(([k, v]) => [k, { ...v, target: { ...v.target }, contentMarkdown: v.contentMarkdown }]),
    ),
    chatMessages: [],
    conversationId: null,
    chatStreamCount: 0,
  }
}

/** 测试用：恢复初始 mock 状态。 */
export function resetMockDb(db: MockDb): void {
  const fresh = createMockDb()
  db.batches = fresh.batches
  db.connectors = fresh.connectors
  db.targets = fresh.targets
  db.snapshots = fresh.snapshots
  db.chatMessages = fresh.chatMessages
  db.conversationId = fresh.conversationId
  db.chatStreamCount = fresh.chatStreamCount
}

/** mock 聊天流事件（v1 假流：先出 delta 再出整条 message）。 */
export function chatStreamEvents(reqText: string): Array<{ type: string; [k: string]: unknown }> {
  const replyText = `已收到：${reqText}。这是 v1 mock 流式回复。`
  return [
    { type: 'text_delta', delta: '已' },
    { type: 'text_delta', delta: '收到' },
    { type: 'text_delta', delta: `：${reqText}。` },
    { type: 'text_delta', delta: '这是 v1 mock 流式回复。' },
    {
      type: 'message',
      part: {
        type: 'text',
        text: replyText,
      },
    },
    { type: 'done' },
  ]
}
