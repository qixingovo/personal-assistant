/**
 * 极简路由：四个 Tab 视图，用 History API + popstate。
 * 不引入 react-router（锁定栈未含），保持零额外依赖。
 */

export const TAB_KEYS = ['today', 'chat', 'memories', 'connectors'] as const
export type TabKey = (typeof TAB_KEYS)[number]

const PATH_TO_TAB: Record<string, TabKey> = {
  '/': 'today',
  '/today': 'today',
  '/chat': 'chat',
  '/memories': 'memories',
  '/connectors': 'connectors',
}

const TAB_TO_PATH: Record<TabKey, string> = {
  today: '/today',
  chat: '/chat',
  memories: '/memories',
  connectors: '/connectors',
}

/** Tab 文案（取自 Today 原文：tab / tab_chat / tab_memory / tab_connectors）。 */
export const TAB_LABELS: Record<TabKey, string> = {
  today: '今天',
  chat: '聊天',
  memories: '记忆',
  connectors: '连接应用',
}

/** 路径 → Tab；未知路径回退到 today。 */
export function tabFromPath(pathname: string): TabKey {
  const tab = PATH_TO_TAB[pathname]
  return tab ?? 'today'
}

/** Tab → 路径。 */
export function pathFromTab(tab: TabKey): string {
  return TAB_TO_PATH[tab]
}

export function isTabKey(value: string): value is TabKey {
  return (TAB_KEYS as readonly string[]).includes(value)
}
