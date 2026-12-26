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
  /** 设备口径 OEE（采集的真实运行/停机时间） */
  equipmentOee: (params: { from?: string; to?: string; equipmentId?: string }) =>
    request.get(`${base}/equipment-oee`, { params }),
  /** 单设备 OEE 逐日趋势 + 目标达标率（M37） */
  equipmentOeeTrend: (params: { from?: string; to?: string; equipmentId: string }) =>
    request.get(`${base}/equipment-oee-trend`, { params }),
  /** 设备状态区间（OEE 明细抽屉） */
  equipmentSpans: (params: { equipmentId: string; from?: string; to?: string }) =>
    request.get(`${base}/equipment-spans`, { params }),
  /** 设备损失瀑布 + 停机原因帕累托（M35） */
  equipmentLoss: (params: { from?: string; to?: string; equipmentId?: string; minStopSeconds?: number }) =>
    request.get(`${base}/equipment-loss`, { params }),
  /** 设备可靠性报表（M41）：MTBF / MTTR / 维修成本 / 点检异常率 */
  equipmentReliability: (params: { from?: string; to?: string; equipmentId?: string }) =>
    request.get(`${base}/equipment-reliability`, { params }),
  /** 可做 SPC 分析的检验项 */
  spcItems: () => request.get(`${base}/spc/items`),
  /** MES ↔ ERP 出入库对账（M106）：单据 → Outbox 事件 → ERP 流水/凭证 */
  erpReconcile: (params: { from: string; to: string; docType?: string; diffOnly?: boolean }) =>
    request.get(`${base}/erp-reconcile`, { params }),
  /** SPC 单值控制图 + Cp/Cpk */
  spcChart: (itemName: string, limit = 30) =>
    request.get(`${base}/spc/chart`, { params: { itemName, limit } })
}
