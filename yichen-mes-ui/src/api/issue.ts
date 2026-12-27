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

/**
 * 领料成本缺口台账与一键补齐（M107）。
 * M109 起台账是双口径：gapType=ISSUE（已发料但 issued_cost_amount=0）
 * 或 gapType=RETURN（退过料但 returned_cost_amount ≠ 原领料单价 × 累计退量）。
 * 事件状态（eventState）只对 ISSUE 行有意义——退料成本是本地重算的，与出库事件无关。
 */
export const costGapApi = {
  list: (params: { pageNum?: number; pageSize?: number; docNo?: string;
    workOrderDocNo?: string; materialCode?: string }) =>
    request.get(`${base}/cost-gaps`, { params }),
  /** 不传 docNos = 自动取台账里的单号（后端上限 50，超了返回 truncated=true） */
  backfill: (docNos?: string[]) =>
    request.post(`${base}/cost-gaps/backfill`, docNos && docNos.length ? { docNos } : {}),
  /**
   * 一键重推 DEAD 事件（M108）：只重投 MATERIAL_ISSUED，ERP 侧按「单号 + 行号」幂等，
   * 不会重复扣库存。不传 docNos = 台账里所有 DEAD 单号。
   */
  repush: (docNos?: string[]) =>
    request.post(`${base}/cost-gaps/repush`, docNos && docNos.length ? { docNos } : {})
}

/** 退料单列表/详情（跨单据查询用） */
export const materialReturnApi = {
  list: (params: any) => request.get('/v1/execution/returns', { params }),
  detail: (id: string) => request.get(`/v1/execution/returns/${id}`)
}
