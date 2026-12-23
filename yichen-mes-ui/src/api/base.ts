import request from './request'

function crud(path: string) {
  return {
    list: (params: any) => request.get(`/v1/base/${path}`, { params }),
    get: (id: number) => request.get(`/v1/base/${path}/${id}`),
    create: (data: any) => request.post(`/v1/base/${path}`, data),
    update: (id: number, data: any) => request.put(`/v1/base/${path}/${id}`, data),
    remove: (id: number) => request.delete(`/v1/base/${path}/${id}`)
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
  shifts: (id: number) => request.get(`/v1/base/calendars/${id}/shifts`),
  /** 整表替换：空数组 = 回到兜底单班 */
  saveShifts: (id: number, data: any[]) => request.put(`/v1/base/calendars/${id}/shifts`, data),
  exceptions: (id: number, params?: any) => request.get(`/v1/base/calendars/${id}/exceptions`, { params }),
  /** 按日期 upsert：同一天再存一次就是覆盖 */
  saveException: (id: number, data: any) => request.post(`/v1/base/calendars/${id}/exceptions`, data),
  removeException: (id: number, date: string) => request.delete(`/v1/base/calendars/${id}/exceptions/${date}`),
  /** 引擎真实算出的 14 天区间 */
  preview: (id: number, params?: any) => request.get(`/v1/base/calendars/${id}/preview`, { params })
}

/** 设备保养计划（M38）：到期日是后端算的，列表与看板都带 nextDueDate/remainDays/dueState */
export const maintPlanApi = {
  ...crud('maint-plans'),
  /** only: OVERDUE / DUE_SOON，空=全部启用计划 */
  due: (params?: any) => request.get('/v1/base/maint-plans/due', { params }),
  /** 从计划生成任务（幂等：返回 reused=true 表示复用了在途那张） */
  generate: (id: number) => request.post(`/v1/base/maint-plans/${id}/tasks`)
}

/** 设备保养任务（M38）：开工置设备保养态并落 PM 计划停机区间 */
export const maintTaskApi = {
  list: (params: any) => request.get('/v1/base/maint-tasks', { params }),
  get: (id: number) => request.get(`/v1/base/maint-tasks/${id}`),
  create: (data: any) => request.post('/v1/base/maint-tasks', data),
  start: (id: number) => request.post(`/v1/base/maint-tasks/${id}/start`),
  finish: (id: number, result: string) => request.post(`/v1/base/maint-tasks/${id}/finish`, { result }),
  cancel: (id: number) => request.post(`/v1/base/maint-tasks/${id}/cancel`)
}
