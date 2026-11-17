/**
 * 今日卡片生成器 —— 从真实领域数据组装卡片，而不是造样例。
 *
 * 设计来源：Today 的 today_page_card 是「一张卡 = 一个有数据版本的内容单元」。
 * 这里只做确定性的、可解释的生成：每条规则读一处真实数据，产出零或一张卡。
 * 不依赖 LLM（LLM 生成留给后续版本），因此生成结果可被测试完全断言。
 */
import type { Card, MemorySearchHit, MemoryTarget } from '@pa/contract'

/** 生成本次批次的输入（由调用方从各领域层取，生成器只管拼装）。 */
export interface CardGenInput {
  /** 自然日 YYYY-MM-DD，用于卡片 id 稳定性（同一天重复生成得到同一批 id）。 */
  naturalDay: string
  /** 记忆命中（按更新时间倒序），用于「记忆回顾」卡。 */
  recentMemories?: readonly MemorySearchHit[]
  /** 记忆目标列表，用于「记忆概览」卡。 */
  memoryTargets?: readonly MemoryTarget[]
  /** 最近对话的消息正文（已渲染成纯文本），用于「对话摘要」卡。 */
  recentMessages?: readonly string[]
  /** 今日待办/计划步骤标题。 */
  plannedSteps?: readonly string[]
}

/** 卡片幂等 id：同一天同一种卡得到同一个 id，重复生成不会堆积重复卡。 */
export function cardIdFor(naturalDay: string, slot: string): string {
  return `${naturalDay}-${slot}`
}

/** 截断到 max 个字符，超出补省略号。 */
function clip(text: string, max: number): string {
  const flat = text.replace(/\s+/g, ' ').trim()
  return flat.length <= max ? flat : `${flat.slice(0, max)}…`
}

/**
 * 「记忆概览」卡：有多少条记忆、几条是用户画像。
 * 没有任何记忆时不生成（避免空卡占屏）。
 */
function memoryOverviewCard(input: CardGenInput): Card | undefined {
  const targets = input.memoryTargets ?? []
  if (targets.length === 0) return undefined
  const aboutUser = targets.filter((t) => t.kind === 'aboutUser').length
  const files = targets.length - aboutUser
  return {
    id: cardIdFor(input.naturalDay, 'memory-overview'),
    kind: 'today_page_card',
    widgetId: 'memory.overview',
    title: '记忆概览',
    dataRevision: 0,
    schemaVersion: 1,
    data: {
      total: targets.length,
      aboutUser,
      files,
      caption:
        aboutUser > 0
          ? `共 ${targets.length} 条记忆，其中 ${aboutUser} 条是用户画像${files > 0 ? `，${files} 个记忆文件` : ''}`
          : `共 ${targets.length} 条记忆`,
    },
  }
}

/**
 * 「记忆回顾」卡：把最近更新的记忆摘出来。
 * 取前 3 条，每条给出所属目标名与截断片段。
 */
function memoryRecallCard(input: CardGenInput): Card | undefined {
  const memories = input.recentMemories ?? []
  if (memories.length === 0) return undefined
  const items = memories.slice(0, 3).map((hit) => ({
    name: hit.target.kind === 'aboutUser' ? '关于我' : (hit.target.path ?? '记忆'),
    snippet: clip(hit.snippet, 80),
  }))
  return {
    id: cardIdFor(input.naturalDay, 'memory-recall'),
    kind: 'today_page_card',
    widgetId: 'memory.recall',
    title: `最近记住的 ${items.length} 件事`,
    dataRevision: 0,
    schemaVersion: 1,
    data: { items },
  }
}

/**
 * 可展示的消息：非空，且至少含一个字母或数字。
 *
 * 背景：客户端输入法失败（例如 adb 输入中文）会产生 "??" 这类纯标点消息，
 * 它是传输噪声而不是对话内容，不该出现在今日卡里。
 * 注意不按长度过滤 ——「好」「嗯」这类单字回复是合法内容。
 */
function isUsableMessage(text: string): boolean {
  const flat = text.replace(/\s+/g, ' ').trim()
  if (flat.length === 0) return false
  return /[\p{L}\p{N}]/u.test(flat)
}

/**
 * 「对话摘要」卡：最近几条消息的开头，用于快速回到上下文。
 * 只取最后 3 条，避免长文本把卡片撑爆。
 *
 * 先过滤噪声、再按原文去重：mock provider 回复是固定文本，
 * 同一句话连发两次不应在卡里堆两遍。count 仍是有效消息总数（去重前）。
 */
function conversationCard(input: CardGenInput): Card | undefined {
  const messages = input.recentMessages ?? []
  const seen = new Set<string>()
  const unique: string[] = []
  let usableCount = 0
  for (const text of messages) {
    if (!isUsableMessage(text)) continue
    usableCount += 1
    const key = text.replace(/\s+/g, ' ').trim()
    if (seen.has(key)) continue
    seen.add(key)
    unique.push(text)
  }
  if (unique.length === 0) return undefined
  const items = unique.slice(-3).map((text) => clip(text, 70))
  return {
    id: cardIdFor(input.naturalDay, 'conversation-recent'),
    kind: 'today_page_card',
    widgetId: 'chat.recent',
    title: '刚才聊到',
    dataRevision: 0,
    schemaVersion: 1,
    data: { items, count: usableCount },
  }
}

/**
 * 「计划步骤」卡：本次任务的拆解步骤。
 * 让用户看到 agent 打算怎么做，而不是只有黑盒结果。
 */
function planCard(input: CardGenInput): Card | undefined {
  const steps = input.plannedSteps ?? []
  if (steps.length === 0) return undefined
  return {
    id: cardIdFor(input.naturalDay, 'plan-steps'),
    kind: 'today_page_card',
    widgetId: 'plan.steps',
    title: `本次计划 ${steps.length} 步`,
    dataRevision: 0,
    schemaVersion: 1,
    data: {
      steps: steps.map((title, index) => ({ seq: index, title: clip(title, 50) })),
    },
  }
}

/**
 * 生成今日卡片。
 *
 * 顺序即展示顺序：计划 → 记忆回顾 → 记忆概览 → 对话摘要。
 * 全部规则都不产生卡时返回空数组（调用方据此显示「今天还没有卡片」）。
 */
export function generateCards(input: CardGenInput): Card[] {
  const builders = [planCard, memoryRecallCard, memoryOverviewCard, conversationCard]
  const out: Card[] = []
  for (const build of builders) {
    const card = build(input)
    if (card !== undefined) out.push(card)
  }
  return out
}
