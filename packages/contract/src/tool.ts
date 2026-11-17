/**
 * 工具契约 —— 对齐 Today 的工具三件套：
 *   ai.today.tools.ToolManifestEntry（含 inputSchema/outputSchema/riskLevel）
 *   ai.today.tools.InvocationRequest（invocationId/capabilityId/args/timeoutMs/seq）
 *   InvocationResultPayload（progress / result / error 三态）
 * 高风险工具必须走确认门（requiresConfirmation）。
 */
import { z } from 'zod'

/** 风险等级：决定是否需要用户确认（Today RiskLevel 4 档）。 */
export const RISK_LEVELS = ['low', 'medium', 'high', 'critical'] as const
export const riskLevelSchema = z.enum(RISK_LEVELS)
export type RiskLevel = z.infer<typeof riskLevelSchema>

/** 需要显式确认的最低风险级。 */
export function requiresConfirmation(level: RiskLevel): boolean {
  return level === 'high' || level === 'critical'
}

/**
 * 工具清单项 —— 注册表自检与 agent 选工具的唯一依据。
 * inputSchema/outputSchema 存 JSON Schema 片段（record），不在这里递归建模。
 */
export const toolManifestEntrySchema = z
  .object({
    id: z.string().min(1),
    name: z.string().min(1),
    description: z.string().min(1),
    inputSchema: z.record(z.string(), z.unknown()).default({}),
    outputSchema: z.record(z.string(), z.unknown()).optional(),
    riskLevel: riskLevelSchema,
    /** 默认由 riskLevel 推导，允许工具显式覆盖。 */
    requiresConfirmation: z.boolean().optional(),
    /** 执行超时（毫秒）。 */
    timeoutMs: z.number().int().positive().default(30_000),
  })
  .strict()

export type ToolManifestEntry = z.infer<typeof toolManifestEntrySchema>

/** 调用请求。 */
export const invocationRequestSchema = z
  .object({
    invocationId: z.string().min(1),
    capabilityId: z.string().min(1),
    args: z.record(z.string(), z.unknown()).default({}),
    timeoutMs: z.number().int().positive().optional(),
    seq: z.number().int().nonnegative().optional(),
  })
  .strict()

export type InvocationRequest = z.infer<typeof invocationRequestSchema>

/** 调用状态三态。 */
export const INVOCATION_STATUSES = ['ok', 'error', 'aborted'] as const
export const invocationStatusSchema = z.enum(INVOCATION_STATUSES)
export type InvocationStatus = z.infer<typeof invocationStatusSchema>

/** 调用结果。 */
export const invocationResultSchema = z
  .object({
    invocationId: z.string().min(1),
    capabilityId: z.string().min(1),
    status: invocationStatusSchema,
    result: z.unknown().optional(),
    errorCode: z.string().optional(),
    errorMessage: z.string().optional(),
    durationMs: z.number().int().nonnegative().optional(),
  })
  .strict()
  .superRefine((value, ctx) => {
    if (value.status === 'error' && value.errorCode === undefined) {
      ctx.addIssue({ code: z.ZodIssueCode.custom, path: ['errorCode'], message: 'error 状态必须给 errorCode' })
    }
    if (value.status === 'ok' && value.errorCode !== undefined) {
      ctx.addIssue({ code: z.ZodIssueCode.custom, path: ['errorCode'], message: 'ok 状态不应带 errorCode' })
    }
  })

export type InvocationResult = z.infer<typeof invocationResultSchema>

/** 进度上报（长任务用）。 */
export const invocationProgressSchema = z
  .object({
    invocationId: z.string().min(1),
    progress: z.number().min(0).max(1),
    message: z.string().optional(),
  })
  .strict()

export type InvocationProgress = z.infer<typeof invocationProgressSchema>
