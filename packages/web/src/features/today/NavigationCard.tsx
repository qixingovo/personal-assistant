import type { Card } from '@pa/contract'

interface NavLink {
  id: string
  label: string
  href: string
}

function toLinks(data: Record<string, unknown>): NavLink[] {
  const raw = data['links']
  if (!Array.isArray(raw)) return []
  return raw.filter((x): x is NavLink => {
    if (typeof x !== 'object' || x === null) return false
    const rec = x as Record<string, unknown>
    return typeof rec['id'] === 'string' && typeof rec['label'] === 'string' && typeof rec['href'] === 'string'
  })
}

/** navigation_card 导航卡。 */
export function NavigationCard({ card }: { card: Card }) {
  const links = toLinks(card.data)
  return (
    <section className="rounded-3xl bg-surface p-4 shadow-card">
      <h3 className="px-1 text-[15px] font-semibold text-ink">{card.title}</h3>
      {links.length === 0 ? (
        <p className="px-1 pt-2 text-[13px] text-muted">暂无链接</p>
      ) : (
        <ul className="mt-2 grid grid-cols-2 gap-2">
          {links.map((link) => (
            <li key={link.id}>
              <a
                href={link.href}
                className="flex h-full items-center rounded-2xl bg-press px-3 py-3 text-[14px] font-medium text-ink transition-colors hover:bg-hairline"
              >
                {link.label}
              </a>
            </li>
          ))}
        </ul>
      )}
    </section>
  )
}
