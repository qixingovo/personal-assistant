import type { ReactNode } from 'react'
import { useEffect, useRef, useState } from 'react'
import { tabFromPath, pathFromTab, TAB_KEYS, TAB_LABELS, type TabKey } from './routes.js'

/** 底部 Tab 图标：内联 SVG，零依赖。 */
function TabIcon({ tab, active }: { tab: TabKey; active: boolean }) {
  const stroke = active ? 'currentColor' : 'currentColor'
  const common = {
    width: 22,
    height: 22,
    viewBox: '0 0 24 24',
    fill: 'none',
    stroke,
    strokeWidth: active ? 1.9 : 1.6,
    strokeLinecap: 'round' as const,
    strokeLinejoin: 'round' as const,
    'aria-hidden': true,
  }
  switch (tab) {
    case 'today':
      return (
        <svg {...common}>
          <path d="M4 11.2 12 4.5l8 6.7" />
          <path d="M6.5 10v9h11v-9" />
        </svg>
      )
    case 'chat':
      return (
        <svg {...common}>
          <path d="M20 12.4c0 3.4-3.6 6.1-8 6.1-1 0-2-.1-2.9-.4L5 19.6l1.1-3.2C4.8 15.2 4 13.9 4 12.4c0-3.4 3.6-6.1 8-6.1s8 2.7 8 6.1Z" />
        </svg>
      )
    case 'memories':
      return (
        <svg {...common}>
          <path d="M12 5.6c1.9-1.5 4.6-1.3 6.2.4.3.3.5.7.7 1.1.6 1.5.3 3.2-.6 4.9-.9 1.7-2.4 3.5-4.1 5.2L12 19.4l-2.2-2.2c-1.7-1.7-3.2-3.5-4.1-5.2-.9-1.7-1.2-3.4-.6-4.9.2-.4.4-.8.7-1.1 1.6-1.7 4.3-1.9 6.2-.4Z" />
        </svg>
      )
    case 'connectors':
      return (
        <svg {...common}>
          <path d="M9.5 14.5 14.5 9.5" />
          <path d="M11.6 7.4l1.4-1.4a3.4 3.4 0 0 1 4.8 4.8l-1.4 1.4" />
          <path d="M12.4 16.6 11 18a3.4 3.4 0 0 1-4.8-4.8l1.4-1.4" />
        </svg>
      )
  }
}

/** 今天日期：随语言环境取「10月5日 星期日」。 */
function formatDate(now: Date): string {
  const month = now.getMonth() + 1
  const day = now.getDate()
  const week = ['周日', '周一', '周二', '周三', '周四', '周五', '周六'][now.getDay()] ?? ''
  return `${String(month)}月${String(day)}日 ${week}`
}

/** Tab 导航 + 视图切换容器（Today 浅色壳）。 */
export function TabShell({ children }: { children: (tab: TabKey) => ReactNode }) {
  const [tab, setTab] = useState<TabKey>(() =>
    tabFromPath(typeof window === 'undefined' ? '/' : window.location.pathname),
  )
  const [compact, setCompact] = useState(false)
  const scrollRef = useRef<HTMLDivElement | null>(null)

  useEffect(() => {
    const onPop = (): void => {
      setTab(tabFromPath(window.location.pathname))
    }
    window.addEventListener('popstate', onPop)
    return () => {
      window.removeEventListener('popstate', onPop)
    }
  }, [])

  const navigate = (next: TabKey): void => {
    if (next === tab) return
    window.history.pushState({}, '', pathFromTab(next))
    setTab(next)
    setCompact(false)
    // jsdom 未实现 Element.scrollTo；运行环境一律降级到 scrollTop
    const el = scrollRef.current
    if (el !== null) {
      if (typeof el.scrollTo === 'function') el.scrollTo({ top: 0 })
      else el.scrollTop = 0
    }
  }

  const onScroll = (): void => {
    const top = scrollRef.current?.scrollTop ?? 0
    setCompact(top > 32)
  }

  const today = new Date()
  const dateLine = formatDate(today)

  return (
    <div className="min-h-dvh bg-canvas text-ink">
      <div className="mx-auto flex min-h-dvh w-full max-w-[600px] flex-col">
        <div
          ref={scrollRef}
          onScroll={onScroll}
          className="flex-1 overflow-y-auto scrollbar-none"
        >
          <header className="sticky top-0 z-20 bg-canvas/85 px-4 backdrop-blur-md">
            {compact ? (
              <div className="flex h-12 items-center justify-between">
                <span className="text-[15px] font-semibold">{TAB_LABELS[tab]}</span>
                <span className="text-[13px] text-muted">{dateLine}</span>
              </div>
            ) : (
              <div className="pb-3 pt-7">
                <p className="text-[13px] text-muted">{dateLine}</p>
                <h1 className="mt-1 text-[28px] font-semibold leading-tight tracking-tight">你好</h1>
              </div>
            )}
          </header>

          <div className="px-4 pb-8">{children(tab)}</div>
        </div>

        <nav className="sticky bottom-0 z-20 border-t border-hairline bg-canvas/95 backdrop-blur-md">
          <div className="grid grid-cols-4">
            {TAB_KEYS.map((key) => {
              const active = key === tab
              return (
                <button
                  key={key}
                  type="button"
                  aria-current={active ? 'page' : undefined}
                  onClick={() => navigate(key)}
                  className={`flex flex-col items-center gap-1 pt-2 pb-[calc(0.5rem+env(safe-area-inset-bottom))] text-[11px] font-medium transition-colors ${
                    active ? 'text-ink' : 'text-stone-400'
                  }`}
                >
                  <TabIcon tab={key} active={active} />
                  <span>{TAB_LABELS[key]}</span>
                </button>
              )
            })}
          </div>
        </nav>
      </div>
    </div>
  )
}
