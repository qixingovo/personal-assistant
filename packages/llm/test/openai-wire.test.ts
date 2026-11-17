import { describe, expect, it } from 'vitest'
import {
  buildChatCompletionBody,
  joinUrl,
  parseSseData,
  splitSseLines,
  toWireMessage,
  toWireTool,
} from '../src/openai-wire.js'

describe('toWireMessage', () => {
  it('基础消息只带 role 与 content', () => {
    expect(toWireMessage({ role: 'user', content: '你好' })).toEqual({ role: 'user', content: '你好' })
  })

  it('assistant 消息带 tool_calls', () => {
    const wire = toWireMessage({
      role: 'assistant',
      content: '',
      toolCalls: [{ id: 'call_1', name: 'calendar.list', arguments: '{"n":1}' }],
    })
    expect(wire).toEqual({
      role: 'assistant',
      content: '',
      tool_calls: [{ id: 'call_1', type: 'function', function: { name: 'calendar.list', arguments: '{"n":1}' } }],
    })
  })

  it('tool 消息带 tool_call_id 与 name', () => {
    const wire = toWireMessage({ role: 'tool', content: '{"items":[]}', toolCallId: 'call_1', name: 'calendar.list' })
    expect(wire).toEqual({
      role: 'tool',
      content: '{"items":[]}',
      tool_call_id: 'call_1',
      name: 'calendar.list',
    })
  })
})

describe('toWireTool / buildChatCompletionBody', () => {
  it('工具声明转换为 function 形状', () => {
    expect(toWireTool({ name: 'f', description: 'd', parameters: { type: 'object' } })).toEqual({
      type: 'function',
      function: { name: 'f', description: 'd', parameters: { type: 'object' } },
    })
  })

  it('请求体带 stream:true 与可选参数', () => {
    const body = buildChatCompletionBody(
      'm1',
      [{ role: 'user', content: 'hi' }],
      { tools: [{ name: 'f', description: 'd', parameters: {} }], temperature: 0.5, maxTokens: 42 },
    )
    expect(body.model).toBe('m1')
    expect(body.stream).toBe(true)
    expect(body.temperature).toBe(0.5)
    expect(body.max_tokens).toBe(42)
    expect(body.tools).toHaveLength(1)
    expect(body.messages).toEqual([{ role: 'user', content: 'hi' }])
  })

  it('空工具列表不产生 tools 字段', () => {
    const body = buildChatCompletionBody('m1', [], { tools: [] })
    expect(body.tools).toBeUndefined()
  })
})

describe('joinUrl', () => {
  it('拼接路径并去掉尾斜杠', () => {
    expect(joinUrl('https://api.example.com/v1/', '/chat/completions')).toBe(
      'https://api.example.com/v1/chat/completions',
    )
    expect(joinUrl('https://api.example.com/v1', 'chat/completions')).toBe(
      'https://api.example.com/v1/chat/completions',
    )
  })
})

describe('parseSseData', () => {
  it('[DONE] 标记结束', () => {
    expect(parseSseData('[DONE]').done).toBe(true)
  })

  it('文本增量帧', () => {
    const parsed = parseSseData('{"choices":[{"delta":{"content":"你好"},"finish_reason":null}]}')
    expect(parsed.done).toBe(false)
    expect(parsed.chunk?.text).toBe('你好')
  })

  it('工具调用增量帧', () => {
    const parsed = parseSseData(
      '{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"f","arguments":"{\\"a\\":"}}]},"finish_reason":null}]}',
    )
    expect(parsed.chunk?.toolCallIndex).toBe(0)
    expect(parsed.chunk?.toolCallId).toBe('call_1')
    expect(parsed.chunk?.toolCallName).toBe('f')
    expect(parsed.chunk?.argumentsDelta).toBe('{"a":')
  })

  it('finish_reason 透传', () => {
    const parsed = parseSseData('{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}')
    expect(parsed.chunk?.finishReason).toBe('tool_calls')
  })

  it('空 choices 不算 chunk', () => {
    expect(parseSseData('{"choices":[]}').chunk).toBeNull()
  })

  it('非法 JSON 抛错', () => {
    expect(() => parseSseData('not-json')).toThrow()
  })
})

describe('splitSseLines', () => {
  it('过滤空行与注释，切出 data 负载', () => {
    const text = ': keep-alive\ndata: {"a":1}\n\ndata: [DONE]\n'
    expect([...splitSseLines(text)]).toEqual(['{"a":1}', '[DONE]'])
  })
})
