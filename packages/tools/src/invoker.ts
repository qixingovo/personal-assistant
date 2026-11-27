/**
 * 工具调用器 —— 对齐 Today 的 InvocationRequest/InvocationResult 语义：
 *   高风险未确认 → denied；超时 → timeout；参数非法 → invalid_args；
 *   handler 抛错 → invocation_failed；正常 → ok + result。
 *
 * 超时实现：Promise.race 于 handler 结果与定时器；handler 没超时后返回
 * 的结果被静默丢弃（不产生第二次 write）。
 */
import {
  PA_ERROR_CODES,
  requiresConfirmation,
  type InvocationRequest,
  type InvocationResult,
} from '@pa/contract'
import { compileInputSchema } from './validate.js'
import type { ToolRegistration } from './registry.js'
import { ToolRegistryError } from './registry.js'
import { ApprovalTokenStore, privilegeRank, type PermissionMode } from './security.js'
import { ToolHookRunner, type ToolHookContext } from './hooks.js'

/** 门禁策略：验证通过（或未配置验证器）才放行；否则抛 ToolRegistryError。 */
export type ConfirmationGate = (args: Record<string, unknown>) => boolean | Promise<boolean>

/** 调用器依赖：注册表（可注入，测试用假注册表）。 */
export interface InvokerDeps {
  /** 按 id 取注册项；不存在返回 undefined。 */
  get(id: string): ToolRegistration | undefined
}

export class ToolInvoker {
  readonly #deps: InvokerDeps
  /** 门禁策略，默认：清单要求确认则拒绝。 */
  #gate: ConfirmationGate | null = null
  /** 超时兜底：请求里没给 timeoutMs 时的默认值（毫秒）。 */
  #defaultTimeoutMs = 30_000
  /** 挂钟来源（可注入固定时钟做超时测试）。 */
  #now: () => number = () => Date.now()
  /** 可选分级权限模式（默认 null，完全保持既有门禁行为）。 */
  #permissionMode: PermissionMode | null = null
  /** 可选一次性审批令牌存储。 */
  #approvalStore: ApprovalTokenStore | null = null
  /** 可选工具生命周期钩子执行器。 */
  #hookRunner: ToolHookRunner | null = null
  /** 可选工具所需最低权限分类器。 */
  #requiredModeClassifier:
    | ((capabilityId: string, args: Record<string, unknown>) => PermissionMode)
    | null = null

  constructor(deps: InvokerDeps) {
    this.#deps = deps
  }

  /** 覆盖确认门禁策略（测试注入：按工具 id 放行/拒绝）。 */
  setConfirmationGate(gate: ConfirmationGate | null): void {
    this.#gate = gate
  }

  /** 覆盖默认超时（毫秒）。 */
  setDefaultTimeoutMs(ms: number): void {
    this.#defaultTimeoutMs = ms
  }

  /** 覆盖时钟（测试注入固定时间）。 */
  setClock(now: () => number): void {
    this.#now = now
  }

  /** 设置权限模式（read-only / workspace-write / danger-full-access / prompt / allow）。 */
  setPermissionMode(mode: PermissionMode | null): void {
    this.#permissionMode = mode
  }

  /** 注入一次性审批令牌存储。 */
  setApprovalStore(store: ApprovalTokenStore | null): void {
    this.#approvalStore = store
  }

  /** 注入 PreToolUse / PostToolUse / PostToolUseFailure 钩子执行器。 */
  setHookRunner(runner: ToolHookRunner | null): void {
    this.#hookRunner = runner
  }

  /** 注入工具所需最低权限分类器（按 capabilityId + args 判定所需 PermissionMode）。 */
  setRequiredModeClassifier(
    classifier: ((capabilityId: string, args: Record<string, unknown>) => PermissionMode) | null,
  ): void {
    this.#requiredModeClassifier = classifier
  }

  async #finalizeResult(
    hookCtx: ToolHookContext | null,
    result: InvocationResult,
  ): Promise<InvocationResult> {
    if (this.#hookRunner !== null && hookCtx !== null) {
      if (result.status === 'ok') {
        await this.#hookRunner.runPostToolUse({ ...hookCtx, result })
      } else {
        await this.#hookRunner.runPostToolUseFailure({ ...hookCtx, result })
      }
    }
    return result
  }

  /**
   * 执行一次工具调用。
   * 任何分支都返回合法的 InvocationResult，不向调用方抛错。
   */
  async invoke(
    request: InvocationRequest,
    context?: Partial<ToolHookContext>,
  ): Promise<InvocationResult> {
    const startedAt = this.#now()
    const { invocationId, capabilityId } = request
    let args: Record<string, unknown> = request.args ?? {}

    const registration = this.#deps.get(capabilityId)
    if (registration === undefined) {
      return {
        invocationId,
        capabilityId,
        status: 'error',
        errorCode: PA_ERROR_CODES.tool.notFound,
        errorMessage: `工具不存在：${capabilityId}`,
        durationMs: 0,
      }
    }

    const { entry, handler } = registration
    const effectiveMode = context?.permissionMode ?? this.#permissionMode ?? undefined
    const hookCtx: ToolHookContext = {
      invocationId,
      capabilityId,
      args,
      permissionMode: effectiveMode,
      sessionId: context?.sessionId,
      taskId: context?.taskId,
      metadata: context?.metadata,
    }

    // 0.5) 分级权限校验（若同时配置了 permissionMode 与 requiredModeClassifier）
    if (effectiveMode !== undefined && this.#requiredModeClassifier !== null) {
      const requiredMode = this.#requiredModeClassifier(capabilityId, args)
      if (privilegeRank(effectiveMode) < privilegeRank(requiredMode)) {
        return this.#finalizeResult(hookCtx, {
          invocationId,
          capabilityId,
          status: 'error',
          errorCode: PA_ERROR_CODES.tool.denied,
          errorMessage: `权限模式 ${effectiveMode} 不足以执行需要 ${requiredMode} 的工具 ${capabilityId}`,
          durationMs: 0,
        })
      }
    }

    // 1) 确认门禁：优先核销一次性审批令牌，其次走 ConfirmationGate；均未放行 → denied。
    if (requiresConfirmation(entry.riskLevel) || entry.requiresConfirmation === true) {
      let allowed = false
      let denyReason = `工具 ${capabilityId} 需要用户确认`
      const approvalTokenId =
        typeof context?.metadata?.approvalTokenId === 'string'
          ? context.metadata.approvalTokenId
          : undefined

      if (approvalTokenId !== undefined && this.#approvalStore !== null) {
        const consumed = this.#approvalStore.consume(approvalTokenId, capabilityId, args)
        allowed = consumed.ok
        if (!consumed.ok && consumed.reason) {
          denyReason = consumed.reason
        }
      } else if (this.#gate !== null) {
        try {
          allowed = await this.#gate(args)
        } catch {
          allowed = false
        }
      }

      if (!allowed) {
        return this.#finalizeResult(hookCtx, {
          invocationId,
          capabilityId,
          status: 'error',
          errorCode: PA_ERROR_CODES.tool.denied,
          errorMessage: denyReason,
          durationMs: 0,
        })
      }
    }

    // 1.5) PreToolUse 钩子：可放行、修改参数或拦截。
    if (this.#hookRunner !== null) {
      const pre = await this.#hookRunner.runPreToolUse(hookCtx)
      if (!pre.allowed) {
        return this.#finalizeResult(hookCtx, {
          invocationId,
          capabilityId,
          status: 'error',
          errorCode: PA_ERROR_CODES.tool.denied,
          errorMessage: pre.reason ?? `PreToolUse 钩子拦截了工具 ${capabilityId}`,
          durationMs: 0,
        })
      }
      args = pre.args
      hookCtx.args = args
    }

    // 2) 参数校验：优先用注册时给的 argsSchema，其次用 inputSchema 编译。
    let parsedArgs: unknown
    if (registration.argsSchema !== undefined) {
      const checked = registration.argsSchema.safeParse(args)
      if (!checked.success) {
        return {
          invocationId,
          capabilityId,
          status: 'error',
          errorCode: PA_ERROR_CODES.tool.invalidArgs,
          errorMessage: `参数校验失败：${checked.error.issues
            .map((i) => `${i.path.join('.') || '<root>'} ${i.message}`)
            .join('; ')}`,
          durationMs: 0,
        }
      }
      parsedArgs = checked.data
    } else {
      const compiled = compileInputSchema(entry.inputSchema)
      const checked = compiled.safeParse(args)
      if (!checked.success) {
        return {
          invocationId,
          capabilityId,
          status: 'error',
          errorCode: PA_ERROR_CODES.tool.invalidArgs,
          errorMessage: `参数校验失败：${checked.error.issues
            .map((i) => `${i.path.join('.') || '<root>'} ${i.message}`)
            .join('; ')}`,
          durationMs: 0,
        }
      }
      parsedArgs = checked.data
    }

    // 3) 执行：超时用 race；handler 抛错 → invocation_failed。
    // 超时优先级：请求级 timeoutMs > 清单 timeoutMs > 调用器默认。
    const timeoutMs =
      request.timeoutMs ??
      entry.timeoutMs ??
      this.#defaultTimeoutMs

    /** 超时哨兵：只有 timer 会 resolve 它，handler 不可能返回它。 */
    const TIMEOUT_SENTINEL = Symbol('tool-invocation-timeout')

    const timer = new Promise<typeof TIMEOUT_SENTINEL>((resolve) => {
      setTimeout(() => {
        resolve(TIMEOUT_SENTINEL)
      }, timeoutMs)
    })

    let outcome: { ok: true; value: unknown } | { ok: false; error: unknown } | { timedOut: true }
    try {
      const value = await Promise.race([Promise.resolve(handler(parsedArgs as never)), timer])
      if (value === TIMEOUT_SENTINEL) {
        outcome = { timedOut: true }
      } else {
        outcome = { ok: true, value }
      }
    } catch (error) {
      outcome = { ok: false, error }
    }

    const durationMs = Math.max(0, this.#now() - startedAt)

    if ('timedOut' in outcome) {
      return this.#finalizeResult(hookCtx, {
        invocationId,
        capabilityId,
        status: 'error',
        errorCode: PA_ERROR_CODES.tool.timeout,
        errorMessage: `工具 ${capabilityId} 执行超时（${timeoutMs}ms）`,
        durationMs,
      })
    }

    if (!outcome.ok) {
      const message =
        outcome.error instanceof Error ? outcome.error.message : '未知错误'
      return this.#finalizeResult(hookCtx, {
        invocationId,
        capabilityId,
        status: 'error',
        errorCode: PA_ERROR_CODES.tool.invocationFailed,
        errorMessage: message,
        durationMs,
      })
    }

    return this.#finalizeResult(hookCtx, {
      invocationId,
      capabilityId,
      status: 'ok',
      result: outcome.value,
      durationMs,
    })
  }
}

export { ToolRegistryError }
