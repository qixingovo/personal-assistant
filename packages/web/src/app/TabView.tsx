import type { TabKey } from './routes.js'
import { TodayView } from '../features/today/TodayView.js'
import { ChatView } from '../features/chat/ChatView.js'
import { MemoriesView } from '../features/memory/MemoriesView.js'
import { ConnectorsView } from '../features/connectors/ConnectorsView.js'

/** Tab → 视图映射（路由表的唯一实现处）。 */
export function TabView({ tab }: { tab: TabKey }) {
  switch (tab) {
    case 'today':
      return <TodayView />
    case 'chat':
      return <ChatView />
    case 'memories':
      return <MemoriesView />
    case 'connectors':
      return <ConnectorsView />
  }
}
