import request from './request'

function crud(path: string) {
  return {
    list: (params: any) => request.get(`/v1/base/${path}`, { params }),
    get: (id: string) => request.get(`/v1/base/${path}/${id}`),
    create: (data: any) => request.post(`/v1/base/${path}`, data),
    update: (id: string, data: any) => request.put(`/v1/base/${path}/${id}`, data),
    remove: (id: string) => request.delete(`/v1/base/${path}/${id}`)
  }
}

export const factoryApi = crud('factories')
export const workshopApi = crud('workshops')
export const lineApi = crud('lines')
export const stationApi = crud('stations')
export const equipmentApi = crud('equipments')
export const routingApi = crud('routings')
export const operationApi = crud('operations')
export const stepApi = crud('operation-steps')
/** 工作日历（APS 排程用）：班次/例外/预览是日历的子资源，权限同 base:calendar */
export const calendarApi = {
  ...crud('calendars'),
  shifts: (id: string) => request.get(`/v1/base/calendars/${id}/shifts`),
  /** 整表替换：空数组 = 回到兜底单班 */
  saveShifts: (id: string, data: any[]) => request.put(`/v1/base/calendars/${id}/shifts`, data),
  exceptions: (id: string, params?: any) => request.get(`/v1/base/calendars/${id}/exceptions`, { params }),
  /** 按日期 upsert：同一天再存一次就是覆盖 */
  saveException: (id: string, data: any) => request.post(`/v1/base/calendars/${id}/exceptions`, data),
  removeException: (id: string, date: string) => request.delete(`/v1/base/calendars/${id}/exceptions/${date}`),
  /** 引擎真实算出的 14 天区间 */
  preview: (id: string, params?: any) => request.get(`/v1/base/calendars/${id}/preview`, { params })
}

/** 设备保养计划（M38）：到期日是后端算的，列表与看板都带 nextDueDate/remainDays/dueState */
export const maintPlanApi = {
  ...crud('maint-plans'),
  /** only: OVERDUE / DUE_SOON，空=全部启用计划 */
  due: (params?: any) => request.get('/v1/base/maint-plans/due', { params }),
  /** 从计划生成任务（幂等：返回 reused=true 表示复用了在途那张） */
  generate: (id: string) => request.post(`/v1/base/maint-plans/${id}/tasks`),
  /** M42 到期批量生成：与定时任务同一条路径，返回统计（生成/复用/未到期/停用/未开启/失败） */
  generateDue: (today?: string) =>
    request.post('/v1/base/maint-plans/generate-due', null, { params: today ? { today } : {} })
}

/** 设备保养任务（M38）：开工置设备保养态并落 PM 计划停机区间 */
export const maintTaskApi = {
  list: (params: any) => request.get('/v1/base/maint-tasks', { params }),
  get: (id: string) => request.get(`/v1/base/maint-tasks/${id}`),
  create: (data: any) => request.post('/v1/base/maint-tasks', data),
  start: (id: string) => request.post(`/v1/base/maint-tasks/${id}/start`),
  finish: (id: string, result: string) => request.post(`/v1/base/maint-tasks/${id}/finish`, { result }),
  cancel: (id: string) => request.post(`/v1/base/maint-tasks/${id}/cancel`)
}

/** 设备点检模板（M39）：模板 + 项目整单维护；从模板生成点检单也走这里 */
export const checkTemplateApi = {
  ...crud('check-templates'),
  /** 某设备启用中的模板（生成点检单时选模板用） */
  enabled: (equipmentId: string) => request.get('/v1/base/check-templates/enabled', { params: { equipmentId } }),
  /** 按模板生成点检单；body 可空，日期默认今天、班次默认取模板 */
  generate: (id: string, data?: any) => request.post(`/v1/base/check-templates/${id}/sheets`, data || {})
}

/** 设备点检单（M39）：录结果 → 提交 → 异常项转 M38 维修任务 */
export const checkSheetApi = {
  list: (params: any) => request.get('/v1/base/check-sheets', { params }),
  get: (id: string) => request.get(`/v1/base/check-sheets/${id}`),
  /** 只改 result / remark，仅草稿可用 */
  saveResults: (id: string, rows: any[]) => request.put(`/v1/base/check-sheets/${id}/results`, rows),
  submit: (id: string) => request.post(`/v1/base/check-sheets/${id}/submit`),
  delete: (id: string) => request.delete(`/v1/base/check-sheets/${id}`),
  /** 异常项转维修任务（M38 CORRECTIVE），返回任务 id */
  convertToTask: (id: string, resultId: string) => request.post(`/v1/base/check-sheets/${id}/results/${resultId}/task`)
}

/** 设备备件领用（M40）：草稿 → 出库（逐行打 ERP，部分成功也返回 0）。成本由 ERP 返回，前端只展示 */
export const spareIssueApi = {
  ...crud('spare-issues'),
  /** 出库：outcome.allIssued=false 表示部分行失败，failures 里是「第 N 行 物料：原因」 */
  issue: (id: string) => request.post(`/v1/base/spare-issues/${id}/issue`)
}

/**
 * 序列号选择器（M67）：领料/退料/报废按号指定时取「该物料在该仓还有哪几件可选」。
 * 数据是 ERP 的（MES 没有件级库存），这里只是转发。
 */
export const serialOptionApi = {
  available: (params: { materialId: string | number; keyword?: string; limit?: number }) =>
    request.get('/v1/base/serials/available', { params })
}

/**
 * 供应商下拉（M118 委外工序）：数据在 ERP（MES 不落供应商镜像），这里只是转发。
 * ERP 拉不到时后端降级为空列表，页面给「暂时拉不到」的提示。
 */
export const supplierOptionApi = {
  options: (params: { keyword?: string }) => request.get('/v1/base/suppliers/options', { params })
}
