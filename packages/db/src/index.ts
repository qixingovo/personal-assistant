/**
 * @pa/db —— 存储层（唯一允许 import node:sqlite 的包）。
 */
export {
  openDb,
  openMemoryDb,
  type Db,
  type DbStatement,
  type OpenOptions,
  type Row,
  type SqlValue,
} from './sqlite.js'
export { migrate, type Migration, type MigrateResult } from './migrations.js'
export { bigrams, ftsQuery, normalizeText, createFts5Table } from './text.js'
