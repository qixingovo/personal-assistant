import type { MemoryEditRequest, MemoryEditSnapshot, MemoryTarget } from '@pa/contract'
import { memoryEditRequestSchema, memoryEditSnapshotSchema } from '@pa/contract'
import { apiGet, apiPost } from '../../lib/api.js'

export interface MemoryTargetsResponse {
  targets: MemoryTarget[]
}

export interface SnapshotResponse {
  snapshot: MemoryEditSnapshot
}

export interface EditResponse {
  snapshot: MemoryEditSnapshot
}

/** 拉取记忆 target 列表。 */
export async function fetchMemoryTargets(): Promise<MemoryTargetsResponse> {
  const data = await apiGet<unknown>('/api/memory/targets')
  return data as MemoryTargetsResponse
}

/** 打开某个 target 的快照。 */
export async function fetchSnapshot(target: MemoryTarget): Promise<MemoryEditSnapshot> {
  const query = target.kind === 'memoryFile' ? `?kind=memoryFile&path=${encodeURIComponent(target.path ?? '')}` : '?kind=aboutUser'
  const data = await apiGet<unknown>(`/api/memory/snapshot${query}`)
  const parsed = memoryEditSnapshotSchema.safeParse((data as SnapshotResponse).snapshot)
  if (!parsed.success) throw new Error('快照响应格式异常')
  return parsed.data
}

/** 提交编辑；revision 冲突时抛 ApiError（code = memory.edit_revision_conflict）。 */
export async function submitMemoryEdit(req: MemoryEditRequest): Promise<MemoryEditSnapshot> {
  memoryEditRequestSchema.parse(req)
  const data = await apiPost<unknown>('/api/memory/edit', req)
  const parsed = memoryEditSnapshotSchema.safeParse((data as EditResponse).snapshot)
  if (!parsed.success) throw new Error('编辑响应格式异常')
  return parsed.data
}

/** target 展示名。 */
export function targetDisplayName(target: MemoryTarget): string {
  if (target.kind === 'aboutUser') return '我对你的了解'
  return target.path ?? '（未知路径）'
}

/** target 的唯一键（列表 key / 快照缓存 key）。 */
export function targetKey(target: MemoryTarget): string {
  return target.kind === 'memoryFile' ? `memoryFile:${target.path ?? ''}` : 'aboutUser'
}
