import type { MessagePart } from '@pa/contract'

/** 气泡内文本配色：用户气泡近黑底白字，助手无气泡。 */
export type PartTone = 'user' | 'assistant'

/** 文本片段。 */
export function TextPart({ part, tone }: { part: Extract<MessagePart, { type: 'text' }>; tone: PartTone }) {
  return (
    <p
      className={`whitespace-pre-wrap text-[14px] leading-relaxed ${
        tone === 'user' ? 'text-white' : 'text-ink'
      }`}
    >
      {part.text}
    </p>
  )
}

/** QA 单选卡。 */
export function QaSingleSelectPart({
  part,
  tone,
}: {
  part: Extract<MessagePart, { type: 'qa_single_select' }>
  tone: PartTone
}) {
  return (
    <div className={`mt-2 rounded-2xl p-3 ${tone === 'user' ? 'bg-white/10' : 'bg-press'}`}>
      <p className={`text-[14px] font-medium ${tone === 'user' ? 'text-white' : 'text-ink'}`}>
        {part.question}
      </p>
      <ul className="mt-2 space-y-1.5">
        {part.options.map((opt) => {
          const active = part.selectedId === opt.id
          return (
            <li
              key={opt.id}
              className={`flex items-center justify-between rounded-2xl px-3 py-2 text-[14px] ${
                active
                  ? tone === 'user'
                    ? 'bg-white text-ink'
                    : 'bg-surface text-ink ring-1 ring-ink/10'
                  : tone === 'user'
                    ? 'text-white/75'
                    : 'text-muted'
              }`}
            >
              <span>{opt.label}</span>
              {active && (
                <span className={`ml-2 text-[12px] ${tone === 'user' ? 'text-muted' : 'text-accent'}`}>
                  ✓ 已选择
                </span>
              )}
            </li>
          )
        })}
      </ul>
    </div>
  )
}

/** QA 多选卡。 */
export function QaMultiSelectPart({
  part,
  tone,
}: {
  part: Extract<MessagePart, { type: 'qa_multi_select' }>
  tone: PartTone
}) {
  const selected = new Set(part.selectedIds ?? [])
  return (
    <div className={`mt-2 rounded-2xl p-3 ${tone === 'user' ? 'bg-white/10' : 'bg-press'}`}>
      <p className={`text-[14px] font-medium ${tone === 'user' ? 'text-white' : 'text-ink'}`}>
        {part.question}
      </p>
      <ul className="mt-2 space-y-1.5">
        {part.options.map((opt) => {
          const active = selected.has(opt.id)
          return (
            <li
              key={opt.id}
              className={`flex items-center justify-between rounded-2xl px-3 py-2 text-[14px] ${
                active
                  ? tone === 'user'
                    ? 'bg-white text-ink'
                    : 'bg-surface text-ink ring-1 ring-ink/10'
                  : tone === 'user'
                    ? 'text-white/75'
                    : 'text-muted'
              }`}
            >
              <span>{opt.label}</span>
              {active && (
                <span className={`ml-2 text-[12px] ${tone === 'user' ? 'text-muted' : 'text-accent'}`}>
                  ✓
                </span>
              )}
            </li>
          )
        })}
      </ul>
    </div>
  )
}

/** 附件片段。 */
export function AttachmentPart({
  part,
  tone,
}: {
  part: Extract<MessagePart, { type: 'attachment' }>
  tone: PartTone
}) {
  return (
    <div className={`mt-2 rounded-2xl px-3 py-2 ${tone === 'user' ? 'bg-white/10' : 'bg-press'}`}>
      <p className={`text-[14px] font-medium ${tone === 'user' ? 'text-white' : 'text-ink'}`}>
        {part.name ?? part.fileId}
      </p>
      <p className={`mt-0.5 text-[12px] ${tone === 'user' ? 'text-white/60' : 'text-muted'}`}>
        {part.mimeType}
        {part.sizeBytes !== undefined ? ` · ${part.sizeBytes} bytes` : ''}
      </p>
    </div>
  )
}

/** 连接器授权卡。 */
export function ConnectorAuthCard({
  part,
  tone,
}: {
  part: Extract<MessagePart, { type: 'connector_auth_card' }>
  tone: PartTone
}) {
  const statusLabel: Record<Extract<MessagePart, { type: 'connector_auth_card' }>['status'], string> = {
    init: '未授权',
    connected: '已连接',
    failed: '连接失败',
    expired: '已过期',
  }
  return (
    <div className={`mt-2 rounded-2xl p-3 ${tone === 'user' ? 'bg-white/10' : 'bg-press'}`}>
      <p className={`text-[14px] font-medium ${tone === 'user' ? 'text-white' : 'text-ink'}`}>
        {part.connectorName} · {statusLabel[part.status]}
      </p>
      {part.authUrl !== undefined && (
        <a
          href={part.authUrl}
          className="mt-2 inline-block rounded-2xl bg-ink px-3.5 py-1.5 text-[12px] font-medium text-white"
        >
          去授权
        </a>
      )}
    </div>
  )
}

/** 按类型分发渲染。 */
export function MessagePartView({ part, tone = 'assistant' }: { part: MessagePart; tone?: PartTone }) {
  switch (part.type) {
    case 'text':
      return <TextPart part={part} tone={tone} />
    case 'attachment':
      return <AttachmentPart part={part} tone={tone} />
    case 'qa_single_select':
      return <QaSingleSelectPart part={part} tone={tone} />
    case 'qa_multi_select':
      return <QaMultiSelectPart part={part} tone={tone} />
    case 'connector_auth_card':
      return <ConnectorAuthCard part={part} tone={tone} />
  }
}