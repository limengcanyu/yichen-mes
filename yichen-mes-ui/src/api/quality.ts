import request from './request'

const base = '/v1/quality'

export const inspectionApi = {
  plans: (params: any) => request.get(`${base}/plans`, { params }),
  createPlan: (data: any) => request.post(`${base}/plans`, data),
  orders: (params: any) => request.get(`${base}/orders`, { params }),
  order: (id: string) => request.get(`${base}/orders/${id}`),
  create: (params: any) => request.post(`${base}/orders`, null, { params }),
  start: (id: string) => request.post(`${base}/orders/${id}/start`),
  items: (id: string) => request.get(`${base}/orders/${id}/items`),
  recordItems: (id: string, items: any[]) => request.post(`${base}/orders/${id}/items`, items),
  judge: (id: string, data: any) => request.post(`${base}/orders/${id}/judge`, data),
  confirm: (id: string, reviewerId?: string) =>
    request.post(`${base}/orders/${id}/confirm`, null, { params: reviewerId ? { reviewerId } : {} }),
  reinspect: (id: string) => request.post(`${base}/orders/${id}/reinspect`)
}

export const ncrApi = {
  list: (params: any) => request.get(`${base}/ncr`, { params }),
  get: (id: string) => request.get(`${base}/ncr/${id}`),
  create: (data: any) => request.post(`${base}/ncr`, data),
  review: (id: string) => request.post(`${base}/ncr/${id}/review`),
  reject: (id: string, opinion: string) =>
    request.post(`${base}/ncr/${id}/reject`, null, { params: { opinion } }),
  process: (id: string, disposition: string, reviewerId?: string) =>
    request.post(`${base}/ncr/${id}/process`, null, { params: { disposition, reviewerId } }),
  linkReinspection: (id: string, inspectionOrderId: string) =>
    request.post(`${base}/ncr/${id}/reinspect`, null, { params: { inspectionOrderId } }),
  close: (id: string, result?: string) =>
    request.post(`${base}/ncr/${id}/close`, null, { params: result ? { result } : {} })
}
