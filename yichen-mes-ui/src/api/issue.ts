import request from './request'

const base = '/v1/execution/issues'

/** 领料发料单接口 */
export const materialIssueApi = {
  list: (params: any) => request.get(base, { params }),
  detail: (id: number) => request.get(`${base}/${id}`),
  create: (data: any) => request.post(base, data),
  update: (id: number, data: any) => request.put(`${base}/${id}`, data),
  issue: (id: number) => request.post(`${base}/${id}/issue`),
  cancel: (id: number) => request.post(`${base}/${id}/cancel`),
  reverse: (id: number) => request.post(`${base}/${id}/reverse`)
}
