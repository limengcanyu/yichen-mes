import request from './request'

const base = '/v1/quality'

export const inspectionApi = {
  plans: (params: any) => request.get(`${base}/plans`, { params }),
  createPlan: (data: any) => request.post(`${base}/plans`, data),
  orders: (params: any) => request.get(`${base}/orders`, { params }),
  order: (id: number) => request.get(`${base}/orders/${id}`),
  create: (params: any) => request.post(`${base}/orders`, null, { params }),
  start: (id: number) => request.post(`${base}/orders/${id}/start`),
  items: (id: number) => request.get(`${base}/orders/${id}/items`),
  recordItems: (id: number, items: any[]) => request.post(`${base}/orders/${id}/items`, items),
  judge: (id: number, data: any) => request.post(`${base}/orders/${id}/judge`, data),
  confirm: (id: number, reviewerId?: number) =>
    request.post(`${base}/orders/${id}/confirm`, null, { params: reviewerId ? { reviewerId } : {} }),
  reinspect: (id: number) => request.post(`${base}/orders/${id}/reinspect`)
}

export const ncrApi = {
  list: (params: any) => request.get(`${base}/ncr`, { params }),
  get: (id: number) => request.get(`${base}/ncr/${id}`),
  create: (data: any) => request.post(`${base}/ncr`, data),
  review: (id: number) => request.post(`${base}/ncr/${id}/review`),
  reject: (id: number, opinion: string) =>
    request.post(`${base}/ncr/${id}/reject`, null, { params: { opinion } }),
  process: (id: number, disposition: string, reviewerId?: string) =>
    request.post(`${base}/ncr/${id}/process`, null, { params: { disposition, reviewerId } }),
  linkReinspection: (id: number, inspectionOrderId: number) =>
    request.post(`${base}/ncr/${id}/reinspect`, null, { params: { inspectionOrderId } }),
  close: (id: number, result?: string) =>
    request.post(`${base}/ncr/${id}/close`, null, { params: result ? { result } : {} })
}
