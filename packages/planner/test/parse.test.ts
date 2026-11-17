import { describe, expect, it } from 'vitest'
import { parsePlanSteps } from '../src/index.js'

describe('parsePlanSteps', () => {
  it('标准 JSON 产出连续 seq 与 pending 状态', () => {
    const steps = parsePlanSteps('{"steps":[{"title":"收集资料"},{"title":"写初稿"}]}')
    expect(steps).toHaveLength(2)
    expect(steps[0]).toMatchObject({ seq: 0, title: '收集资料', status: 'pending' })
    expect(steps[1]).toMatchObject({ seq: 1, title: '写初稿', status: 'pending' })
    expect(steps[0]?.id).not.toBe(steps[1]?.id)
  })

  it('容忍 markdown 围栏', () => {
    const steps = parsePlanSteps('```json\n{"steps":[{"title":"A"}]}\n```')
    expect(steps).toHaveLength(1)
    expect(steps[0]?.title).toBe('A')
  })

  it('容忍围栏前后杂讯', () => {
    const steps = parsePlanSteps('好的，我来拆解：\n```\n{"steps":[{"title":"第一步"}]}\n```\n完毕。')
    expect(steps).toHaveLength(1)
    expect(steps[0]?.title).toBe('第一步')
  })

  it('重排后的 seq 强制连续（无视模型乱序）', () => {
    const steps = parsePlanSteps('{"steps":[{"title":"第三"},{"title":"第一"},{"title":"第二"}]}')
    expect(steps.map((s) => s.seq)).toEqual([0, 1, 2])
    expect(steps.map((s) => s.title)).toEqual(['第三', '第一', '第二'])
  })

  it('标题自动 trim', () => {
    const steps = parsePlanSteps('{"steps":[{"title":"  带空格标题  "}]}')
    expect(steps[0]?.title).toBe('带空格标题')
  })

  it('非法 JSON 抛 planner.malformed_response', () => {
    expect(() => parsePlanSteps('not json at all')).toThrowError(
      expect.objectContaining({ code: 'planner.malformed_response' }),
    )
  })

  it('缺少 steps 数组抛 malformed_response', () => {
    expect(() => parsePlanSteps('{"items":[]}')).toThrowError(
      expect.objectContaining({ code: 'planner.malformed_response' }),
    )
  })

  it('步骤缺 title 抛 invalid_step', () => {
    expect(() => parsePlanSteps('{"steps":[{}]}')).toThrowError(
      expect.objectContaining({ code: 'planner.invalid_step' }),
    )
  })

  it('空步骤数组抛 invalid_step', () => {
    expect(() => parsePlanSteps('{"steps":[]}')).toThrowError(
      expect.objectContaining({ code: 'planner.invalid_step' }),
    )
  })
})
