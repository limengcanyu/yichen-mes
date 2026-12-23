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
