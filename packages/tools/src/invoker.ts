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

  /**
   * 执行一次工具调用。
   * 任何分支都返回合法的 InvocationResult，不向调用方抛错。
   */
  async invoke(request: InvocationRequest): Promise<InvocationResult> {
    const startedAt = this.#now()
    const { invocationId, capabilityId, args = {} } = request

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

    // 1) 确认门禁：清单要求确认且门禁未放行 → denied。
    if (requiresConfirmation(entry.riskLevel) || entry.requiresConfirmation === true) {
      let allowed: boolean
      if (this.#gate !== null) {
        try {
          allowed = await this.#gate(args)
        } catch {
          allowed = false
        }
      } else {
        allowed = false
      }
      if (!allowed) {
        return {
          invocationId,
          capabilityId,
          status: 'error',
          errorCode: PA_ERROR_CODES.tool.denied,
          errorMessage: `工具 ${capabilityId} 需要用户确认`,
          durationMs: 0,
        }
      }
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
      return {
        invocationId,
        capabilityId,
        status: 'error',
        errorCode: PA_ERROR_CODES.tool.timeout,
        errorMessage: `工具 ${capabilityId} 执行超时（${timeoutMs}ms）`,
        durationMs,
      }
    }

    if (!outcome.ok) {
      const message =
        outcome.error instanceof Error ? outcome.error.message : '未知错误'
      return {
        invocationId,
        capabilityId,
        status: 'error',
        errorCode: PA_ERROR_CODES.tool.invocationFailed,
        errorMessage: message,
        durationMs,
      }
    }

    return {
      invocationId,
      capabilityId,
      status: 'ok',
      result: outcome.value,
      durationMs,
    }
  }
}

export { ToolRegistryError }
