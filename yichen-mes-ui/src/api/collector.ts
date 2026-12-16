import request from './request'

const base = '/v1/collector'

/** 设备接入（采集网关）：密钥只在新建/重置时返回一次 */
export const collectorApi = {
  devices: () => request.get(`${base}/devices`),
  create: (data: any) => request.post(`${base}/devices`, data),
  update: (id: number | string, data: any) => request.put(`${base}/devices/${id}`, data),
  resetSecret: (id: number | string) => request.post(`${base}/devices/${id}/reset-secret`),
  changeStatus: (id: number | string, status: string) =>
    request.put(`${base}/devices/${id}/status`, null, { params: { status } }),
  remove: (id: number | string) => request.delete(`${base}/devices/${id}`),
  /** 信号流水（最近 N 条，可按设备/处理状态过滤） */
  signals: (params: any) => request.get(`${base}/signals`, { params }),
  /** 当前待报桶 */
  counters: () => request.get(`${base}/counters`)
}
