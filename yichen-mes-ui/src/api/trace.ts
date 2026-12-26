import request from './request'

const base = '/v1/trace'

export const batchApi = {
  list: (params: any) => request.get(`${base}/batches`, { params }),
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
