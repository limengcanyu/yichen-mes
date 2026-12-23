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
  counters: () => request.get(`${base}/counters`),

  // M33 采集通道（MES 主动读 PLC）：一条通道 = 一个物理从站，点位挂在通道下
  channels: () => request.get(`${base}/channels`),
  createChannel: (data: any) => request.post(`${base}/channels`, data),
  updateChannel: (id: number | string, data: any) => request.put(`${base}/channels/${id}`, data),
  removeChannel: (id: number | string) => request.delete(`${base}/channels/${id}`),
  /** 测试连接：只读，不写信号、不改健康度 */
  testChannel: (id: number | string) => request.post(`${base}/channels/${id}/test`),
  /** 立即采集一次：与定时任务同一条路径，会写信号 */
  pollChannel: (id: number | string) => request.post(`${base}/channels/${id}/poll`),
  points: (channelId: number | string) => request.get(`${base}/channels/${channelId}/points`),
  createPoint: (data: any) => request.post(`${base}/points`, data),
  updatePoint: (id: number | string, data: any) => request.put(`${base}/points/${id}`, data),
  removePoint: (id: number | string) => request.delete(`${base}/points/${id}`),
  changePointStatus: (id: number | string, status: string) =>
    request.put(`${base}/points/${id}/status`, null, { params: { status } }),

  // M35 停机原因主数据 + 给停机区间补原因
  stopReasons: (includeDisabled = false) =>
    request.get(`${base}/stop-reasons`, { params: { includeDisabled } }),
  createStopReason: (data: any) => request.post(`${base}/stop-reasons`, data),
  updateStopReason: (id: number | string, data: any) => request.put(`${base}/stop-reasons/${id}`, data),
  removeStopReason: (id: number | string) => request.delete(`${base}/stop-reasons/${id}`),
  /** 给 DOWN 区间补原因；同原因重复补录幂等 */
  assignSpanReason: (spanId: number | string, reasonCode: string) =>
    request.put(`${base}/spans/${spanId}/reason`, { reasonCode }),
  /** 未分类的停机区间（窗口内） */
  unclassifiedSpans: (params: { from?: string; to?: string; limit?: number }) =>
    request.get(`${base}/spans/unclassified`, { params })
}
