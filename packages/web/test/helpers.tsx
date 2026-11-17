import type { ReactElement, ReactNode } from 'react'
import { render } from '@testing-library/react'
import { QueryClient } from '@tanstack/react-query'
import { QueryProvider } from '../src/app/QueryProvider.js'

/** 每个测试独立 QueryClient（无缓存串扰）。 */
export function createTestQueryClient(): QueryClient {
  return new QueryClient({
    defaultOptions: {
      queries: { retry: false, staleTime: 0 },
      mutations: { retry: false },
    },
  })
}

/** 渲染被 QueryProvider 包裹的 UI；可传自定义 wrapper 追加上下文。 */
export function renderWithProviders(
  ui: ReactElement,
  {
    client = createTestQueryClient(),
    wrapper,
  }: { client?: QueryClient; wrapper?: (children: ReactNode) => ReactNode } = {},
) {
  function TestWrapper({ children }: { children: ReactNode }) {
    const withQuery = <QueryProvider client={client}>{children}</QueryProvider>
    return wrapper ? wrapper(withQuery) : withQuery
  }
  return { ...render(ui, { wrapper: TestWrapper }), client }
}
