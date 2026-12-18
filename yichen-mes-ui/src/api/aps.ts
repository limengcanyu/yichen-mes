import request from './request'

const base = '/v1/aps'

/** 生产排程（APS 一期）：预览落库 → 应用回写 */
export const apsApi = {
  /** 预览：算出方案落 PREVIEW，不改工单计划日期 */
  preview: (data: {
    workOrderIds: (number | string)[]
    anchorTime?: string
    /** FORWARD 正排 / BACKWARD 倒排，缺省正排 */
    direction?: 'FORWARD' | 'BACKWARD'
    remark?: string
  }) =>
    request.post(`${base}/plans`, data),
  /** 应用：回写工单计划日期并取代同批旧方案 */
  apply: (id: number | string) => request.post(`${base}/plans/${id}/apply`),
  list: (params: { pageNum?: number; pageSize?: number }) => request.get(`${base}/plans`, { params }),
  get: (id: number | string) => request.get(`${base}/plans/${id}`),
  /** 产能负荷图：区间内每台可用工位每天「已排 / 可用」，与排程占用同源 */
  load: (params: { from?: string; to?: string; stationId?: number | string }) =>
    request.get(`${base}/load`, { params })
}
