import type { QueryClient } from '@tanstack/react-query'
import { AppErrorBoundary } from './ErrorBoundary.js'
import { QueryProvider } from './QueryProvider.js'
import { TabShell } from './TabShell.js'
import { TabView } from './TabView.js'

/** 应用根：错误边界 → Query → Tab 外壳 → 视图。 */
export function App({ client }: { client?: QueryClient }) {
  return (
    <AppErrorBoundary>
      <QueryProvider client={client}>
        <TabShell>{(tab) => <TabView tab={tab} />}</TabShell>
      </QueryProvider>
    </AppErrorBoundary>
  )
}
