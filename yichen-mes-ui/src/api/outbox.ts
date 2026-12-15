import request from './request'

const base = '/v1/execution/outbox'

/** Outbox 事件投递运维接口 */
export const outboxApi = {
  list: (params: any) => request.get(base, { params }),
  detail: (id: number) => request.get(`${base}/${id}`),
  retry: (id: number) => request.post(`${base}/${id}/retry`),
  retryBatch: (ids: number[]) => request.post(`${base}/retry`, { ids })
}
