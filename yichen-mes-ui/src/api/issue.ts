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
  reverse: (id: number) => request.post(`${base}/${id}/reverse`),
  /** 部分退料：按领料行退数量，一次过账 */
  createReturn: (id: number, data: any) => request.post(`${base}/${id}/returns`, data),
  returns: (id: number) => request.get(`${base}/${id}/returns`),
  /** 退料原因字典（M19） */
  returnReasons: () => request.get('/v1/execution/return-reasons')
}

/** 退料单列表/详情（跨单据查询用） */
export const materialReturnApi = {
  list: (params: any) => request.get('/v1/execution/returns', { params }),
  detail: (id: number) => request.get(`/v1/execution/returns/${id}`)
}
