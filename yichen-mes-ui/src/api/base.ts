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
/** 工作日历（APS 排程用） */
export const calendarApi = crud('calendars')
