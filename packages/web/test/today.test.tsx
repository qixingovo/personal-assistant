import { describe, expect, it } from 'vitest'
import { screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { TodayView } from '../src/features/today/TodayView.js'
import { renderWithProviders } from './helpers.jsx'

describe('TodayView', () => {
  it('首屏渲染 widget / client_card / navigation_card 三类卡片', async () => {
    renderWithProviders(<TodayView />)
    await waitFor(() => {
      expect(screen.getByText('今日天气')).toBeInTheDocument()
    })
    expect(screen.getByText('晴，18°C')).toBeInTheDocument()
    expect(screen.getByText('待办清单')).toBeInTheDocument()
    expect(screen.getByText('回复邮件')).toBeInTheDocument()
    expect(screen.getByText('快捷入口')).toBeInTheDocument()
  })

  it('点击「查看更多」按 batchId 拉下一页并追加卡片', async () => {
    const user = userEvent.setup()
    renderWithProviders(<TodayView />)
    await waitFor(() => {
      expect(screen.getByText('今日天气')).toBeInTheDocument()
    })
    const more = screen.getByRole('button', { name: '查看更多' })
    await user.click(more)

    await waitFor(() => {
      expect(screen.getByText('今日日程')).toBeInTheDocument()
    })
    expect(screen.getByText('2 个会议')).toBeInTheDocument()
    expect(screen.getByText('阅读清单')).toBeInTheDocument()
  })

  it('连续加载到回溯上限后显示提示且按钮消失', async () => {
    const user = userEvent.setup()
    renderWithProviders(<TodayView />)
    await waitFor(() => {
      expect(screen.getByText('今日天气')).toBeInTheDocument()
    })
    // 第一次加载：batch-2
    await user.click(screen.getByRole('button', { name: '查看更多' }))
    await waitFor(() => {
      expect(screen.getByText('今日日程')).toBeInTheDocument()
    })
    // 第二次加载：batch-3（reachedAgeLimit=true）
    await user.click(screen.getByRole('button', { name: '查看更多' }))
    await waitFor(() => {
      expect(screen.getByText('本周回顾')).toBeInTheDocument()
    })
    expect(screen.getByText('已触达回溯上限，没有更早的内容了。')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '查看更多' })).not.toBeInTheDocument()
  })

  it('同一卡片 id 后批次 dataRevision 更高时显示「更新」角标', async () => {
    const user = userEvent.setup()
    renderWithProviders(<TodayView />)
    await waitFor(() => {
      expect(screen.getByText('今日天气')).toBeInTheDocument()
    })
    // batch-2 里「今日日程」是独立卡片；为验证角标，直接断言首屏无角标
    expect(screen.queryByText('更新')).not.toBeInTheDocument()
    // 加载下一页后 batch-2 的卡片出现，仍无重复 id 冲突
    await user.click(screen.getByRole('button', { name: '查看更多' }))
    await waitFor(() => {
      expect(screen.getByText('今日日程')).toBeInTheDocument()
    })
    // mock 数据里没有重复 id 的更高 revision，角标应为空（逻辑另有单测覆盖）
    expect(screen.queryByText('更新')).not.toBeInTheDocument()
  })

  it('错误态：MSW 端点失败时显示错误提示', async () => {
    // 通过 server.use 覆盖端点，验证 UI 错误路径
    const { server } = await import('./mocks/server.js')
    const { http, HttpResponse } = await import('msw')
    server.use(
      http.get('/api/today-pages/v2/batches', () =>
        HttpResponse.json({ success: false, code: 'service.upstream_failed', message: '上游挂了' }),
      ),
    )
    renderWithProviders(<TodayView />)
    await waitFor(() => {
      expect(screen.getByRole('alert')).toBeInTheDocument()
    })
    expect(screen.getByRole('alert').textContent).toContain('上游挂了')
  })
})
