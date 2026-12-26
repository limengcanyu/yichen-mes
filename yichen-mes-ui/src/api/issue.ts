import request from './request'

const base = '/v1/execution/issues'

/** 领料发料单接口 */
export const materialIssueApi = {
  list: (params: any) => request.get(base, { params }),
  detail: (id: string) => request.get(`${base}/${id}`),
  create: (data: any) => request.post(base, data),
  update: (id: string, data: any) => request.put(`${base}/${id}`, data),
  issue: (id: string) => request.post(`${base}/${id}/issue`),
  cancel: (id: string) => request.post(`${base}/${id}/cancel`),
  reverse: (id: string) => request.post(`${base}/${id}/reverse`),
  /** 部分退料：按领料行退数量，一次过账 */
  createReturn: (id: string, data: any) => request.post(`${base}/${id}/returns`, data),
  returns: (id: string) => request.get(`${base}/${id}/returns`),
  /** 退料原因字典（M19） */
  returnReasons: () => request.get('/v1/execution/return-reasons'),
  /** 报废（M20）：按领料行报，只记账不动库存 */
  createScrap: (id: string, data: any) => request.post(`${base}/${id}/scraps`, data),
  scraps: (id: string) => request.get(`${base}/${id}/scraps`),
  /** 报废原因字典（M20） */
  scrapReasons: () => request.get('/v1/execution/scrap-reasons')
}

/** 报废单列表/详情（跨单据查询用） */
export const materialScrapApi = {
  detail: (id: string) => request.get(`/v1/execution/scraps/${id}`),
  reverse: (id: string) => request.post(`/v1/execution/scraps/${id}/reverse`)
}

/** 退料单列表/详情（跨单据查询用） */
export const materialReturnApi = {
  list: (params: any) => request.get('/v1/execution/returns', { params }),
  detail: (id: string) => request.get(`/v1/execution/returns/${id}`)
}
