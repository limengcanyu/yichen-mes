import request from './request'

const base = '/v1/trace'

export const batchApi = {
  list: (params: any) => request.get(`${base}/batches`, { params }),
  get: (id: number) => request.get(`${base}/batches/${id}`),
  getByNo: (batchNo: string) => request.get(`${base}/batches/by-no/${batchNo}`),
  create: (data: any) => request.post(`${base}/batches`, data),
  lock: (id: number) => request.post(`${base}/batches/${id}/lock`),
  unlock: (id: number) => request.post(`${base}/batches/${id}/unlock`),
  expire: (id: number) => request.post(`${base}/batches/${id}/expire`),
  consume: (data: any) => request.post(`${base}/batches/consume`, data),
  produce: (data: any) => request.post(`${base}/batches/produce`, data)
}

export const traceApi = {
  forward: (id: number) => request.get(`${base}/${id}/forward`),
  backward: (id: number) => request.get(`${base}/${id}/backward`),
  graph: (id: number) => request.get(`${base}/${id}/graph`)
}
