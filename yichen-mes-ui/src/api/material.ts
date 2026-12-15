import request from './request'

const base = '/v1/base/materials'

/** 物料主数据（ERP 同步的只读缓存） */
export const materialApi = {
  list: (params: any) => request.get(base, { params }),
  sync: () => request.post(`${base}/sync`),
  syncStatus: () => request.get(`${base}/sync/status`)
}
