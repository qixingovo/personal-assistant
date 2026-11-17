/**
 * @pa/memory —— 记忆领域包。
 * 对齐 Today 的「记忆是寻址文件系统」：aboutUser 单篇 + memoryFile 可寻址文件，
 * revision 编辑模型，FTS5 2-gram 中文检索。
 */
export { MemoryRepository, MemoryError, ABOUT_USER_PATH, DEFAULT_MAX_MARKDOWN_BYTES } from './repository.js'
export type { MemoryRepositoryOptions } from './repository.js'
export { migrations } from './migrations.js'
