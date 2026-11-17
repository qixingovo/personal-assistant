import { describe, expect, it } from 'vitest'
import {
  ConnectorRegistry,
  ConnectorRegistryError,
  MockConnector,
  MockConnectorFactory,
  registerMockConnectors,
  DEFAULT_MOCK_DATA,
} from '../src/index.js'

describe('ConnectorRegistry', () => {
  it('register + list + get + create 正常流转', () => {
    const registry = new ConnectorRegistry()
    registry.register({ kind: 'calendar', factory: new MockConnectorFactory() })
    registry.register({ kind: 'notes', factory: new MockConnectorFactory() })
    registry.register({ kind: 'mail', factory: new MockConnectorFactory() })

    expect(registry.size).toBe(3)
    expect(registry.list()).toEqual(['calendar', 'notes', 'mail'])
    expect(registry.has('calendar')).toBe(true)
    expect(registry.get('notes')).toBeInstanceOf(MockConnectorFactory)

    const connector = registry.create('calendar')
    expect(connector).toBeInstanceOf(MockConnector)
    expect(connector.kind).toBe('calendar')
  })

  it('list 返回冻结副本', () => {
    const registry = new ConnectorRegistry()
    registry.register({ kind: 'mail', factory: new MockConnectorFactory() })
    const listed = registry.list()
    expect(Object.isFrozen(listed)).toBe(true)
  })

  it('kind 重复注册被拒', () => {
    const registry = new ConnectorRegistry()
    registry.register({ kind: 'mail', factory: new MockConnectorFactory() })
    expect(() =>
      registry.register({ kind: 'mail', factory: new MockConnectorFactory() }),
    ).toThrow(ConnectorRegistryError)
  })

  it('空 kind / 缺工厂被拒', () => {
    const registry = new ConnectorRegistry()
    expect(() =>
      registry.register({
        // @ts-expect-error 故意空 kind
        kind: '',
        factory: new MockConnectorFactory(),
      }),
    ).toThrow(ConnectorRegistryError)
    expect(() =>
      registry.register({
        kind: 'x',
        // @ts-expect-error 故意缺工厂
        factory: undefined,
      }),
    ).toThrow(ConnectorRegistryError)
  })

  it('create 未注册 kind 抛错', () => {
    const registry = new ConnectorRegistry()
    expect(() => registry.create('slack')).toThrow(ConnectorRegistryError)
  })
})

describe('MockConnector 数据', () => {
  it('确定性数据：calendar.list 返回固定事件', async () => {
    const connector = new MockConnector('calendar')
    await connector.connect()
    const result = (await connector.execute('list')) as { events: unknown[] }
    expect(result.events).toEqual(DEFAULT_MOCK_DATA.calendarEvents)
  })

  it('notes.all / mail.list 返回固定数据', async () => {
    const notes = new MockConnector('notes')
    await notes.connect()
    const noteResult = (await notes.execute('all')) as { notes: unknown[] }
    expect(noteResult.notes).toEqual(DEFAULT_MOCK_DATA.notes)

    const mail = new MockConnector('mail')
    await mail.connect()
    const mailResult = (await mail.execute('list')) as { messages: unknown[] }
    expect(mailResult.messages).toEqual(DEFAULT_MOCK_DATA.mailMessages)
  })

  it('calendar.list 支持 from/to/limit 过滤', async () => {
    const connector = new MockConnector('calendar')
    await connector.connect()
    const filtered = (await connector.execute('list', { from: '2026-01-06T00:00:00+08:00', limit: 1 })) as {
      events: unknown[]
    }
    expect(filtered.events).toHaveLength(1)
    expect((filtered.events[0] as { id: string }).id).toBe('evt-2')
  })

  it('未连接时 execute 抛 not_connected', async () => {
    const connector = new MockConnector('calendar')
    await expect(connector.execute('list')).rejects.toMatchObject({
      code: 'connector.not_connected',
    })
  })
})
