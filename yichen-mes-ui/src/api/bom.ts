import request from './request'

const base = '/v1/base/boms'

/** 制造 BOM：头 + 行一次性提交 */
export const bomApi = {
  list: (params: any) => request.get(base, { params }),
  detail: (id: any) => request.get(`${base}/${id}`),
  create: (data: any) => request.post(base, data),
  update: (id: any, data: any) => request.put(`${base}/${id}`, data),
  publish: (id: any) => request.post(`${base}/${id}/publish`),
  archive: (id: any) => request.post(`${base}/${id}/archive`),
  copy: (id: any, bomVersion?: string) =>
    request.post(`${base}/${id}/copy`, null, { params: { bomVersion } }),
  remove: (id: any) => request.delete(`${base}/${id}`),
  /** 多级展开：按 qty 个产出算整棵树需求（只读） */
  explode: (id: any, qty: number | string) =>
    request.get(`${base}/${id}/explode`, { params: { qty } })
}
