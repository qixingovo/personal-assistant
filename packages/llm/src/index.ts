/**
 * @pa/llm —— LLM 抽象层（OpenAI 兼容客户端 + Mock provider）。
 * 只依赖 @pa/contract（当前实际不消费其导出，仅保证依赖方向）。
 */
export * from './types.js'
export * from './openai-wire.js'
export * from './openai-client.js'
export * from './mock.js'
