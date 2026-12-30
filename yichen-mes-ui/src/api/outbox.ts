import request from './request'

const base = '/v1/execution/outbox'

/**
 * 主题汇总行（M110）：一个主题一行的计数。
 * M122 起是五态——`ignored` = 已撤销本地单据（归档态，不计入待处理）。
 */
export interface OutboxTopicStat {
  topic: string
  dead: number
  failed: number
  pending: number
  sent: number
  ignored: number
  earliestDeadTime?: string | null
}

export interface OutboxSummary {
  total: { dead: number; failed: number; pending: number; sent: number; ignored: number }
  topics: OutboxTopicStat[]
}

export interface OutboxRepushRequest {
  topic?: string
  docNos?: string[]
  /** true 时连 FAILED 一起推（默认只推 DEAD） */
  includeFailed?: boolean
  /** 默认 50，上限 50 */
  limit?: number
}

export interface OutboxRepushResult {
  matched: number
  reset: number
  /** 本轮同步投递成功条数；-1 表示没装配投递器（只重置没投） */
  dispatched: number
  stillDead: number
  stillFailed: number
  skipped: number
  truncated: boolean
  topics: string[]
  samples: { id: string; topic: string; docNo: string; lastError?: string | null }[]
}

/** 撤销本地单据回执（M122）：事件归档为 IGNORED，ERP 一分未动 */
export interface OutboxRevokeResult {
  outboxId: string
  /** 被撤销的 MES 领料单号 */
  issueDocNo: string
  issueId: string
  status: string
  /** 本场景恒为 false：撤销只处理本地，不向 ERP 推任何单据 */
  erpNotified: boolean
  reason: string
}

/** Outbox 事件投递运维接口 */
export const outboxApi = {
  list: (params: any) => request.get(base, { params }),
  detail: (id: string) => request.get(`${base}/${id}`),
  retry: (id: string) => request.post(`${base}/${id}/retry`),
  retryBatch: (ids: string[]) => request.post(`${base}/retry`, { ids }),
  /** 按主题透视的四态汇总（死信优先排序） */
  summary: () => request.get(`${base}/summary`),
  /** 一键重推死信：重置 → 同步投递一轮 → 回查现状 */
  repush: (body: OutboxRepushRequest) => request.post(`${base}/repush`, body),
  /**
   * 撤销本地单据（M122）：只对「ERP 从未记账的发料事件」开放。
   * 语义是「承认这张单是错单」——本地红冲 + 事件归档，不推任何 ERP 单据。
   */
  revokeLocal: (id: string, reason: string) => request.post(`${base}/${id}/revoke-local`, { reason })
}
