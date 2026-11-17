import { Component, type ReactNode } from 'react'

interface Props {
  children: ReactNode
  fallback?: ReactNode
}

interface State {
  error: Error | null
}

/** 应用级错误边界：子树抛错时显示可恢复面板，不白屏。 */
export class ErrorBoundary extends Component<Props, State> {
  override state: State = { error: null }

  static getDerivedStateFromError(error: unknown): State {
    return { error: error instanceof Error ? error : new Error(String(error)) }
  }

  override componentDidCatch(error: unknown, info: unknown): void {
    // v1：仅上报控制台；接入遥测后替换。
    console.error('[web] ErrorBoundary caught:', error, info)
  }

  private reset = (): void => {
    this.setState({ error: null })
  }

  override render(): ReactNode {
    if (this.state.error !== null) {
      return (
        <div
          role="alert"
          className="mx-auto flex min-h-[60vh] max-w-[600px] flex-col items-center justify-center gap-3 px-4 text-center"
        >
          <p className="text-[15px] font-semibold text-ink">发生错误，请重试。</p>
          <p className="text-[13px] leading-relaxed text-muted">{this.state.error.message}</p>
          <button
            type="button"
            onClick={this.reset}
            className="mt-1 rounded-2xl bg-ink px-5 py-2 text-[13px] font-medium text-white transition-opacity hover:opacity-90"
          >
            重试
          </button>
        </div>
      )
    }
    return this.props.children
  }
}

export function AppErrorBoundary({
  fallback,
  children,
}: {
  fallback?: ReactNode
  children: ReactNode
}) {
  return <ErrorBoundary fallback={fallback}>{children}</ErrorBoundary>
}
