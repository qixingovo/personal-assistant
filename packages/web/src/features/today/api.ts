import type { BriefBatch } from '@pa/contract'
import { apiGet, ApiError } from '../../lib/api.js'

/** 分页加载器：返回 { batches, nextBatchId, reachedAgeLimit }。 */
export interface BatchPage {
  batches: BriefBatch[]
  nextBatchId: string | null
  reachedAgeLimit: boolean
}

/** 加载首屏批次。 */
export async function fetchFirstBatchPage(): Promise<BatchPage> {
  const data = await apiGet<{ batches: BriefBatch[]; hasMore: boolean }>('/api/today-pages/v2/batches')
  const first = data.batches[0]
  if (first === undefined) {
    return { batches: [], nextBatchId: null, reachedAgeLimit: false }
  }
  return {
    batches: [first],
    nextBatchId: data.hasMore ? first.batchId : null,
    reachedAgeLimit: first.reachedAgeLimit,
  }
}

/** 按 batchId 加载下一页。 */
export async function fetchNextBatch(batchId: string): Promise<BatchPage> {
  const data = await apiGet<{ batch: BriefBatch; nextBatchId: string | null }>(
    `/api/today-pages/v2/batches/${encodeURIComponent(batchId)}`,
  )
  return {
    batches: [data.batch],
    nextBatchId: data.nextBatchId,
    reachedAgeLimit: data.batch.reachedAgeLimit,
  }
}

export function isApiError(err: unknown): err is ApiError {
  return err instanceof ApiError
}
