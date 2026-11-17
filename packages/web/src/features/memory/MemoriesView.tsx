import { useEffect, useMemo, useState } from 'react'
import { useQuery, useMutation } from '@tanstack/react-query'
import type { MemoryTarget } from '@pa/contract'
import { fetchMemoryTargets, fetchSnapshot, submitMemoryEdit, targetDisplayName, targetKey } from './api.js'
import { errorMessage } from '../../lib/error-messages.js'
import { ApiError } from '../../lib/api.js'

export function MemoriesView() {
  const targetsQuery = useQuery({
    queryKey: ['memory-targets'],
    queryFn: fetchMemoryTargets,
  })

  const [openKey, setOpenKey] = useState<string | null>(null)
  const openTarget: MemoryTarget | null = useMemo(() => {
    const targets = targetsQuery.data?.targets ?? []
    return targets.find((t) => targetKey(t) === openKey) ?? null
  }, [targetsQuery.data, openKey])

  const snapshotQuery = useQuery({
    queryKey: ['memory-snapshot', openKey],
    queryFn: () => (openTarget === null ? Promise.reject(new Error('未选择 target')) : fetchSnapshot(openTarget)),
    enabled: openTarget !== null,
  })

  const [draft, setDraft] = useState('')
  const [editError, setEditError] = useState<string | null>(null)

  useEffect(() => {
    setDraft(snapshotQuery.data?.contentMarkdown ?? '')
    setEditError(null)
  }, [snapshotQuery.data])

  const editMutation = useMutation({
    mutationFn: (vars: { target: MemoryTarget; baseRevision: number; contentMarkdown: string }) =>
      submitMemoryEdit(vars),
    onSuccess: () => {
      setEditError(null)
    },
    onError: (err) => {
      if (err instanceof ApiError) {
        setEditError(errorMessage(err.code, err.message))
      } else {
        setEditError(err instanceof Error ? err.message : '保存失败，修改内容已保留，请重试。')
      }
    },
  })

  if (targetsQuery.isLoading) {
    return <p className="py-10 text-center text-[13px] text-muted">正在加载…</p>
  }

  if (targetsQuery.isError) {
    return (
      <div role="alert" className="rounded-3xl bg-surface px-4 py-6 text-center shadow-card">
        <p className="text-[15px] font-semibold text-ink">加载失败，点击重试</p>
        <button
          type="button"
          onClick={() => void targetsQuery.refetch()}
          className="mt-3 rounded-2xl bg-press px-4 py-1.5 text-[13px] font-medium text-ink transition-colors hover:bg-hairline"
        >
          重试
        </button>
      </div>
    )
  }

  const targets = targetsQuery.data?.targets ?? []
  const snapshot = snapshotQuery.data
  // 保存成功后以后端返回的新 revision 为准（快照查询未失效，不能只看 snapshot.revision）
  const shownRevision = editMutation.data?.revision ?? snapshot?.revision

  return (
    <div className="space-y-3">
      <section className="rounded-3xl bg-surface p-4 shadow-card">
        <h2 className="px-1 text-[15px] font-semibold text-ink">记忆</h2>
        {targets.length === 0 ? (
          <p className="px-1 pt-2 text-[13px] leading-relaxed text-muted">
            这里还没有内容。继续聊天，它会慢慢丰富起来。
          </p>
        ) : (
          <ul className="mt-2 space-y-1">
            {targets.map((target) => {
              const key = targetKey(target)
              const active = openKey === key
              return (
                <li key={key}>
                  <button
                    type="button"
                    onClick={() => setOpenKey(key)}
                    aria-current={active ? 'true' : undefined}
                    className={`flex w-full items-center justify-between rounded-2xl px-3 py-2.5 text-left text-[14px] transition-colors ${
                      active ? 'bg-ink text-white' : 'text-ink hover:bg-press'
                    }`}
                  >
                    <span className="font-medium">{targetDisplayName(target)}</span>
                  </button>
                </li>
              )
            })}
          </ul>
        )}
      </section>

      {openTarget !== null && snapshotQuery.isLoading && (
        <p className="py-8 text-center text-[13px] text-muted">正在加载…</p>
      )}

      {openTarget !== null && snapshotQuery.isError && (
        <div role="alert" className="rounded-3xl bg-surface px-4 py-6 text-center shadow-card">
          <p className="text-[15px] font-semibold text-ink">加载失败，点击重试</p>
          <button
            type="button"
            onClick={() => void snapshotQuery.refetch()}
            className="mt-3 rounded-2xl bg-press px-4 py-1.5 text-[13px] font-medium text-ink transition-colors hover:bg-hairline"
          >
            重试
          </button>
        </div>
      )}

      {openTarget !== null && snapshot !== undefined && (
        <section className="rounded-3xl bg-surface p-4 shadow-card">
          <div className="flex items-baseline justify-between px-1">
            <h3 className="text-[15px] font-semibold text-ink">{targetDisplayName(openTarget)}</h3>
            <span className="text-[12px] text-faint">revision {shownRevision}</span>
          </div>

          <textarea
            value={draft}
            onChange={(e) => setDraft(e.target.value)}
            rows={12}
            className="mt-3 w-full resize-y rounded-2xl bg-press px-3 py-2.5 text-[13px] leading-relaxed text-ink placeholder:text-faint focus:outline-none focus:ring-1 focus:ring-ink/15"
            placeholder="你的草稿"
          />

          {editError !== null && (
            <p role="alert" className="mt-2 rounded-2xl bg-danger-soft px-3 py-2 text-[13px] leading-relaxed text-danger">
              {editError}
            </p>
          )}

          <div className="mt-3 flex items-center justify-end gap-2">
            {editMutation.isSuccess && (
              <span className="text-[12px] text-ok">已保存</span>
            )}
            <button
              type="button"
              onClick={() => {
                editMutation.mutate({
                  target: openTarget,
                  baseRevision: snapshot.revision,
                  contentMarkdown: draft,
                })
              }}
              disabled={editMutation.isPending || draft === snapshot.contentMarkdown}
              className="rounded-2xl bg-ink px-5 py-2 text-[13px] font-medium text-white transition-opacity disabled:opacity-25"
            >
              {editMutation.isPending ? '正在保存…' : '保存'}
            </button>
          </div>
        </section>
      )}
    </div>
  )
}