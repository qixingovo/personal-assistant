import { describe, expect, it } from 'vitest'
import { canTransitionTask, isTerminalTaskState, taskStateSchema, toolCallSchema } from '../src/chat.js'
import { TASK_ITEM_STATUSES, taskItemSchema, taskStepSchema, taskTraceSchema } from '../src/task.js'

describe('task state machine', () => {
  it('合法迁移', () => {
    expect(canTransitionTask('queued', 'pending')).toBe(true)
    expect(canTransitionTask('planning', 'running')).toBe(true)
    expect(canTransitionTask('running', 'completed')).toBe(true)
    expect(canTransitionTask('running', 'pending_user_answer')).toBe(true)
    expect(canTransitionTask('failed', 'queued')).toBe(true)
  })

  it('非法迁移被拒', () => {
    expect(canTransitionTask('queued', 'completed')).toBe(false)
    expect(canTransitionTask('completed', 'running')).toBe(false)
    expect(canTransitionTask('stopped', 'running')).toBe(false)
  })

  it('终态正确识别', () => {
    expect(isTerminalTaskState('completed')).toBe(true)
    expect(isTerminalTaskState('failed')).toBe(true)
    expect(isTerminalTaskState('stopped')).toBe(true)
    expect(isTerminalTaskState('running')).toBe(false)
  })

  it('chat 与 task 的状态枚举一致', () => {
    expect([...taskStateSchema.options].sort()).toEqual([...TASK_ITEM_STATUSES].sort())
  })
})

describe('taskStep / taskItem', () => {
  it('步骤产出引用可选，seq 非负', () => {
    const ok = {
      id: 's1',
      seq: 0,
      title: '读取日程',
      status: 'pending',
    }
    expect(taskStepSchema.safeParse(ok).success).toBe(true)
    expect(taskStepSchema.safeParse({ ...ok, seq: -1 }).success).toBe(false)
    expect(taskStepSchema.safeParse({ ...ok, status: 'unknown' }).success).toBe(false)
  })

  it('任务带步骤数组', () => {
    const task = {
      id: 't1',
      title: '安排周五',
      status: 'running',
      steps: [{ id: 's1', seq: 0, title: '读取日程', status: 'completed' }],
      createdAt: '2026-11-16T00:00:00.000Z',
      updatedAt: '2026-11-16T00:01:00.000Z',
    }
    expect(taskItemSchema.safeParse(task).success).toBe(true)
  })

  it('trace 事件枚举受控', () => {
    expect(
      taskTraceSchema.safeParse({ taskId: 't1', event: 'task.started', at: '2026-11-16T00:00:00.000Z' }).success,
    ).toBe(true)
    expect(
      taskTraceSchema.safeParse({ taskId: 't1', event: 'task.exploded', at: '2026-11-16T00:00:00.000Z' }).success,
    ).toBe(false)
  })
})

describe('toolCall', () => {
  it('工具调用记录需要 callId 与 capabilityId', () => {
    expect(
      toolCallSchema.safeParse({ callId: 'c1', capabilityId: 'calendar.list', status: 'in_progress' }).success,
    ).toBe(true)
    expect(toolCallSchema.safeParse({ callId: 'c1', status: 'in_progress' }).success).toBe(false)
  })
})
