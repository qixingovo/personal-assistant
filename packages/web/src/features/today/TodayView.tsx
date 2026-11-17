import { useInfiniteQuery } from '@tanstack/react-query'
import type { Card } from '@pa/contract'
import { fetchFirstBatchPage, fetchNextBatch } from './api.js'
import { CardItem } from './CardItem.js'

/**
 * 计算更新角标：同一 card.id 在后批次中出现且 dataRevision 更大 → 标记「已更新」。
 * 输入按时间序（先旧后新），返回 { cardId, hasNewer } 的查找表。
 */
export function computeNewerRevisions(allCards: Card[]): ReadonlyMap<string, boolean> {
  const lastRevision = new Map<string, number>()
  for (const card of allCards) {
    const prev = lastRevision.get(card.id)
    if (prev === undefined || card.dataRevision > prev) {
      lastRevision.set(card.id, card.dataRevision)
    }
  }
  const newer = new Map<string, boolean>()
  for (const card of allCards) {
    const latest = lastRevision.get(card.id)
    if (latest !== undefined && card.dataRevision < latest) {
      newer.set(card.id, true)
    }
  }
  return newer
}

export function TodayView() {
  const { data, isLoading, isError, fetchNextPage, hasNextPage, isFetchingNextPage, error, refetch } =
    useInfiniteQuery({
      queryKey: ['today-batches'],
      queryFn: ({ pageParam }) =>
        pageParam === null ? fetchFirstBatchPage() : fetchNextBatch(pageParam as string),
      initialPageParam: null as string | null,
      getNextPageParam: (lastPage) => lastPage.nextBatchId,
    })

  const allCards: Card[] = (data?.pages ?? []).flatMap((page) => page.batches.flatMap((b) => b.cards))
  const newerRevisions = computeNewerRevisions(allCards)
  const reachedAgeLimit = data?.pages.at(-1)?.reachedAgeLimit === true

  if (isLoading) {
    return <p className="py-10 text-center text-[13px] text-muted">正在加载…</p>
  }

  if (isError) {
    return (
      <div
        role="alert"
        className="rounded-3xl bg-surface px-4 py-6 text-center shadow-card"
      >
        <p className="text-[15px] font-semibold text-ink">加载失败，点击重试</p>
        <p className="mt-1 text-[13px] leading-relaxed text-muted">
          {error instanceof Error ? `失败：${error.message}` : '操作失败，请稍后重试'}
        </p>
        <button
          type="button"
          onClick={() => void refetch()}
          className="mt-3 rounded-2xl bg-press px-4 py-1.5 text-[13px] font-medium text-ink transition-colors hover:bg-hairline"
        >
          重试
        </button>
      </div>
    )
  }

  return (
    <div className="space-y-3">
      {allCards.length === 0 && (
        <p className="rounded-3xl bg-surface px-4 py-10 text-center text-[13px] text-muted shadow-card">
          暂无可用简报。
        </p>
      )}

      {allCards.map((card) => (
        <div key={`${card.id}-${card.dataRevision}`} className="relative">
          {newerRevisions.get(card.id) === true && (
            <span className="absolute right-4 top-3 z-10 rounded-full bg-accent-soft px-2 py-0.5 text-[11px] font-medium text-accent-ink">
              已更新
            </span>
          )}
          <CardItem card={card} />
        </div>
      ))}

      {hasNextPage && (
        <div className="flex justify-center pt-1">
          <button
            type="button"
            onClick={() => void fetchNextPage()}
            disabled={isFetchingNextPage}
            className="rounded-2xl px-4 py-2 text-[13px] font-medium text-muted transition-colors hover:text-ink disabled:opacity-50"
          >
            {isFetchingNextPage ? '正在加载…' : '查看更多'}
          </button>
        </div>
      )}

      {reachedAgeLimit && (
        <p className="pt-1 text-center text-[12px] text-faint">已触达回溯上限，没有更早的内容了。</p>
      )}
    </div>
  )
}
