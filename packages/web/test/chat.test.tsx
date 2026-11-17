import { describe, expect, it } from 'vitest'
import { screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MessagePartView } from '../src/features/chat/MessagePartView.js'
import { renderWithProviders } from './helpers.jsx'
import { ChatView } from '../src/features/chat/ChatView.js'

describe('MessagePartView', () => {
  it('渲染 text part', () => {
    renderWithProviders(<MessagePartView part={{ type: 'text', text: '你好' }} />)
    expect(screen.getByText('你好')).toBeInTheDocument()
  })

  it('渲染 qa_single_select 卡（含选中态）', () => {
    renderWithProviders(
      <MessagePartView
        part={{
          type: 'qa_single_select',
          interactionId: 'i1',
          revision: 0,
          question: '选一个',
          options: [
            { id: 'a', label: '选项A' },
            { id: 'b', label: '选项B' },
          ],
          selectedId: 'a',
          status: 'completed',
        }}
      />,
    )
    expect(screen.getByText('选一个')).toBeInTheDocument()
    expect(screen.getByText('选项A')).toBeInTheDocument()
    expect(screen.getByText('选项B')).toBeInTheDocument()
    expect(screen.getByText(/✓ 已选择/)).toBeInTheDocument()
  })

  it('渲染 connector_auth_card 卡', () => {
    renderWithProviders(
      <MessagePartView
        part={{
          type: 'connector_auth_card',
          connectorId: 'mail',
          connectorName: '邮件',
          authUrl: 'https://example.com/oauth',
          status: 'init',
        }}
      />,
    )
    expect(screen.getByText(/邮件 · 未授权/)).toBeInTheDocument()
    expect(screen.getByRole('link', { name: '去授权' })).toHaveAttribute('href', 'https://example.com/oauth')
  })
})

describe('ChatView', () => {
  it('发送消息：用户气泡出现 + 流式回复增量累积后落定', async () => {
    const user = userEvent.setup()
    renderWithProviders(<ChatView />)

    const input = screen.getByPlaceholderText('点击输入或按住说话…')
    await user.type(input, '帮我整理日程')
    await user.click(screen.getByRole('button', { name: '发送' }))

    await waitFor(() => {
      expect(screen.getByText('帮我整理日程')).toBeInTheDocument()
    })

    // MSW 流端点会推送 text_delta；断言最终出现完整回复文本
    await waitFor(
      () => {
        expect(screen.getByText(/已收到：帮我整理日程/)).toBeInTheDocument()
      },
      { timeout: 2000 },
    )
    expect(screen.getByText(/这是 v1 mock 流式回复/)).toBeInTheDocument()
  })

  it('空输入时发送按钮禁用', () => {
    renderWithProviders(<ChatView />)
    expect(screen.getByRole('button', { name: '发送' })).toBeDisabled()
  })
})
