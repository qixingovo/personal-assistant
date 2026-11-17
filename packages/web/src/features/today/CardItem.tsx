import type { Card } from '@pa/contract'
import { WidgetCard } from './WidgetCard.js'
import { ClientCard } from './ClientCard.js'
import { NavigationCard } from './NavigationCard.js'

/** 卡片流中单张卡片：按 kind 分样式渲染。 */
export function CardItem({ card }: { card: Card }) {
  switch (card.kind) {
    case 'widget':
      return <WidgetCard card={card} />
    case 'client_card':
      return <ClientCard card={card} />
    case 'navigation_card':
      return <NavigationCard card={card} />
    default:
      return (
        <section className="rounded-3xl bg-surface p-5 shadow-card">
          <h3 className="text-[15px] font-semibold text-ink">{card.title}</h3>
          <p className="mt-1 text-[13px] leading-relaxed text-muted">未知卡片类型：{card.kind}</p>
        </section>
      )
  }
}
