/**
 * MockConnector 工厂 —— 不联网，模拟 calendar / notes / mail 三种 kind。
 * 返回确定性数据，供测试与开发期使用。
 *
 * 动作（execute）约定：
 *   calendar: 'list'（返回固定事件列表）
 *   notes:    'all'（返回固定笔记列表）
 *   mail:     'list'（返回固定邮件列表）
 */
import { BaseConnector, actionFailed } from './base.js'
import type { AuthorizeFn, Connector, ConnectorFactory } from './base.js'

/** Mock 事件。 */
export interface MockCalendarEvent {
  id: string
  title: string
  start: string
  end: string
}

/** Mock 笔记。 */
export interface MockNote {
  id: string
  title: string
  body: string
  updatedAt: string
}

/** Mock 邮件。 */
export interface MockMailMessage {
  id: string
  from: string
  subject: string
  receivedAt: string
}

/** Mock 数据表（确定性、可覆写）。 */
export interface MockData {
  calendarEvents: MockCalendarEvent[]
  notes: MockNote[]
  mailMessages: MockMailMessage[]
}

/** 默认确定性数据（固定时间戳，不依赖系统时间）。 */
export const DEFAULT_MOCK_DATA: MockData = {
  calendarEvents: [
    { id: 'evt-1', title: '晨会', start: '2026-01-05T09:00:00+08:00', end: '2026-01-05T09:30:00+08:00' },
    { id: 'evt-2', title: '代码评审', start: '2026-01-06T14:00:00+08:00', end: '2026-01-06T15:00:00+08:00' },
  ],
  notes: [
    { id: 'note-1', title: '周计划', body: '1) 完成 tools 包；2) 完成 connectors 包。', updatedAt: '2026-01-04T10:00:00+08:00' },
    { id: 'note-2', title: '灵感', body: '给 brief 加一个“每日一问”卡片。', updatedAt: '2026-01-04T18:30:00+08:00' },
  ],
  mailMessages: [
    { id: 'mail-1', from: 'alice@example.com', subject: '会议纪要', receivedAt: '2026-01-05T08:00:00+08:00' },
    { id: 'mail-2', from: 'bob@example.com', subject: '报销单已批', receivedAt: '2026-01-05T08:30:00+08:00' },
  ],
}

/** Mock 动作名。 */
export type MockActionName = 'list' | 'all'

/** Mock 连接器：授权流程与真实连接器一致，数据固定。 */
export class MockConnector extends BaseConnector {
  readonly #data: MockData

  constructor(kind: string, data: MockData = DEFAULT_MOCK_DATA) {
    super(kind)
    this.#data = data
  }

  /** Mock 授权：默认立即成功（不联网）；传 authorize 走真实流程；显式 null 表示无授权通道 → failed。 */
  override async connect(authorize?: AuthorizeFn | null): Promise<boolean> {
    if (authorize === null) {
      return super.connect(null)
    }
    if (authorize !== undefined) {
      return super.connect(authorize)
    }
    return super.connect(async () => ({
      ok: true,
      tokens: {
        accessToken: `mock-token-${this.kind}`,
        refreshToken: `mock-refresh-${this.kind}`,
      },
    }))
  }

  /** 按 kind 返回确定性数据。 */
  override async execute(action: MockActionName, ...args: unknown[]): Promise<unknown> {
    this.ensureConnected()

    switch (this.kind) {
      case 'calendar':
        if (action === 'list') {
          const opts = (args[0] ?? {}) as { from?: string; to?: string; limit?: number }
          let events = this.#data.calendarEvents
          if (typeof opts.from === 'string') {
            events = events.filter((e) => e.start >= opts.from!)
          }
          if (typeof opts.to === 'string') {
            events = events.filter((e) => e.start <= opts.to!)
          }
          if (typeof opts.limit === 'number') {
            events = events.slice(0, opts.limit)
          }
          return { events }
        }
        throw actionFailed('calendar 不支持该 mock 动作')
      case 'notes':
        if (action === 'all') return { notes: this.#data.notes }
        throw actionFailed('notes 不支持该 mock 动作')
      case 'mail':
        if (action === 'list') return { messages: this.#data.mailMessages }
        throw actionFailed('mail 不支持该 mock 动作')
      default:
        throw actionFailed(`未知 mock kind：${this.kind}`)
    }
  }
}

/** MockConnector 工厂。 */
export class MockConnectorFactory implements ConnectorFactory {
  readonly #data: MockData

  constructor(data: MockData = DEFAULT_MOCK_DATA) {
    this.#data = data
  }

  create(kind: string): Connector {
    return new MockConnector(kind, this.#data)
  }
}

/** 把三个 mock kind 注册进注册表。 */
export function registerMockConnectors(
  registry: { register(reg: { kind: string; factory: ConnectorFactory }): void },
  data?: MockData,
): void {
  const factory = new MockConnectorFactory(data)
  for (const kind of ['calendar', 'notes', 'mail']) {
    registry.register({ kind, factory })
  }
}
