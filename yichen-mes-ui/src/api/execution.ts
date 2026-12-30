import request from './request'

const base = '/v1/execution'

/** 工单接口 */
export const workOrderApi = {
  list: (params: any) => request.get(`${base}/orders`, { params }),
  get: (id: string) => request.get(`${base}/orders/${id}`),
  create: (data: any) => request.post(`${base}/orders`, data),
  tasks: (id: string) => request.get(`${base}/orders/${id}/tasks`),
  /** 按工单 BOM 生成领料建议（不落库） */
  materialSuggest: (id: string) => request.get(`${base}/orders/${id}/material-suggest`),
  schedule: (id: string) => request.post(`${base}/orders/${id}/schedule`),
  release: (id: string, force = false) =>
    request.post(`${base}/orders/${id}/release`, null, { params: { force } }),
  /** 齐套检查：按 BOM 需求对比 ERP 领料仓结存 */
  shortageCheck: (id: string) => request.get(`${base}/orders/${id}/shortage-check`),
  /** 工单倒冲流水（末工序报工后自动扣料的结果） */
  backflush: (id: string) => request.get(`${base}/orders/${id}/backflush`),
  /** 未清倒冲缺口：与完工校验同一个计算器，逐物料列 */
  backflushGap: (id: string) => request.get(`${base}/orders/${id}/backflush/gap`),
  /** 手工补倒冲：只对 FAILED 的报工重试，幂等 */
  retryBackflush: (reportId: string) => request.post(`${base}/reports/${reportId}/backflush`),
  /** 用料差异：ACTIVE BOM 标准需求 vs 实耗（已发 − 已退），BOM 外领料单列 */
  materialVariance: (id: string) => request.get(`${base}/orders/${id}/material-variance`),
  /** 倒冲差异补领：按工单累计缺口补扣，库存不足只补到能补的量 */
  supplementBackflush: (recordId: string) => request.post(`${base}/backflush/${recordId}/supplement`),
  hold: (id: string, exceptionId: string) =>
    request.post(`${base}/orders/${id}/hold`, null, { params: { exceptionId } }),
  resume: (id: string, exceptionId: string) =>
    request.post(`${base}/orders/${id}/resume`, null, { params: { exceptionId } }),
  /**
   * 完工：force=true 跳过倒冲缺口校验（缺口写异常事件 + 备注留痕）。
   * serialNos 只对按序列号管理的产出物料生效，逗号分隔、个数必须等于合格数（M66）。
   */
  complete: (id: string, force = false, serialNos?: string) =>
    request.post(`${base}/orders/${id}/complete`,
      serialNos ? { serialNos } : null, { params: { force } }),
  /** 序列号汇总：要不要填号 / 填几个 / 已申报的号（M66） */
  serialSummary: (id: string) => request.get(`${base}/orders/${id}/serials`),
  close: (id: string) => request.post(`${base}/orders/${id}/close`),
  cancel: (id: string) => request.post(`${base}/orders/${id}/cancel`),
  /** 按 BOM 递归展开生成半成品子工单（同父同件幂等） */
  explodeSubOrders: (id: string, replan = false) =>
    request.post(`${base}/orders/${id}/sub-orders`, null, { params: { replan } }),
  /** 直接下级子工单 */
  subOrders: (id: string) => request.get(`${base}/orders/${id}/sub-orders`),
  /** 产成品成本重估（M22-B）：把按默认价暂估入库的成品纠正到工单实际材料成本 */
  revalueCost: (id: string) => request.post(`${base}/orders/${id}/revalue-cost`),
  /**
   * M125 完工成本收口：把「ERP 完工入库缺材料分项」的历史工单批量补一次重估。
   * dryRun=true 时只出计划（不发 ERP 请求、不改库）；不传 docNos 则扫全部已完工工单。
   */
  revalueCostGaps: (data: { docNos?: string[]; dryRun?: boolean }) =>
    request.post(`${base}/orders/revalue-cost-gaps`, data),
  /** M119 委外下发台账（含 ERP 组件待发量） */
  subcontracts: (id: string) => request.get(`${base}/orders/${id}/subcontracts`),
  /** M119 下发委外：把该工单所有标记委外的工序建成 ERP 委外加工单（幂等，失败可重试） */
  dispatchSubcontracts: (id: string) => request.post(`${base}/orders/${id}/subcontracts/dispatch`),
  /** M120 委外收货台账（金额来自 ERP 回执，MES 不重算） */
  subcontractReceipts: (id: string) => request.get(`${base}/orders/${id}/subcontracts/receipts`),
  /** M120 委外收货：同步调 ERP 收货入库（成功才落台账；失败原样抛 ERP 的话） */
  receiveSubcontract: (id: string, data: {
    dispatchId: string; quantity: number; receiptDate?: string; batchNo?: string; serialNos?: string
  }) => request.post(`${base}/orders/${id}/subcontracts/receipts`, data)
}

/** 工序任务接口 */
export const taskApi = {
  get: (id: string) => request.get(`${base}/tasks/${id}`),
  dispatch: (id: string, data: { assigneeId?: string; stationId?: string; equipmentId?: string }) =>
    request.post(`${base}/tasks/${id}/dispatch`, null, { params: data }),
  start: (id: string) => request.post(`${base}/tasks/${id}/start`),
  pause: (id: string, reason: string) =>
    request.post(`${base}/tasks/${id}/pause`, null, { params: { reason } }),
  resume: (id: string) => request.post(`${base}/tasks/${id}/resume`),
  report: (id: string, data: { qualifiedQty: number; scrapQty?: number; workMinutes?: number; clientRef?: string }) =>
    request.post(`${base}/tasks/${id}/reports`, data),
  reports: (id: string) => request.get(`${base}/tasks/${id}/reports`),
  complete: (id: string) => request.post(`${base}/tasks/${id}/complete`)
}

/** 异常事件接口 */
/** 异常事件 / 安灯呼叫（M32）：HTTP 入口一律按人工呼叫（source 由服务端置 MANUAL） */
export const exceptionApi = {
  create: (data: any) => request.post(`${base}/exceptions`, data),
  process: (id: string) => request.post(`${base}/exceptions/${id}/process`),
  close: (id: string, resolution: string) =>
    request.post(`${base}/exceptions/${id}/close`, null, { params: { resolution } }),
  /** 安灯看板：未关闭呼叫 + 今日统计（MTTA/MTTR/按类型/按工位），stationId 可选 */
  andon: (params?: { stationId?: string }) => request.get(`${base}/exceptions/andon`, { params })
}

/** 人工可报的 5 类：码值与后端 AndonTypes.MANUAL 一一对应，label 只是现场大字按钮文案 */
export const ANDON_MANUAL_TYPES = [
  { code: 'MATERIAL_SHORTAGE', label: '缺料', tone: 'material' },
  { code: 'DOWNTIME', label: '设备故障', tone: 'equipment' },
  { code: 'QUALITY_ISSUE', label: '质量问题', tone: 'quality' },
  { code: 'CHANGEOVER', label: '换型', tone: 'changeover' },
  { code: 'OTHER', label: '其他', tone: 'other' }
]

/** MRP 毛需求（M24-A）/ 净需求（M24-B）：ERP 待交销售订单行 → 逐层 BOM 展开 → 抵减库存/在途/在制 */
export const mrpApi = {
  salesDemand: (params: { from?: string; to?: string }) => request.get(`${base}/mrp/sales-demand`, { params }),
  /**
   * 净需求（M24-B/D）：毛需求 + 安全库存 − 供给（库存 + 在途 / 在制 + 已计划）；未知行 netQty=null。
   * fenceDays 只用来算统计里的「围栏外」行数，不影响任何数量。
   */
  netDemand: (params: { from?: string; to?: string; fenceDays?: number }) =>
    request.get(`${base}/mrp/net-demand`, { params }),
  /**
   * 落单（M24-C/D）：净需求 → 工单草稿 + 请购单。
   * materialIds 空 = 全部可落单行；releaseNo 传批次号即重试（沿用批次的窗口与围栏）；
   * fenceDays 空 = 沿用批次记录，无批次则 0（不限）。
   */
  release: (data: { from?: string; to?: string; materialIds?: string[]; releaseNo?: string;
    fenceDays?: number; remark?: string }) =>
    request.post(`${base}/mrp/release`, data),
  /** 最近落单批次 */
  releases: (limit = 10) => request.get(`${base}/mrp/releases`, { params: { limit } }),
  /**
   * 粗能力（RCCP，M26）：净需求 + 已落单未排程工单 → 资源组（工位类型）× 日期的负荷。
   * 只读、不落库；与「生产排程 → 产能负荷图」按工序互补（那边只算已排程的工位负荷）。
   */
  roughCut: (params: { from?: string; to?: string; onlyKey?: boolean; includeUnscheduled?: boolean }) =>
    request.get(`${base}/mrp/rough-cut`, { params })
}

/**
 * 需求池（M25）：预测（途经订单冲销）与独立需求。
 * 冲销只在计算时实时做，列表不带冲销量——需要看「被谁冲掉多少」走 consumption 预览。
 */
export const mrpDemandApi = {
  list: (params: any) => request.get(`${base}/demands`, { params }),
  create: (data: any) => request.post(`${base}/demands`, data),
  update: (id: string, data: any) => request.put(`${base}/demands/${id}`, data),
  activate: (id: string) => request.post(`${base}/demands/${id}/activate`),
  cancel: (id: string) => request.post(`${base}/demands/${id}/cancel`),
  remove: (id: string) => request.delete(`${base}/demands/${id}`),
  /** 冲销预览：被哪些销售单冲掉多少、剩多少（实时算，与 MRP 同口径） */
  consumption: (id: string) => request.get(`${base}/demands/${id}/consumption`)
}

/** 计划接口：跨工单净需求汇总（对标 SAP MD04） */
export const requirementApi = {
  /** statuses 用逗号串传，Spring 默认按逗号拆 List<String> */
  plan: (params: { statuses?: string; from?: string; to?: string; onlyShortage?: boolean }) =>
    request.get(`${base}/requirements`, { params }),
  /** 把当前筛选下的净需求推成 ERP 采购申请；pushNo 传失败批次号即重试 */
  push: (data: { statuses?: string[]; from?: string; to?: string; onlyShortage?: boolean; pushNo?: string; remark?: string }) =>
    request.post(`${base}/requirements/push`, data),
  /** 最近的推送批次（倒序，最多 50 条）；withErp 时附带 ERP 执行进度（现查，可降级） */
  pushes: (limit = 10, withErp = true) =>
    request.get(`${base}/requirements/pushes`, { params: { limit, withErp } })
}

/** 交期承诺（M27）：ATP 逐日投影 + CTP 材料齐套/有限产能正排，结果不落库 */
export const atpApi = {
  check: (data: { mode?: string; excludeSalesItemId?: string; lines: any[] }) =>
    request.post(`${base}/atp/check`, data),
  /** 待交销售行（M28）：含已承诺日与 MES 物料映射 */
  openItems: () => request.get(`${base}/atp/open-items`),
  /** 把承诺日写回 ERP 销售订单行（批量，全成功或全失败） */
  promises: (data: { items: { itemId: string; promisedDate: string }[] }) =>
    request.post(`${base}/atp/promises`, data)
}
