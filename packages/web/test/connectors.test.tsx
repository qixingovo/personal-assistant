import { describe, expect, it } from 'vitest'
import { screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { ConnectorsView } from '../src/features/connectors/ConnectorsView.js'
import { renderWithProviders } from './helpers.jsx'

describe('ConnectorsView', () => {
  it('渲染三个连接器与状态', async () => {
    renderWithProviders(<ConnectorsView />)
    await waitFor(() => {
      expect(screen.getByText('日历')).toBeInTheDocument()
    })
    expect(screen.getByText('笔记')).toBeInTheDocument()
    expect(screen.getByText('邮件')).toBeInTheDocument()
    expect(screen.getByText('已连接')).toBeInTheDocument()
    expect(screen.getAllByText('需先连接')).toHaveLength(2)
  })

  it('连接/断开切换并即时刷新状态', async () => {
    const user = userEvent.setup()
    renderWithProviders(<ConnectorsView />)
    await waitFor(() => {
      expect(screen.getByText('笔记')).toBeInTheDocument()
    })

    // 笔记当前未连接 → 点「连接」
    const notesItem = screen.getByText('笔记').closest('li')
    expect(notesItem).not.toBeNull()
    const connectBtn = withinElement(notesItem as HTMLElement, '连接')
    await user.click(connectBtn)
    await waitFor(() => {
      expect(screen.getAllByText('已连接')).toHaveLength(2)
    })

    // 笔记已连接 → 点「断开连接」
    const connectedNotes = screen.getByText('笔记').closest('li')
    const disconnectBtn = withinElement(connectedNotes as HTMLElement, '断开连接')
    await user.click(disconnectBtn)
    await waitFor(() => {
      expect(screen.getAllByText('已连接')).toHaveLength(1)
    })
  })

  it('诚实标注离线缓存：jsdom 无 SW 时显示不可用提示', async () => {
    renderWithProviders(<ConnectorsView />)
    await waitFor(() => {
      expect(screen.getByText('连接应用')).toBeInTheDocument()
    })
    // jsdom 环境 navigator.serviceWorker 不存在 → 标注 SW 不可用
    expect(screen.getByText(/当前环境不支持 Service Worker/)).toBeInTheDocument()
  })
})

/** 在给定容器内按 role+name 找按钮。 */
function withinElement(container: HTMLElement, name: string): HTMLElement {
  const el = within(container).getByRole('button', { name })
  return el
}
