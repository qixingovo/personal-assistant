import { describe, expect, it } from 'vitest'
import { PA_ERROR_CODES } from '@pa/contract'
import {
  BaseConnector,
  ConnectorRegistry,
  MockConnector,
  ConnectorError,
  actionFailed,
  oauthUnavailable,
  notConnected,
  registerMockConnectors,
} from '../src/index.js'

describe('OAuth 状态机', () => {
  it('idle → authorizing → connected', async () => {
    const connector = new MockConnector('calendar')
    expect(connector.state).toBe('idle')
    expect(connector.isConnected()).toBe(false)

    const ok = await connector.connect()
    expect(ok).toBe(true)
    expect(connector.state).toBe('connected')
    expect(connector.isConnected()).toBe(true)
  })

  it('授权失败 → failed，可重新授权回 connected', async () => {
    const connector = new MockConnector('calendar')
    const ok1 = await connector.connect(async () => ({ ok: false }))
    expect(ok1).toBe(false)
    expect(connector.state).toBe('failed')
    expect(connector.isConnected()).toBe(false)

    const ok2 = await connector.connect()
    expect(ok2).toBe(true)
    expect(connector.state).toBe('connected')
  })

  it('授权通道报错 → failed（不抛给调用方）', async () => {
    const connector = new MockConnector('calendar')
    const ok = await connector.connect(async () => {
      throw new Error('network down')
    })
    expect(ok).toBe(false)
    expect(connector.state).toBe('failed')
  })

  it('authorize 为 null → failed（oauth 通道不可用）', async () => {
    const connector = new MockConnector('calendar')
    const ok = await connector.connect(null)
    expect(ok).toBe(false)
    expect(connector.state).toBe('failed')
  })

  it('authorize 未返回 tokens → failed', async () => {
    const connector = new MockConnector('calendar')
    const ok = await connector.connect(async () => ({ ok: true }))
    expect(ok).toBe(false)
    expect(connector.state).toBe('failed')
  })

  it('disconnect → idle 且清令牌', async () => {
    const connector = new MockConnector('calendar')
    await connector.connect()
    expect(connector.tokens.accessToken).toBe('mock-token-calendar')
    connector.disconnect()
    expect(connector.state).toBe('idle')
    expect(connector.isConnected()).toBe(false)
    expect(connector.tokens.accessToken).toBeNull()
  })

  it('cancelAuthorization：authorizing → idle', async () => {
    const connector = new MockConnector('calendar')
    let release: (() => void) | undefined
    const pending = connector.connect(
      () =>
        new Promise<{ ok: boolean }>((resolve) => {
          release = () => resolve({ ok: true })
        }),
    )
    expect(connector.state).toBe('authorizing')
    connector.cancelAuthorization()
    expect(connector.state).toBe('idle')
    release?.()
    await pending
  })

  it('授权中再次 connect → action_failed', async () => {
    const connector = new MockConnector('calendar')
    let release: (() => void) | undefined
    const pending = connector.connect(
      () =>
        new Promise<{ ok: boolean }>((resolve) => {
          release = () => resolve({ ok: true })
        }),
    )
    await expect(connector.connect()).rejects.toMatchObject({
      code: PA_ERROR_CODES.connector.actionFailed,
    })
    release?.()
    await pending
  })
})

describe('refreshToken', () => {
  it('未连接 → not_connected', async () => {
    const connector = new MockConnector('calendar')
    await expect(connector.refreshToken()).rejects.toMatchObject({
      code: PA_ERROR_CODES.connector.notConnected,
    })
  })

  it('无 refresh token → action_failed', async () => {
    const connector = new MockConnector('calendar')
    await connector.connect(async () => ({
      ok: true,
      tokens: { accessToken: 'at-only' },
    }))
    await expect(connector.refreshToken()).rejects.toMatchObject({
      code: PA_ERROR_CODES.connector.actionFailed,
    })
  })

  it('刷新失败 → expired', async () => {
    const connector = new MockConnector('calendar')
    await connector.connect()
    const ok = await connector.refreshToken()
    expect(ok).toBe(false)
    expect(connector.state).toBe('expired')
    expect(connector.isConnected()).toBe(false)
  })

  it('刷新成功 → 保持 connected（子类覆写 performTokenRefresh）', async () => {
    class RefreshingConnector extends MockConnector {
      protected override async performTokenRefresh(): Promise<boolean> {
        return true
      }
    }
    const connector = new RefreshingConnector('calendar')
    await connector.connect()
    const ok = await connector.refreshToken()
    expect(ok).toBe(true)
    expect(connector.state).toBe('connected')
  })

  it('expired 后可 disconnect 回 idle 再重连', async () => {
    const connector = new MockConnector('calendar')
    await connector.connect()
    await connector.refreshToken() // 失败 → expired
    expect(connector.state).toBe('expired')
    connector.disconnect()
    expect(connector.state).toBe('idle')
    await connector.connect()
    expect(connector.state).toBe('connected')
  })
})

describe('令牌过期（注入时钟）', () => {
  it('expiresAt 过去 → 视为令牌过期（isTokenExpired 可测）', async () => {
    class ProbeConnector extends MockConnector {
      isExpired(): boolean {
        return this.isTokenExpired()
      }
    }
    let now = 1_000
    const probe = new ProbeConnector('calendar')
    probe.setClock(() => now)
    await probe.connect(async () => ({
      ok: true,
      tokens: { accessToken: 'at', refreshToken: 'rt', expiresAt: 2_000 },
    }))
    expect(probe.isExpired()).toBe(false)
    now = 2_500
    expect(probe.isExpired()).toBe(true)
  })
})

describe('错误工厂', () => {
  it('错误码对齐 PA_ERROR_CODES.connector', () => {
    expect(actionFailed('x').code).toBe(PA_ERROR_CODES.connector.actionFailed)
    expect(oauthUnavailable('x').code).toBe(PA_ERROR_CODES.connector.oauthUnavailable)
    expect(notConnected('calendar').code).toBe(PA_ERROR_CODES.connector.notConnected)
    expect(notConnected('calendar').message).toContain('calendar')
    expect(new ConnectorError('custom.code', 'msg').code).toBe('custom.code')
  })
})

describe('BaseConnector 令牌门禁', () => {
  it('tokenNeeded=false 的连接器不需要令牌即可 connected', async () => {
    class TokenlessConnector extends BaseConnector {
      protected override tokenNeeded(): boolean {
        return false
      }
    }
    const connector = new TokenlessConnector('tokenless')
    const ok = await connector.connect(async () => ({ ok: true }))
    expect(ok).toBe(true)
    expect(connector.state).toBe('connected')
    expect(connector.tokens.accessToken).toBeNull()
  })

  it('未连接时 execute → not_connected；已连接未实现动作 → action_failed', async () => {
    const connector = new BaseConnector('base')
    await expect(connector.execute('list')).rejects.toMatchObject({
      code: PA_ERROR_CODES.connector.notConnected,
    })
    await connector.connect(async () => ({
      ok: true,
      tokens: { accessToken: 'at', refreshToken: 'rt' },
    }))
    await expect(connector.execute('list')).rejects.toMatchObject({
      code: PA_ERROR_CODES.connector.actionFailed,
    })
  })
})

describe('registerMockConnectors', () => {
  it('批量注册三个 mock kind', () => {
    const registry = new ConnectorRegistry()
    registerMockConnectors(registry)
    expect(registry.list()).toEqual(['calendar', 'notes', 'mail'])
    const calendar = registry.create('calendar')
    expect(calendar.kind).toBe('calendar')
  })
})
