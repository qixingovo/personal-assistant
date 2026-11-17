import type { Card } from '@pa/contract'

/** widget 大卡：标题小字 + 主数值大字 + 说明。 */
export function WidgetCard({ card }: { card: Card }) {
  const summary = typeof card.data['summary'] === 'string' ? card.data['summary'] : ''
  const detail = typeof card.data['detail'] === 'string' ? card.data['detail'] : ''
  return (
    <section className="rounded-3xl bg-surface p-5 shadow-card">
      <h3 className="text-[13px] font-medium text-muted">{card.title}</h3>
      <p className="mt-2 text-[28px] font-semibold leading-tight tracking-tight text-ink">{summary}</p>
      {detail.length > 0 && (
        <p className="mt-1 text-[14px] leading-relaxed text-muted">{detail}</p>
      )}
    </section>
  )
}
