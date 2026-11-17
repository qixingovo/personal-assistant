import { describe, expect, it } from 'vitest'
import { offlineCacheAvailable, isSecureContext, isSwSupported } from '../src/pwa/register-sw.js'

describe('register-sw 环境探测', () => {
  it('jsdom 无 serviceWorker：SW 不支持 → 离线缓存不可用', () => {
    expect(isSwSupported()).toBe(false)
    expect(offlineCacheAvailable()).toBe(false)
  })

  it('isSecureContext 在 jsdom 默认是 false（http LAN 场景）', () => {
    expect(isSecureContext()).toBe(false)
  })
})
