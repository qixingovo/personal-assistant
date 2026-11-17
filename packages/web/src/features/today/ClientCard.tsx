import type { Card } from '@pa/contract'

interface ListItem {
  id: string
  text: string
  done?: boolean
}

function toItems(data: Record<string, unknown>): ListItem[] {
  const raw = data['items']
  if (!Array.isArray(raw)) return []
  return raw.filter((x): x is ListItem => {
    if (typeof x !== 'object' || x === null) return false
    const rec = x as Record<string, unknown>
    return typeof rec['id'] === 'string' && typeof rec['text'] === 'string'
  })
}

/** client_card 列表卡。 */
export function ClientCard({ card }: { card: Card }) {
  const items = toItems(card.data)
  return (
    <section className="rounded-3xl bg-surface p-4 shadow-card">
      <h3 className="px-1 text-[15px] font-semibold text-ink">{card.title}</h3>
      {items.length === 0 ? (
        <p className="px-1 pt-2 text-[13px] text-muted">暂无最近任务</p>
      ) : (
        <ul className="mt-2 divide-y divide-hairline">
          {items.map((item) => (
            <li key={item.id} className="flex items-center gap-3 px-1 py-2.5">
              <span
                aria-hidden="true"
                className={`inline-block size-2 shrink-0 rounded-full ${
                  item.done === true ? 'bg-ok' : 'bg-hairline'
                }`}
              />
              <span
                className={`text-[14px] leading-relaxed ${
                  item.done === true ? 'text-faint line-through' : 'text-ink'
                }`}
              >
                {item.text}
              </span>
            </li>
          ))}
        </ul>
      )}
    </section>
  )
}
