import request from './request'

const base = '/v1/report'

/** 报表 / 看板接口（只读聚合） */
export const reportApi = {
  /** 看板总览：产量、良率、在制、达成率、检验合格率、未关 NCR */
  overview: (days = 7) => request.get(`${base}/overview`, { params: { days } }),
  /** 产量趋势（按自然日，缺失补零） */
  trend: (days = 7) => request.get(`${base}/output-trend`, { params: { days } }),
  /** OEE 三率 */
  oee: (days = 30) => request.get(`${base}/oee`, { params: { days } }),
  /** 可做 SPC 分析的检验项 */
  spcItems: () => request.get(`${base}/spc/items`),
  /** SPC 单值控制图 + Cp/Cpk */
  spcChart: (itemName: string, limit = 30) =>
    request.get(`${base}/spc/chart`, { params: { itemName, limit } })
}
