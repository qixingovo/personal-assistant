import type { ReactNode } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { createQueryClient } from '../lib/query.js'

/**
 * QueryProvider：应用级 TanStack Query 上下文。
 * 允许注入 QueryClient（测试用），默认创建单例。
 */
export function QueryProvider({
  client,
  children,
}: {
  client?: QueryClient
  children: ReactNode
}) {
  const value = client ?? createQueryClient()
  return <QueryClientProvider client={value}>{children}</QueryClientProvider>
}
