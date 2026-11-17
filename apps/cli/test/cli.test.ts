import { describe, expect, it } from 'vitest'
import { run, type CliIo } from '../src/cli.js'

function collectIo(): { io: CliIo; lines: string[]; errors: string[] } {
  const lines: string[] = []
  const errors: string[] = []
  return {
    io: {
      out: (line) => lines.push(line),
      err: (line) => errors.push(line),
    },
    lines,
    errors,
  }
}

describe('pa cli', () => {
  it('status 打印 server 就绪信息', async () => {
    const { io, lines } = collectIo()
    const code = await run(['status'], io)
    expect(code).toBe(0)
    expect(lines.join('\n')).toContain('server: ready')
    expect(lines.join('\n')).toContain('/api/chat/stream')
  })

  it('pair 打印 6 位配对码', async () => {
    const { io, lines } = collectIo()
    const code = await run(['pair'], io)
    expect(code).toBe(0)
    const joined = lines.join('\n')
    expect(joined).toMatch(/配对码: \d{6}/)
    expect(joined).toContain('/api/auth/verify')
  })

  it('chat 端到端跑通 agent（离线 mock llm）', async () => {
    const { io, lines } = collectIo()
    const code = await run(['chat', '你好'], io)
    expect(code).toBe(0)
    const joined = lines.join('\n')
    expect(joined).toContain('task: task_')
    expect(joined).toContain('reply:')
    // planner 第一步 + 对话第二步，共两条 trace 起步
    expect(joined).toMatch(/trace: \d+ 条/)
  })

  it('chat 缺消息 → 错误 + exit 1', async () => {
    const { io, errors } = collectIo()
    const code = await run(['chat'], io)
    expect(code).toBe(1)
    expect(errors.join('\n')).toContain('缺少消息内容')
  })

  it('无参数 → usage + exit 1', async () => {
    const { io, errors } = collectIo()
    const code = await run([], io)
    expect(code).toBe(1)
    expect(errors.join('\n')).toContain('用法:')
  })

  it('未知命令 → exit 2', async () => {
    const { io, errors } = collectIo()
    const code = await run(['frobnicate'], io)
    expect(code).toBe(2)
    expect(errors.join('\n')).toContain('未知命令')
  })
})
