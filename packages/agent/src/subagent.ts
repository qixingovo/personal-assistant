import {
  isOk,
  PA_ERROR_CODES,
  requiresConfirmation,
  type InvocationRequest,
  type InvocationResult,
  type ToolManifestEntry,
} from '@pa/contract'
import type { LlmProvider } from '@pa/llm'
import type { Planner } from '@pa/planner'
import { Agent, type AgentEventSink, type ToolExecutor } from './index.js'

/**
 * 角色化子智能体档案（借鉴 claw-code Explore / Plan / Verification / Implement 分层隔离）。
 */
export type SubagentRole = 'explore' | 'plan' | 'verification' | 'implement'

export interface SubagentRoleProfile {
  role: SubagentRole
  readOnly: boolean
  maxToolRounds: number
  deniedCapabilities: readonly string[]
  description: string
}

export const SUBAGENT_ROLE_PROFILES: Record<SubagentRole, SubagentRoleProfile> = {
  explore: {
    role: 'explore',
    readOnly: true,
    maxToolRounds: 6,
    deniedCapabilities: ['note.save', 'file.write', 'file.edit', 'git.commit', 'shell.exec'],
    description: '只读调研与检索，禁止执行任何状态修改或写文件操作。',
  },
  plan: {
    role: 'plan',
    readOnly: true,
    maxToolRounds: 4,
    deniedCapabilities: ['note.save', 'file.write', 'file.edit', 'git.commit', 'shell.exec'],
    description: '只读架构分析与步骤规划，不得直接改动外部状态。',
  },
  verification: {
    role: 'verification',
    readOnly: true,
    maxToolRounds: 6,
    deniedCapabilities: ['note.save', 'file.write', 'file.edit', 'git.commit'],
    description: '聚焦测试、检查与差异核验，禁止修改源码或笔记。',
  },
  implement: {
    role: 'implement',
    readOnly: false,
    maxToolRounds: 10,
    deniedCapabilities: [],
    description: '具备工作区实施能力，在指定目标与路径范围内完成修改。',
  },
}

/** 标准化任务数据包（父协调器 -> 子 Agent 契约）。 */
export interface TaskPacket {
  taskId: string
  role: SubagentRole
  goal: string
  scopePaths?: string[]
  allowedCapabilities?: string[]
  deniedCapabilities?: string[]
  maxRounds?: number
  context?: string
}

/** 标准化子 Agent 执行回执。 */
export interface SubagentReport {
  taskId: string
  role: SubagentRole
  status: 'completed' | 'failed' | 'denied'
  summary: string
  changedPaths: string[]
  capabilitiesUsed: string[]
  deniedCalls: Array<{ capabilityId: string; reason: string }>
  tracesCount: number
  durationMs: number
  errorMessage?: string
}

const MUTATING_CAPABILITY_PATTERN = /(?:write|edit|save|delete|remove|create|commit|push|patch|update)/i

function extractCandidatePath(args: Record<string, unknown>): string | undefined {
  for (const key of ['path', 'filePath', 'file', 'targetPath', 'dir']) {
    const val = args[key]
    if (typeof val === 'string' && val.trim().length > 0) {
      return val.trim().replace(/\\/g, '/').replace(/^\.\//, '')
    }
  }
  return undefined
}

function isPathAllowedByScope(candidate: string, scopePaths: readonly string[]): boolean {
  if (scopePaths.length === 0) {
    return true
  }
  const normalized = candidate.replace(/\\/g, '/').replace(/^\.\//, '')
  if (normalized.includes('..')) {
    return false
  }
  return scopePaths.some((rawScope) => {
    const scope = rawScope.replace(/\\/g, '/').replace(/^\.\//, '').replace(/\/+$/, '')
    return normalized === scope || normalized.startsWith(`${scope}/`)
  })
}

/**
 * 作用域受限的工具执行器包装器：在执行边界强制校验角色只读权限、白名单/黑名单及路径白名单。
 */
export class ScopedToolExecutor implements ToolExecutor {
  private readonly inner: ToolExecutor
  private readonly packet: TaskPacket
  private readonly toolMap: Map<string, ToolManifestEntry>
  readonly capabilitiesUsed: string[] = []
  readonly changedPaths: string[] = []
  readonly deniedCalls: Array<{ capabilityId: string; reason: string }> = []

  constructor(inner: ToolExecutor, packet: TaskPacket, tools: readonly ToolManifestEntry[]) {
    this.inner = inner
    this.packet = packet
    this.toolMap = new Map(tools.map((t) => [t.id, t]))
  }

  private checkPermission(request: InvocationRequest): string | undefined {
    const profile = SUBAGENT_ROLE_PROFILES[this.packet.role]
    const cap = request.capabilityId
    const manifest = this.toolMap.get(cap)

    if (
      profile.deniedCapabilities.includes(cap) ||
      this.packet.deniedCapabilities?.includes(cap)
    ) {
      return `角色 ${this.packet.role} 禁止调用 ${cap}`
    }

    if (
      this.packet.allowedCapabilities &&
      this.packet.allowedCapabilities.length > 0 &&
      !this.packet.allowedCapabilities.includes(cap)
    ) {
      return `工具 ${cap} 不在任务白名单内`
    }

    if (profile.readOnly) {
      if (
        (manifest && (requiresConfirmation(manifest.riskLevel) || manifest.requiresConfirmation)) ||
        MUTATING_CAPABILITY_PATTERN.test(cap)
      ) {
        return `只读角色 ${this.packet.role} 不允许调用潜在变更工具 ${cap}`
      }
    }

    if (this.packet.scopePaths && this.packet.scopePaths.length > 0) {
      const candidatePath = extractCandidatePath(request.args)
      if (candidatePath && !isPathAllowedByScope(candidatePath, this.packet.scopePaths)) {
        return `路径 ${candidatePath} 超出任务声明的作用域范围`
      }
    }

    return undefined
  }

  async execute(request: InvocationRequest): Promise<InvocationResult> {
    const denyReason = this.checkPermission(request)
    if (denyReason !== undefined) {
      this.deniedCalls.push({ capabilityId: request.capabilityId, reason: denyReason })
      return {
        invocationId: request.invocationId,
        capabilityId: request.capabilityId,
        status: 'error',
        errorCode: PA_ERROR_CODES.tool.denied,
        errorMessage: denyReason,
        durationMs: 0,
      }
    }

    this.capabilitiesUsed.push(request.capabilityId)
    const candidatePath = extractCandidatePath(request.args)
    if (candidatePath && MUTATING_CAPABILITY_PATTERN.test(request.capabilityId)) {
      if (!this.changedPaths.includes(candidatePath)) {
        this.changedPaths.push(candidatePath)
      }
    }
    return this.inner.execute(request)
  }
}

export interface SubagentRunnerOptions {
  llm: LlmProvider
  planner: Planner
  executor: ToolExecutor
  tools: ToolManifestEntry[]
  clock?: () => Date
  onEvent?: AgentEventSink
}

/**
 * 子智能体协调器：以角色隔离工具与独立会话执行单个 TaskPacket 或有序流水线。
 */
export class SubagentRunner {
  private readonly options: SubagentRunnerOptions

  constructor(options: SubagentRunnerOptions) {
    this.options = options
  }

  async runSubagent(packet: TaskPacket): Promise<SubagentReport> {
    const startedMs = (this.options.clock?.() ?? new Date()).getTime()
    const profile = SUBAGENT_ROLE_PROFILES[packet.role]
    const scopedExecutor = new ScopedToolExecutor(
      this.options.executor,
      packet,
      this.options.tools,
    )

    // 仅为子智能体暴露允许列表中的工具声明，减少越权幻觉
    const visibleTools = this.options.tools.filter((tool) => {
      if (
        profile.deniedCapabilities.includes(tool.id) ||
        profile.deniedCapabilities.includes(tool.name) ||
        packet.deniedCapabilities?.includes(tool.id) ||
        packet.deniedCapabilities?.includes(tool.name)
      ) {
        return false
      }
      if (packet.allowedCapabilities && packet.allowedCapabilities.length > 0) {
        return (
          packet.allowedCapabilities.includes(tool.id) ||
          packet.allowedCapabilities.includes(tool.name)
        )
      }
      if (
        profile.readOnly &&
        (requiresConfirmation(tool.riskLevel) ||
          tool.requiresConfirmation === true ||
          MUTATING_CAPABILITY_PATTERN.test(tool.id) ||
          MUTATING_CAPABILITY_PATTERN.test(tool.name))
      ) {
        return false
      }
      return true
    })

    const systemPromptLines = [
      `你是专注执行 [${packet.role}] 角色的子智能体。职责：${profile.description}`,
      packet.scopePaths && packet.scopePaths.length > 0
        ? `允许操作的作用域路径：${packet.scopePaths.join(', ')}`
        : '请严格聚焦于当前任务目标，不要擅自扩散范围。',
      '完成后请给出简洁、基于事实的执行摘要。',
    ]

    const agent = new Agent({
      llm: this.options.llm,
      planner: this.options.planner,
      executor: scopedExecutor,
      tools: visibleTools,
      systemPrompt: systemPromptLines.join('\n'),
      clock: this.options.clock,
      maxToolRounds: packet.maxRounds ?? profile.maxToolRounds,
      onEvent: this.options.onEvent,
    })

    const promptText = packet.context
      ? `任务目标：${packet.goal}\n\n上下文：\n${packet.context}`
      : packet.goal

    const res = await agent.sendMessage({ text: promptText })
    const endedMs = (this.options.clock?.() ?? new Date()).getTime()
    const durationMs = Math.max(0, endedMs - startedMs)

    if (!isOk(res) || !res.data) {
      return {
        taskId: packet.taskId,
        role: packet.role,
        status: 'failed',
        summary: '',
        changedPaths: scopedExecutor.changedPaths,
        capabilitiesUsed: scopedExecutor.capabilitiesUsed,
        deniedCalls: scopedExecutor.deniedCalls,
        tracesCount: agent.taskTraces.length,
        durationMs,
        errorMessage: res.message ?? '子智能体执行失败',
      }
    }

    const summaryText = res.data.response.message.parts
      .filter((p): p is { type: 'text'; text: string } => p.type === 'text')
      .map((p) => p.text)
      .join('\n')

    const status: SubagentReport['status'] =
      scopedExecutor.deniedCalls.length > 0 && agent.currentTask?.status === 'failed'
        ? 'denied'
        : agent.currentTask?.status === 'failed'
          ? 'failed'
          : 'completed'

    return {
      taskId: packet.taskId,
      role: packet.role,
      status,
      summary: summaryText,
      changedPaths: scopedExecutor.changedPaths,
      capabilitiesUsed: scopedExecutor.capabilitiesUsed,
      deniedCalls: scopedExecutor.deniedCalls,
      tracesCount: res.data.traces.length,
      durationMs,
    }
  }

  /**
   * 顺序执行分阶段流水线（如 explore -> implement -> verification），
   * 自动将前序摘要作为 downstream context 传递；若前置步骤失败则提前中止。
   */
  async runPipeline(packets: readonly TaskPacket[]): Promise<{
    reports: SubagentReport[]
    allSucceeded: boolean
  }> {
    const reports: SubagentReport[] = []
    const upstreamSummaries: string[] = []

    for (const packet of packets) {
      const mergedContext = [
        ...(packet.context ? [packet.context] : []),
        ...(upstreamSummaries.length > 0
          ? [`前置阶段结果：\n${upstreamSummaries.join('\n---\n')}`]
          : []),
      ].join('\n\n')

      const report = await this.runSubagent({
        ...packet,
        ...(mergedContext ? { context: mergedContext } : {}),
      })
      reports.push(report)

      if (report.status !== 'completed') {
        return { reports, allSucceeded: false }
      }
      if (report.summary) {
        upstreamSummaries.push(`[${report.role}/${report.taskId}] ${report.summary}`)
      }
    }

    return { reports, allSucceeded: reports.every((r) => r.status === 'completed') }
  }
}
