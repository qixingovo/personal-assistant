import type { ChatMessage } from '@pa/contract'

/**
 * Trident 三级确定性上下文压缩（借鉴 claw-code compaction 模型）：
 * 1. Supersede：去重并压缩已被后续同名调用取代的旧工具结果；
 * 2. Collapse：折叠超出字符上限的历史工具长输出（保留首尾摘要）；
 * 3. Budget + 安全边界：按估算 token 上限裁剪头部，绝不在 assistant(toolCalls) 与其 tool 响应之间切断。
 */
export interface CompactionOptions {
  /** 允许的最大估算 token 预算，默认 24_000。 */
  tokenBudget?: number
  /** 无论预算如何尽量保留的尾部最新消息条数，默认 6。 */
  keepRecentMessages?: number
  /** 非尾部工具输出保留的最大字符数，默认 1200。 */
  maxToolResultChars?: number
  /** 字符到 token 的保守换算比，默认 4。 */
  charsPerToken?: number
  /** Stage 3 生成压缩摘要的前缀。 */
  summaryPrefix?: string
}

export interface CompactionStats {
  originalCount: number
  compactedCount: number
  droppedCount: number
  supersededToolResults: number
  collapsedTextParts: number
  repairedOrphanTools: number
  estimatedTokensBefore: number
  estimatedTokensAfter: number
}

const DEFAULT_TOKEN_BUDGET = 24_000
const DEFAULT_KEEP_RECENT = 6
const DEFAULT_MAX_TOOL_CHARS = 1200
const DEFAULT_CHARS_PER_TOKEN = 4

export function estimateChatMessageTokens(
  message: ChatMessage,
  charsPerToken = DEFAULT_CHARS_PER_TOKEN,
): number {
  let chars = 16 // 角色与元数据基础开销
  for (const part of message.parts) {
    if (part.type === 'text') {
      chars += part.text.length
    } else {
      chars += JSON.stringify(part).length
    }
  }
  if (message.toolCalls) {
    for (const call of message.toolCalls) {
      chars += call.capabilityId.length + JSON.stringify(call.args).length + 12
    }
  }
  return Math.max(1, Math.ceil(chars / Math.max(1, charsPerToken)))
}

export function estimateConversationTokens(
  messages: readonly ChatMessage[],
  charsPerToken = DEFAULT_CHARS_PER_TOKEN,
): number {
  let total = 0
  for (const msg of messages) {
    total += estimateChatMessageTokens(msg, charsPerToken)
  }
  return total
}

function messageText(msg: ChatMessage): string {
  return msg.parts
    .filter((p): p is { type: 'text'; text: string } => p.type === 'text')
    .map((p) => p.text)
    .join('\n')
}

function replaceMessageText(msg: ChatMessage, nextText: string): ChatMessage {
  const nonText = msg.parts.filter((p) => p.type !== 'text')
  return {
    ...msg,
    parts: [{ type: 'text', text: nextText }, ...nonText],
  }
}

function collapseLongText(text: string, maxChars: number): string {
  if (text.length <= maxChars) {
    return text
  }
  const headLen = Math.max(80, Math.floor(maxChars * 0.6))
  const tailLen = Math.max(40, Math.floor(maxChars * 0.25))
  const omitted = text.length - headLen - tailLen
  if (omitted <= 0) {
    return text
  }
  return `${text.slice(0, headLen)}\n... [已折叠 ${omitted} 字符] ...\n${text.slice(-tailLen)}`
}

/**
 * 保证消息序列中的 tool_call / tool_result 始终严格配对：
 * - 移除失去前置 assistant(toolCalls) 的孤立 `role: 'tool'` 消息；
 * - 若 assistant 携带了未收到 tool 响应的 callId，补齐已中断的合成 tool 消息并标记为 aborted。
 */
export function ensureToolCallIntegrity(messages: readonly ChatMessage[]): {
  messages: ChatMessage[]
  repairedCount: number
} {
  const out: ChatMessage[] = []
  const declaredCalls = new Map<string, string>() // callId -> capabilityId
  const resolvedCalls = new Set<string>()
  let repairedCount = 0

  for (const msg of messages) {
    if (msg.role === 'assistant' && msg.toolCalls && msg.toolCalls.length > 0) {
      for (const call of msg.toolCalls) {
        declaredCalls.set(call.callId, call.capabilityId)
      }
      out.push(msg)
      continue
    }

    if (msg.role === 'tool') {
      const callId = msg.targetId
      if (!callId || !declaredCalls.has(callId)) {
        repairedCount += 1
        continue
      }
      resolvedCalls.add(callId)
      out.push(msg)
      continue
    }

    out.push(msg)
  }

  // 检查是否仍有未收到 tool 响应的 assistant toolCalls，在紧邻其后或末尾补齐合成分支
  const missingCallIds = new Set<string>()
  for (const callId of declaredCalls.keys()) {
    if (!resolvedCalls.has(callId)) {
      missingCallIds.add(callId)
    }
  }

  if (missingCallIds.size === 0) {
    return { messages: out, repairedCount }
  }

  const normalized: ChatMessage[] = []
  const insertedFor = new Set<string>()

  for (let i = 0; i < out.length; i += 1) {
    const msg = out[i]!
    if (msg.role === 'assistant' && msg.toolCalls && msg.toolCalls.length > 0) {
      const updatedCalls = msg.toolCalls.map((c) =>
        missingCallIds.has(c.callId) && c.status === 'in_progress'
          ? { ...c, status: 'aborted' as const }
          : c,
      )
      normalized.push({ ...msg, toolCalls: updatedCalls })

      // 保留紧跟在后的已有 tool 响应，并在工具组结束后补齐缺失的 callId
      let j = i + 1
      while (j < out.length && out[j]!.role === 'tool') {
        normalized.push(out[j]!)
        j += 1
      }
      for (const call of updatedCalls) {
        if (missingCallIds.has(call.callId) && !insertedFor.has(call.callId)) {
          insertedFor.add(call.callId)
          repairedCount += 1
          normalized.push({
            id: `repair_${call.callId}`,
            role: 'tool',
            parts: [
              {
                type: 'text',
                text: JSON.stringify({
                  status: 'aborted',
                  capabilityId: call.capabilityId,
                  reason: '工具执行被中断或已被上下文压缩归档',
                }),
              },
            ],
            createdAt: msg.createdAt,
            targetId: call.callId,
          })
        }
      }
      i = j - 1
      continue
    }
    normalized.push(msg)
  }

  return { messages: normalized, repairedCount }
}

function findSafeTailBoundary(messages: readonly ChatMessage[], desiredStart: number): number {
  let idx = Math.max(0, Math.min(desiredStart, messages.length))
  // 若切点落在 tool 消息上，向前退到拥有该 tool 调用组的 assistant 消息之前
  while (idx > 0 && idx < messages.length && messages[idx]!.role === 'tool') {
    idx -= 1
  }
  // 若退到了一个带有 toolCalls 的 assistant，检查它的前置消息，确保不会把 tool 从 assistant 拆开
  // 如果当前恰好指在 assistant(toolCalls) 上，保留它是安全的（它的 tool 在它后面）；
  // 如果当前前一条就是 assistant(toolCalls)，而我们恰好落在它之后但又没有它的 tool，也不应拆分。
  if (idx > 0) {
    const prev = messages[idx - 1]!
    if (prev.role === 'assistant' && prev.toolCalls && prev.toolCalls.length > 0) {
      const neededIds = new Set(prev.toolCalls.map((c) => c.callId))
      const afterHasAny =
        idx < messages.length &&
        messages[idx]!.role === 'tool' &&
        messages[idx]!.targetId !== undefined &&
        neededIds.has(messages[idx]!.targetId!)
      if (afterHasAny) {
        idx -= 1
      }
    }
  }
  return idx
}

export function tridentCompact(
  messages: readonly ChatMessage[],
  options: CompactionOptions = {},
): { messages: ChatMessage[]; stats: CompactionStats } {
  const tokenBudget = options.tokenBudget ?? DEFAULT_TOKEN_BUDGET
  const keepRecentMessages = Math.max(1, options.keepRecentMessages ?? DEFAULT_KEEP_RECENT)
  const maxToolResultChars = Math.max(120, options.maxToolResultChars ?? DEFAULT_MAX_TOOL_CHARS)
  const charsPerToken = Math.max(1, options.charsPerToken ?? DEFAULT_CHARS_PER_TOKEN)
  const summaryPrefix = options.summaryPrefix ?? '[历史上下文压缩摘要]'

  const estimatedTokensBefore = estimateConversationTokens(messages, charsPerToken)
  let working = messages.map((m) => ({ ...m, parts: [...m.parts] }))
  const tailBoundary = findSafeTailBoundary(working, Math.max(0, working.length - keepRecentMessages))

  // 建立 callId -> 签名(capabilityId + canonical args) 映射，用于 Stage 1 Supersede
  const callSignatureById = new Map<string, { sig: string; capabilityId: string }>()
  const latestCallBySig = new Map<string, { msgIndex: number; callId: string }>()

  for (let i = 0; i < working.length; i += 1) {
    const msg = working[i]!
    if (msg.role === 'assistant' && msg.toolCalls) {
      for (const call of msg.toolCalls) {
        const sig = `${call.capabilityId}:${JSON.stringify(call.args)}`
        callSignatureById.set(call.callId, { sig, capabilityId: call.capabilityId })
        latestCallBySig.set(sig, { msgIndex: i, callId: call.callId })
      }
    }
  }

  let supersededToolResults = 0
  let collapsedTextParts = 0

  // Stage 1 (Supersede) + Stage 2 (Collapse) 仅作用于保护尾部之前的消息
  for (let i = 0; i < tailBoundary; i += 1) {
    const msg = working[i]!
    if (msg.role !== 'tool') {
      continue
    }
    const text = messageText(msg)
    const callMeta = msg.targetId ? callSignatureById.get(msg.targetId) : undefined
    if (callMeta) {
      const latest = latestCallBySig.get(callMeta.sig)
      if (latest && latest.callId !== msg.targetId && text.length > 80) {
        working[i] = replaceMessageText(
          msg,
          `[已被后续相同调用 (${callMeta.capabilityId}, callId=${latest.callId}) 覆盖]`,
        )
        supersededToolResults += 1
        continue
      }
    }

    if (text.length > maxToolResultChars) {
      working[i] = replaceMessageText(msg, collapseLongText(text, maxToolResultChars))
      collapsedTextParts += 1
    }
  }

  // Stage 3 (Budget + 安全边界裁剪)
  let droppedCount = 0
  if (estimateConversationTokens(working, charsPerToken) > tokenBudget && working.length > 1) {
    let sliceStart = findSafeTailBoundary(working, Math.max(1, working.length - keepRecentMessages))
    // 若保留 keepRecentMessages 仍然超预算，则逐步收紧保护窗口（最少保留最后 1 组完整回合）
    while (sliceStart > 0 && sliceStart < working.length) {
      const tailSlice = working.slice(sliceStart)
      const tailTokens = estimateConversationTokens(tailSlice, charsPerToken)
      if (tailTokens <= tokenBudget || sliceStart >= working.length - 1) {
        break
      }
      const nextTry = findSafeTailBoundary(working, sliceStart + 1)
      if (nextTry <= sliceStart) {
        break
      }
      sliceStart = nextTry
    }

    if (sliceStart > 0) {
      const dropped = working.slice(0, sliceStart)
      droppedCount = dropped.length
      const userGoals = dropped
        .filter((m) => m.role === 'user')
        .map((m) => messageText(m).replace(/\s+/g, ' ').slice(0, 100))
        .slice(-3)
      const toolsUsed = new Set<string>()
      for (const m of dropped) {
        if (m.role === 'assistant' && m.toolCalls) {
          for (const c of m.toolCalls) {
            toolsUsed.add(c.capabilityId)
          }
        }
      }
      const summaryLines = [
        `${summaryPrefix} 已压缩更早的 ${dropped.length} 条消息。`,
        ...(userGoals.length > 0 ? [`近期目标摘录: ${userGoals.join(' | ')}`] : []),
        ...(toolsUsed.size > 0 ? [`涉及工具: ${[...toolsUsed].join(', ')}`] : []),
      ]
      const summaryMsg: ChatMessage = {
        id: `compact_${dropped[0]!.id}`,
        role: 'user',
        parts: [{ type: 'text', text: summaryLines.join('\n') }],
        createdAt: dropped[0]!.createdAt,
      }
      working = [summaryMsg, ...working.slice(sliceStart)]
    }
  }

  const repaired = ensureToolCallIntegrity(working)
  const finalMessages = repaired.messages
  const estimatedTokensAfter = estimateConversationTokens(finalMessages, charsPerToken)

  return {
    messages: finalMessages,
    stats: {
      originalCount: messages.length,
      compactedCount: finalMessages.length,
      droppedCount,
      supersededToolResults,
      collapsedTextParts,
      repairedOrphanTools: repaired.repairedCount,
      estimatedTokensBefore,
      estimatedTokensAfter,
    },
  }
}
