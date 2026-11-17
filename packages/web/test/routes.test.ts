import { describe, expect, it } from 'vitest'
import { tabFromPath, pathFromTab, isTabKey } from '../src/app/routes.js'

describe('routes', () => {
  it('路径映射到 Tab', () => {
    expect(tabFromPath('/')).toBe('today')
    expect(tabFromPath('/today')).toBe('today')
    expect(tabFromPath('/chat')).toBe('chat')
    expect(tabFromPath('/memories')).toBe('memories')
    expect(tabFromPath('/connectors')).toBe('connectors')
  })

  it('未知路径回退 today', () => {
    expect(tabFromPath('/nope')).toBe('today')
  })

  it('Tab 映射回路径', () => {
    expect(pathFromTab('today')).toBe('/today')
    expect(pathFromTab('chat')).toBe('/chat')
    expect(pathFromTab('memories')).toBe('/memories')
    expect(pathFromTab('connectors')).toBe('/connectors')
  })

  it('isTabKey 判等', () => {
    expect(isTabKey('chat')).toBe(true)
    expect(isTabKey('bogus')).toBe(false)
  })
})
