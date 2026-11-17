import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { fetchConnectors, connectConnector, disconnectConnector, connectorIcon, type Connector } from './api.js'
import { errorMessage } from '../../lib/error-messages.js'
import { ApiError } from '../../lib/api.js'
import { offlineCacheAvailable, isSecureContext, isSwSupported } from '../../pwa/register-sw.js'

export function ConnectorsView() {
  const queryClient = useQueryClient()
  const { data, isLoading, isError, refetch } = useQuery({
    queryKey: ['connectors'],
    queryFn: fetchConnectors,
  })

  const toggleMutation = useMutation({
    mutationFn: (connector: Connector) =>
      connector.status === 'connected' ? disconnectConnector(connector.id) : connectConnector(connector.id),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: ['connectors'] })
    },
  })

  const swNote =
    offlineCacheAvailable()
      ? '离线缓存已启用。'
      : isSwSupported() && !isSecureContext()
        ? '离线缓存仅在 HTTPS 可用（当前是 http 局域网访问，Service Worker 不会生效）。'
        : '当前环境不支持 Service Worker，离线缓存不可用。'

  if (isLoading) {
    return <p className="py-10 text-center text-[13px] text-muted">正在加载…</p>
  }

  if (isError) {
    return (
      <div role="alert" className="rounded-3xl bg-surface px-4 py-6 text-center shadow-card">
        <p className="text-[15px] font-semibold text-ink">加载失败，点击重试</p>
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

  const connectors = data ?? []
  const mutationError =
    toggleMutation.error !== null
      ? toggleMutation.error instanceof ApiError
        ? errorMessage(toggleMutation.error.code, toggleMutation.error.message)
        : toggleMutation.error instanceof Error
          ? toggleMutation.error.message
          : '操作失败，请稍后重试'
      : null

  return (
    <div className="space-y-3">
      <section className="rounded-3xl bg-surface p-4 shadow-card">
        <h2 className="px-1 text-[15px] font-semibold text-ink">连接应用</h2>
        <p className="px-1 pt-1 text-[13px] leading-relaxed text-muted">
          连接服务与数据，让我更好地帮助你
        </p>
        <p className="px-1 pt-2 text-[12px] leading-relaxed text-faint">{swNote}</p>
      </section>

      {mutationError !== null && (
        <p role="alert" className="rounded-2xl bg-danger-soft px-4 py-2.5 text-[13px] text-danger">
          {mutationError}
        </p>
      )}

      {connectors.length === 0 ? (
        <p className="rounded-3xl bg-surface px-4 py-10 text-center text-[13px] text-muted shadow-card">
          暂无可用连接应用
        </p>
      ) : (
        <ul className="space-y-2">
          {connectors.map((connector) => {
            const connected = connector.status === 'connected'
            const pending = toggleMutation.isPending && toggleMutation.variables?.id === connector.id
            return (
              <li
                key={connector.id}
                className="flex items-center justify-between gap-3 rounded-3xl bg-surface p-4 shadow-card"
              >
                <div className="flex min-w-0 items-center gap-3">
                  <span
                    aria-hidden
                    className="grid size-10 shrink-0 place-items-center rounded-2xl bg-press text-[18px]"
                  >
                    {connectorIcon(connector.kind)}
                  </span>
                  <div className="min-w-0">
                    <p className="truncate text-[14px] font-medium text-ink">{connector.name}</p>
                    <p className={`text-[12px] ${connected ? 'text-ok' : 'text-faint'}`}>
                      {connected ? '已连接' : '需先连接'}
                    </p>
                  </div>
                </div>
                <button
                  type="button"
                  onClick={() => toggleMutation.mutate(connector)}
                  disabled={pending}
                  className={`shrink-0 rounded-2xl px-4 py-1.5 text-[13px] font-medium transition-colors disabled:opacity-40 ${
                    connected
                      ? 'bg-press text-ink hover:bg-hairline'
                      : 'bg-ink text-white'
                  }`}
                >
                  {pending ? '处理中…' : connected ? '断开连接' : '连接'}
                </button>
              </li>
            )
          })}
        </ul>
      )}
    </div>
  )
}