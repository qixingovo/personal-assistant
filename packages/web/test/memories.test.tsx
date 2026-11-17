import { describe, expect, it } from 'vitest'
import { screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoriesView } from '../src/features/memory/MemoriesView.js'
import { renderWithProviders } from './helpers.jsx'
import { mockDb } from './mocks/server.js'

describe('MemoriesView', () => {
  it('渲染 target 列表，点击后显示快照内容', async () => {
    const user = userEvent.setup()
    renderWithProviders(<MemoriesView />)

    await waitFor(() => {
      expect(screen.getByText('我对你的了解')).toBeInTheDocument()
    })
    expect(screen.getByText('/memory/work')).toBeInTheDocument()
    expect(screen.getByText('/memory/family')).toBeInTheDocument()

    await user.click(screen.getByText('/memory/work'))
    await waitFor(() => {
      // 快照内容渲染在 textarea 的 value 里（不是 DOM text node）
      expect(screen.getByDisplayValue(/正在做 PA 项目/)).toBeInTheDocument()
    })
    expect(screen.getByText('revision 7')).toBeInTheDocument()
  })

  it('编辑提交成功：revision 递增并显示新版本', async () => {
    const user = userEvent.setup()
    renderWithProviders(<MemoriesView />)

    await waitFor(() => {
      expect(screen.getByText('我对你的了解')).toBeInTheDocument()
    })
    await user.click(screen.getByText('我对你的了解'))
    await waitFor(() => {
      expect(screen.getByDisplayValue(/住在上海/)).toBeInTheDocument()
    })

    const textarea = screen.getByPlaceholderText('你的草稿')
    await user.clear(textarea)
    await user.type(textarea, '# 关于我\n\n- 新内容')
    await user.click(screen.getByRole('button', { name: '保存' }))

    await waitFor(() => {
      expect(screen.getByText('已保存')).toBeInTheDocument()
    })
    // 保存成功后 revision 以服务端返回值为准（3 → 4）
    expect(screen.getByText('revision 4')).toBeInTheDocument()
  })

  it('revision 冲突：mock 快照在编辑前被外部改掉 → 显示 memory.edit_revision_conflict 文案', async () => {
    const user = userEvent.setup()
    renderWithProviders(<MemoriesView />)

    await waitFor(() => {
      expect(screen.getByText('我对你的了解')).toBeInTheDocument()
    })
    await user.click(screen.getByText('我对你的了解'))
    await waitFor(() => {
      expect(screen.getByDisplayValue(/住在上海/)).toBeInTheDocument()
    })

    // 模拟外部修改：直接把内存快照 revision 加一，造成 baseRevision 不匹配
    const before = mockDb.snapshots['aboutUser']
    if (before !== undefined) {
      mockDb.snapshots['aboutUser'] = { ...before, revision: before.revision + 1 }
    }

    const textarea = screen.getByPlaceholderText('你的草稿')
    await user.clear(textarea)
    await user.type(textarea, '# 冲突内容')
    await user.click(screen.getByRole('button', { name: '保存' }))

    await waitFor(() => {
      expect(screen.getByRole('alert')).toBeInTheDocument()
    })
    expect(screen.getByRole('alert').textContent).toContain('内容已更新')
  })
})
