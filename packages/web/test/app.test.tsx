import type { ReactNode } from 'react'
import { describe, expect, it } from 'vitest'
import { screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { renderWithProviders } from './helpers.jsx'
import { App } from '../src/app/App.js'
import { ErrorBoundary } from '../src/app/ErrorBoundary.js'

describe('App 骨架', () => {
  it('渲染四个 Tab 导航，点击切换视图', async () => {
    const user = userEvent.setup()
    renderWithProviders(<App />)

    // 默认今日页：顶部问候语区（Today 壳）
    await waitFor(() => {
      expect(screen.getByRole('heading', { name: '你好' })).toBeInTheDocument()
    })
    expect(screen.getByRole('button', { name: '今天' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '聊天' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '记忆' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '连接应用' })).toBeInTheDocument()

    // 切到聊天
    await user.click(screen.getByRole('button', { name: '聊天' }))
    expect(screen.getByPlaceholderText('点击输入或按住说话…')).toBeInTheDocument()

    // 切到记忆
    await user.click(screen.getByRole('button', { name: '记忆' }))
    await waitFor(() => {
      expect(screen.getByRole('heading', { name: '记忆' })).toBeInTheDocument()
    })

    // 切到连接应用
    await user.click(screen.getByRole('button', { name: '连接应用' }))
    // Tab 按钮与页面标题都有「连接应用」，取页面主标题（等待加载完成）
    await waitFor(() => {
      expect(screen.getByRole('heading', { name: '连接应用' })).toBeInTheDocument()
    })

    // 回到今天
    await user.click(screen.getByRole('button', { name: '今天' }))
    await waitFor(() => {
      expect(screen.getByText('今日天气')).toBeInTheDocument()
    })
  })
})

describe('ErrorBoundary', () => {
  it('子树抛错时渲染错误面板，点重试后 React 重抛仍被捕获', async () => {
    const user = userEvent.setup()
    const Boom = (): ReactNode => {
      throw new Error('boom!')
    }

    renderWithProviders(
      <ErrorBoundary>
        <Boom />
      </ErrorBoundary>,
    )
    expect(screen.getByRole('alert')).toBeInTheDocument()
    expect(screen.getByText('boom!')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: '重试' }))
    // 重置后子树仍抛错 → 再次进入错误态
    expect(screen.getByRole('alert')).toBeInTheDocument()
  })
})
