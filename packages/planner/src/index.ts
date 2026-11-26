/**
 * Planner —— 目标拆解器。
 * 输入 createTaskRequest（goal），调用 llm 把目标拆成 taskStepSchema 步骤序列。
 * 校验策略（自包含，不依赖 llm 之外的任何东西）：
 *  - llm 产出必须是 JSON（宽松解析：剥离 ```json fence）；
 *  - 步骤必须全部满足 taskStepSchema（非法步骤整体拒绝）；
 *  - 步骤 id 唯一、seq 从 0 起连续、title 非空（schema 已保证非空，这里补连续性）。
 */
import { fail, ok } from '@pa/contract'
import type { Envelope } from '@pa/contract'
import { taskStepSchema } from '@pa/contract'
import type { CreateTaskRequest, TaskStep } from '@pa/contract'
import type { LlmProvider } from '@pa/llm'
import { LlmError } from '@pa/llm'

/** llm 原始产出到步骤序列的解析结果。 */
export interface ParsePlanResult {
  steps: TaskStep[]
  /** 请求发给 llm 的消息（测试/日志用）。 */
  messages: unknown[]
}

/** Planner 选项。 */
export interface PlannerOptions {
  /** 产出步骤的 id 前缀。 */
  stepIdPrefix?: string
  /** 交给 llm 的系统提示词。 */
  systemPrompt?: string
}

const PLANNER_SYSTEM_PROMPT = `你是高效的任务规划与拆解专家。请将用户的目标拆解为逻辑递进、可直接落地的最小步骤序列。
严格只输出一个合法 JSON 对象，不要输出任何额外解释或前后缀文字：
{"steps":[{"title":"步骤标题"},{"title":"步骤标题"}]}
拆解准则：
1. 步骤数量控制在 1..5 条：简单单步目标只给 1 条，不强行凑数；复杂目标按「准备/获取 → 核心处理 → 核验输出」拆解。
2. 每个 title 必须以明确动词开头、简短具体（建议 4–24 字）、不含“1.”“第一步：”等序号前缀。`

/** 解析模型输出的文本 → TaskStep[]。宽松：容忍围栏与多余字段。 */
export function parsePlanSteps(raw: string, stepIdPrefix = 'step_'): TaskStep[] {
  const cleaned = extractJson(raw)
  if (cleaned === null) {
    throw new LlmError('planner.malformed_response', '模型输出不是可解析的 JSON')
  }

  let parsed: unknown
  try {
    parsed = JSON.parse(cleaned)
  } catch (error) {
    throw new LlmError(
      'planner.malformed_response',
      `模型输出 JSON 解析失败: ${error instanceof Error ? error.message : String(error)}`,
    )
  }

  if (typeof parsed !== 'object' || parsed === null) {
    throw new LlmError('planner.malformed_response', '模型输出不是对象')
  }
  const stepsValue = (parsed as { steps?: unknown }).steps
  if (!Array.isArray(stepsValue)) {
    throw new LlmError('planner.malformed_response', '模型输出缺少 steps 数组')
  }

  const steps: TaskStep[] = []
  for (let index = 0; index < stepsValue.length; index += 1) {
    const item = stepsValue[index]
    if (typeof item !== 'object' || item === null) {
      throw new LlmError('planner.malformed_response', `步骤 ${index} 不是对象`)
    }
    const parsedStep = taskStepSchema.safeParse({
      id: `${stepIdPrefix}${index}`,
      seq: index,
      title: (item as { title?: unknown }).title,
      status: 'pending',
    })
    if (!parsedStep.success) {
      throw new LlmError('planner.invalid_step', `步骤 ${index} 非法: ${parsedStep.error.message}`)
    }
    steps.push(parsedStep.data)
  }

  if (steps.length === 0) {
    throw new LlmError('planner.invalid_step', '拆解结果没有任何步骤')
  }

  return normalizeSteps(steps)
}

/** 提取 JSON：优先整体，其次围栏内，最后首 { 到末 }。失败返回 null。 */
function extractJson(raw: string): string | null {
  const trimmed = raw.trim()
  if (trimmed === '') return null

  const fenced = /```(?:json)?\s*([\s\S]*?)```/i.exec(trimmed)
  if (fenced !== null && fenced[1] !== undefined) return fenced[1].trim()

  const start = trimmed.indexOf('{')
  const end = trimmed.lastIndexOf('}')
  if (start >= 0 && end > start) return trimmed.slice(start, end + 1)

  return trimmed
}

/** 归一化：seq 从 0 起连续、id 唯一、title 非空。 */
function normalizeSteps(steps: TaskStep[]): TaskStep[] {
  const out: TaskStep[] = []
  const seenIds = new Set<string>()
  for (let index = 0; index < steps.length; index += 1) {
    const step = steps[index]
    if (step === undefined) continue
    if (step.title.trim() === '') {
      throw new LlmError('planner.invalid_step', `步骤 ${index} 标题为空`)
    }
    const id = step.id
    if (seenIds.has(id)) {
      throw new LlmError('planner.invalid_step', `步骤 id 重复: ${id}`)
    }
    seenIds.add(id)
    out.push({
      id,
      seq: index,
      title: step.title.trim(),
      status: 'pending',
    })
  }
  return out
}

export class Planner {
  private readonly llm: LlmProvider
  private readonly stepIdPrefix: string
  private readonly systemPrompt: string

  constructor(llm: LlmProvider, options: PlannerOptions = {}) {
    this.llm = llm
    this.stepIdPrefix = options.stepIdPrefix ?? 'step_'
    this.systemPrompt = options.systemPrompt ?? PLANNER_SYSTEM_PROMPT
  }

  /** 把 createTaskRequest.goal 拆成步骤序列。 */
  async plan(request: CreateTaskRequest): Promise<Envelope<{ steps: TaskStep[]; messages: unknown[] }>> {
    const messages = [
      { role: 'system' as const, content: this.systemPrompt },
      { role: 'user' as const, content: `目标：${request.title}\n详细需求：${request.goal}` },
    ]
    try {
      const completion = await this.llm.complete(messages, {
        tools: [],
        temperature: 0.2,
        maxTokens: 1024,
      })
      const steps = parsePlanSteps(completion.text, this.stepIdPrefix)
      return ok({ steps, messages })
    } catch (error) {
      if (error instanceof LlmError) {
        return fail(error.code, error.message, { retryable: error.retryable })
      }
      return fail('planner.internal_error', error instanceof Error ? error.message : String(error))
    }
  }
}
