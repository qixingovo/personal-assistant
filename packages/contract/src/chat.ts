/**
 * 聊天/对话契约 —— 对齐 Today canonical-chat 协议的消息与卡片类型。
 * 设计来源：prod.asar 内 canonical-chat/protocol zod schema（消息 part 判别联合、targetType 枚举、
 * 任务状态机、QA 卡片 interaction_id + revision）。
 */
import { z } from 'zod'

/** 消息目标类型：一条消息可能挂到不同类型的宿主对象上。 */
export const CHAT_TARGET_TYPES = [
  'chat',
  'today_page_card',
  'today_idea',
  'today_brief',
  'day_in_progress_event',
  'external_resource',
] as const

export const chatTargetTypeSchema = z.enum(CHAT_TARGET_TYPES)
export type ChatTargetType = z.infer<typeof chatTargetTypeSchema>

/** 消息角色。 */
export const chatRoleSchema = z.enum(['system', 'user', 'assistant', 'tool'])
export type ChatRole = z.infer<typeof chatRoleSchema>

/** 任务状态机（与 Today 一致）。 */
export const TASK_STATES = [
  'queued',
  'pending',
  'planning',
  'running',
  'pending_user_answer',
  'completed',
  'failed',
  'stopped',
] as const

export const taskStateSchema = z.enum(TASK_STATES)
export type TaskState = z.infer<typeof taskStateSchema>

/** 工具调用状态。 */
export const toolCallStatusSchema = z.enum(['in_progress', 'completed', 'error', 'aborted'])
export type ToolCallStatus = z.infer<typeof toolCallStatusSchema>

/** 单个消息片段的判别联合。 */
export const messagePartSchema = z.discriminatedUnion('type', [
  z.object({ type: z.literal('text'), text: z.string() }).strict(),
  z
    .object({
      type: z.literal('attachment'),
      fileId: z.string().min(1),
      mimeType: z.string().min(1),
      name: z.string().optional(),
      sizeBytes: z.number().int().nonnegative().optional(),
    })
    .strict(),
  z
    .object({
      type: z.literal('qa_single_select'),
      interactionId: z.string().min(1),
      revision: z.number().int().nonnegative(),
      question: z.string().min(1),
      options: z.array(z.object({ id: z.string().min(1), label: z.string().min(1) }).strict()).min(1),
      selectedId: z.string().optional(),
      status: z.enum(['init', 'completed', 'expired']),
    })
    .strict(),
  z
    .object({
      type: z.literal('qa_multi_select'),
      interactionId: z.string().min(1),
      revision: z.number().int().nonnegative(),
      question: z.string().min(1),
      options: z.array(z.object({ id: z.string().min(1), label: z.string().min(1) }).strict()).min(1),
      selectedIds: z.array(z.string()).optional(),
      status: z.enum(['init', 'completed', 'expired']),
    })
    .strict(),
  z
    .object({
      type: z.literal('connector_auth_card'),
      connectorId: z.string().min(1),
      connectorName: z.string().min(1),
      authUrl: z.string().url().optional(),
      status: z.enum(['init', 'connected', 'failed', 'expired']),
    })
    .strict(),
])

export type MessagePart = z.infer<typeof messagePartSchema>

/** 工具调用记录（结果载荷上限 64 KiB，对齐 Today）。 */
export const TOOL_CALL_PAYLOAD_LIMIT_BYTES = 64 * 1024

export const toolCallSchema = z
  .object({
    callId: z.string().min(1),
    capabilityId: z.string().min(1),
    args: z.record(z.string(), z.unknown()).default({}),
    status: toolCallStatusSchema,
    result: z.unknown().optional(),
    errorCode: z.string().optional(),
  })
  .strict()

export type ToolCall = z.infer<typeof toolCallSchema>

/** 一条消息（user/assistant/tool 共用）。 */
export const chatMessageSchema = z
  .object({
    id: z.string().min(1),
    role: chatRoleSchema,
    parts: z.array(messagePartSchema).min(1),
    toolCalls: z.array(toolCallSchema).optional(),
    createdAt: z.string().datetime(),
    /** 附着的目标对象（卡片/idea/brief）。 */
    targetType: chatTargetTypeSchema.optional(),
    targetId: z.string().optional(),
  })
  .strict()

export type ChatMessage = z.infer<typeof chatMessageSchema>

/** 发消息请求。 */
export const sendMessageRequestSchema = z
  .object({
    conversationId: z.string().min(1).optional(),
    text: z.string().min(1),
    targetType: chatTargetTypeSchema.optional(),
    targetId: z.string().optional(),
    attachmentIds: z.array(z.string().min(1)).optional(),
  })
  .strict()

export type SendMessageRequest = z.infer<typeof sendMessageRequestSchema>

/** 发消息响应。 */
export const sendMessageResponseSchema = z
  .object({
    conversationId: z.string().min(1),
    message: chatMessageSchema,
    taskId: z.string().optional(),
  })
  .strict()

export type SendMessageResponse = z.infer<typeof sendMessageResponseSchema>

/** 任务状态迁移是否合法（供 agent 与 server 共用同一张表）。 */
const TASK_TRANSITIONS: Record<TaskState, readonly TaskState[]> = {
  queued: ['pending', 'stopped'],
  pending: ['planning', 'stopped', 'failed'],
  planning: ['running', 'pending_user_answer', 'failed', 'stopped'],
  running: ['pending_user_answer', 'completed', 'failed', 'stopped'],
  pending_user_answer: ['running', 'failed', 'stopped'],
  completed: [],
  failed: ['queued'],
  stopped: [],
}

export function canTransitionTask(from: TaskState, to: TaskState): boolean {
  return TASK_TRANSITIONS[from].includes(to)
}

/** 终态判定。 */
export function isTerminalTaskState(state: TaskState): boolean {
  return state === 'completed' || state === 'failed' || state === 'stopped'
}
