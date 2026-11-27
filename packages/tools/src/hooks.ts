import type { InvocationResult } from '@pa/contract'
import type { PermissionMode } from './security.js'

/**
 * 工具调用生命周期钩子事件类型（对齐 claw-code PreToolUse / PostToolUse / PostToolUseFailure）。
 */
export type ToolHookEvent = 'PreToolUse' | 'PostToolUse' | 'PostToolUseFailure'

export interface ToolHookContext {
  invocationId: string
  capabilityId: string
  args: Record<string, unknown>
  permissionMode?: PermissionMode
  sessionId?: string
  taskId?: string
  metadata?: Record<string, unknown>
}

export type PreToolUseResult =
  | { action: 'allow' }
  | { action: 'deny'; reason?: string }
  | { action: 'modify'; modifiedArgs: Record<string, unknown> }

export type PreToolUseHook = (
  ctx: ToolHookContext,
) => PreToolUseResult | void | Promise<PreToolUseResult | void>

export type PostToolUseHook = (
  ctx: ToolHookContext & { result: InvocationResult },
) => void | Promise<void>

export type PostToolUseFailureHook = (
  ctx: ToolHookContext & { result: InvocationResult },
) => void | Promise<void>

/**
 * 工具生命周期钩子执行器。
 * - `PreToolUse`: 按注册顺序执行，可放行、修改参数或拦截。
 * - `PostToolUse` / `PostToolUseFailure`: 在执行结果确定后通知观察者（单个钩子抛错不影响主流程）。
 */
export class ToolHookRunner {
  readonly #preHooks: PreToolUseHook[] = []
  readonly #postHooks: PostToolUseHook[] = []
  readonly #failureHooks: PostToolUseFailureHook[] = []

  onPreToolUse(hook: PreToolUseHook): () => void {
    this.#preHooks.push(hook)
    return () => {
      const idx = this.#preHooks.indexOf(hook)
      if (idx !== -1) {
        this.#preHooks.splice(idx, 1)
      }
    }
  }

  onPostToolUse(hook: PostToolUseHook): () => void {
    this.#postHooks.push(hook)
    return () => {
      const idx = this.#postHooks.indexOf(hook)
      if (idx !== -1) {
        this.#postHooks.splice(idx, 1)
      }
    }
  }

  onPostToolUseFailure(hook: PostToolUseFailureHook): () => void {
    this.#failureHooks.push(hook)
    return () => {
      const idx = this.#failureHooks.indexOf(hook)
      if (idx !== -1) {
        this.#failureHooks.splice(idx, 1)
      }
    }
  }

  async runPreToolUse(ctx: ToolHookContext): Promise<{
    allowed: boolean
    args: Record<string, unknown>
    reason?: string
  }> {
    let currentArgs: Record<string, unknown> = { ...ctx.args }
    for (const hook of [...this.#preHooks]) {
      try {
        const decision = await hook({ ...ctx, args: currentArgs })
        if (!decision || decision.action === 'allow') {
          continue
        }
        if (decision.action === 'deny') {
          return {
            allowed: false,
            args: currentArgs,
            reason: decision.reason ?? `PreToolUse 钩子拦截了 ${ctx.capabilityId}`,
          }
        }
        if (decision.action === 'modify') {
          currentArgs = { ...decision.modifiedArgs }
        }
      } catch (err) {
        const message = err instanceof Error ? err.message : String(err)
        return {
          allowed: false,
          args: currentArgs,
          reason: `PreToolUse 钩子执行异常: ${message}`,
        }
      }
    }
    return { allowed: true, args: currentArgs }
  }

  async runPostToolUse(ctx: ToolHookContext & { result: InvocationResult }): Promise<void> {
    for (const hook of [...this.#postHooks]) {
      try {
        await hook(ctx)
      } catch {
        // 观察者钩子异常不覆盖已完成的工具结果
      }
    }
  }

  async runPostToolUseFailure(ctx: ToolHookContext & { result: InvocationResult }): Promise<void> {
    for (const hook of [...this.#failureHooks]) {
      try {
        await hook(ctx)
      } catch {
        // 失败钩子异常不覆盖原始错误返回
      }
    }
  }
}
