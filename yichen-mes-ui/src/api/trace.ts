import request from './request'

const base = '/v1/trace'

export const batchApi = {
  list: (params: any) => request.get(`${base}/batches`, { params }),
  /**
   * 领料选批候选（M112）：按需从 ERP 同步真实批次后返回，连同本地手工批次。
   * 返回 {candidates, noBatchManaged, stale, syncError, syncedTime}，见 BatchCandidateView。
   */
  available: (params: { materialId: string; warehouseId?: string }) =>
    request.get(`${base}/batches/available`, { params }),
  /** 同名冲突的人工解法：向 ERP 核实后把手工批次认领为 ERP 行（M112） */
  adoptErp: (id: string) => request.post(`${base}/batches/${id}/adopt-erp`),
  /**
   * 停用批次（M123）：只有「本地手工建 + ERP 确认无此批号桶」的批次能停用。
   * 停用 = 状态 VOID + 账面余量清零 + 一条 VOID 谱系边留痕；reason 必填。
   */
  voidBatch: (id: string, reason: string) =>
    request.post(`${base}/batches/${id}/void`, { reason }),
  /**
   * 与 ERP 核对某物料（M123）：镜像真桶并给本地手工批次打 YES/NO，返回「在 ERP 无桶」的批号。
   * 清理自造批次前必须先核对，否则 erp_bucket 一直是 UNKNOWN，停用按钮不出现。
   */
  verifyErp: (materialId: string) =>
    request.post(`${base}/batches/verify-erp`, null, { params: { materialId } }),
  get: (id: string) => request.get(`${base}/batches/${id}`),
  getByNo: (batchNo: string) => request.get(`${base}/batches/by-no/${batchNo}`),
  create: (data: any) => request.post(`${base}/batches`, data),
  lock: (id: string) => request.post(`${base}/batches/${id}/lock`),
  unlock: (id: string) => request.post(`${base}/batches/${id}/unlock`),
  expire: (id: string) => request.post(`${base}/batches/${id}/expire`),
  consume: (data: any) => request.post(`${base}/batches/consume`, data),
  produce: (data: any) => request.post(`${base}/batches/produce`, data)
}

export const traceApi = {
  forward: (id: string) => request.get(`${base}/${id}/forward`),
  backward: (id: string) => request.get(`${base}/${id}/backward`),
  graph: (id: string) => request.get(`${base}/${id}/graph`)
}

/**
 * 序列号追溯（M67）：MES 只答「同工单关联」，件级的入出库流动在 ERP。
 * 两头都能查：成品号 → 同工单用料号；料号 → 被哪张领料单领走。
 */
export const serialTraceApi = {
  bySerial: (serialNo: string) => request.get(`${base}/serials/${encodeURIComponent(serialNo)}`),
  byWorkOrder: (docNo: string) => request.get(`${base}/work-orders/${encodeURIComponent(docNo)}/serials`)
}
