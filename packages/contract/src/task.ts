/**
 * 任务契约 —— 对齐 Today：
 *   ai.today.cloud.repository.TaskListItem / TaskStep / TaskTrace / TaskItemStatus / ScheduleType
 *   planner 产出的步骤序列在 taskStep 上落地，逐步推进状态。
 */
import { z } from 'zod'

/** 步骤状态（对齐 Today TaskStepStatus 语义）。 */
export const TASK_STEP_STATUSES = ['pending', 'running', 'completed', 'failed', 'skipped'] as const
export const taskStepStatusSchema = z.enum(TASK_STEP_STATUSES)
export type TaskStepStatus = z.infer<typeof taskStepStatusSchema>

/** 任务状态（与 chat.ts 的 TASK_STATES 保持一致，单独导出便于依赖）。 */
export const TASK_ITEM_STATUSES = [
  'queued',
  'pending',
  'planning',
  'running',
  'pending_user_answer',
  'completed',
  'failed',
  'stopped',
] as const
export const taskItemStatusSchema = z.enum(TASK_ITEM_STATUSES)
export type TaskItemStatus = z.infer<typeof taskItemStatusSchema>

/** 单个任务步骤 —— planner 的产出单元。 */
export const taskStepSchema = z
  .object({
    id: z.string().min(1),
    seq: z.number().int().nonnegative(),
    title: z.string().min(1),
    status: taskStepStatusSchema,
    /** 该步骤产出的引用（文件 / 记忆 target / 工具调用 id）。 */
    outputRef: z.string().optional(),
    startedAt: z.string().datetime().optional(),
    endedAt: z.string().datetime().optional(),
  })
  .strict()

export type TaskStep = z.infer<typeof taskStepSchema>

/** 任务主记录。 */
export const taskItemSchema = z
  .object({
    id: z.string().min(1),
    title: z.string().min(1),
    status: taskItemStatusSchema,
    steps: z.array(taskStepSchema),
    createdAt: z.string().datetime(),
    updatedAt: z.string().datetime(),
    /** 失败原因 / 用户可见说明。 */
    message: z.string().optional(),
  })
  .strict()

export type TaskItem = z.infer<typeof taskItemSchema>

/** 追踪事件（Today 的 task.run.* 事件族）。 */
export const TASK_TRACE_EVENTS = [
  'task.created',
  'task.started',
  'task.step_started',
  'task.step_completed',
  'task.completed',
  'task.cancelled',
  'task.failed',
  'task.output.ready',
] as const

export const taskTraceEventSchema = z.enum(TASK_TRACE_EVENTS)
export type TaskTraceEvent = z.infer<typeof taskTraceEventSchema>

export const taskTraceSchema = z
  .object({
    taskId: z.string().min(1),
    event: taskTraceEventSchema,
    stepId: z.string().optional(),
    at: z.string().datetime(),
    detail: z.record(z.string(), z.unknown()).optional(),
  })
  .strict()

export type TaskTrace = z.infer<typeof taskTraceSchema>

/** 创建任务请求。 */
export const createTaskRequestSchema = z
  .object({
    title: z.string().min(1),
    /** 自然语言目标，交给 planner 拆解。 */
    goal: z.string().min(1),
  })
  .strict()

export type CreateTaskRequest = z.infer<typeof createTaskRequestSchema>
