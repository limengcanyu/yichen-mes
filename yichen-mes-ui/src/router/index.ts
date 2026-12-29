import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import Layout from '@/views/layout/Index.vue'

const routes: RouteRecordRaw[] = [
  {
    path: '/login',
    component: () => import('@/views/Login.vue'),
    meta: { title: '登录' }
  },
  {
    // M5 PDA 工位端：独立全屏路由（无侧栏），面向工位扫码/报工
    path: '/pda',
    component: () => import('@/views/pda/Index.vue'),
    meta: { title: '工位端' }
  },
  {
    path: '/',
    component: Layout,
    redirect: '/dashboard',
    children: [
      { path: 'dashboard', component: () => import('@/views/Dashboard.vue'), meta: { title: '工作台' } },
      { path: 'system/roles', component: () => import('@/views/system/RoleList.vue'), meta: { title: '角色管理', permission: 'sys:role' } },
      { path: 'system/outbox', component: () => import('@/views/system/Outbox.vue'), meta: { title: '事件投递', permission: 'sys:outbox' } },
      { path: 'base/factory', component: () => import('@/views/base/Factory.vue'), meta: { title: '厂区管理', permission: 'base:factory' } },
      { path: 'base/stations', component: () => import('@/views/base/Station.vue'), meta: { title: '工位产能', permission: 'base:factory' } },
      { path: 'base/equipments', component: () => import('@/views/base/Equipment.vue'), meta: { title: '设备台账', permission: 'base:factory' } },
      { path: 'base/routing', component: () => import('@/views/base/Routing.vue'), meta: { title: '工艺路线', permission: 'base:routing' } },
      { path: 'base/operations', component: () => import('@/views/base/Operation.vue'), meta: { title: '工序维护', permission: 'base:routing' } },
      { path: 'base/bom', component: () => import('@/views/base/Bom.vue'), meta: { title: '制造 BOM', permission: 'base:bom' } },
      { path: 'base/calendars', component: () => import('@/views/base/Calendar.vue'), meta: { title: '工作日历', permission: 'base:calendar' } },
      { path: 'base/maint-plans', component: () => import('@/views/base/MaintPlan.vue'), meta: { title: '设备保养', permission: 'base:maint' } },
      { path: 'base/maint-tasks', component: () => import('@/views/base/MaintTask.vue'), meta: { title: '保养任务', permission: 'base:maint' } },
      { path: 'base/check-templates', component: () => import('@/views/base/CheckTemplate.vue'), meta: { title: '点检模板', permission: 'base:maint' } },
      { path: 'base/check-sheets', component: () => import('@/views/base/CheckSheet.vue'), meta: { title: '设备点检', permission: 'base:maint' } },
      { path: 'base/spare-issues', component: () => import('@/views/base/SpareIssue.vue'), meta: { title: '备件领用', permission: 'base:maint' } },
      { path: 'collector/devices', component: () => import('@/views/collector/DeviceList.vue'), meta: { title: '设备接入', permission: 'collector:device' } },
      { path: 'collector/stop-reasons', component: () => import('@/views/collector/StopReasonPanel.vue'), meta: { title: '停机原因', permission: 'collector:stop-reason' } },
      { path: 'execution/wo', component: () => import('@/views/execution/WorkOrder.vue'), meta: { title: '工单管理', permission: 'exe:workorder' } },
      { path: 'execution/requirements', component: () => import('@/views/execution/Requirement.vue'), meta: { title: '需求汇总', permission: 'exe:workorder' } },
      { path: 'execution/mrp', component: () => import('@/views/execution/Mrp.vue'), meta: { title: 'MRP 需求', permission: 'exe:workorder' } },
      { path: 'execution/demands', component: () => import('@/views/execution/Demands.vue'), meta: { title: '需求池', permission: 'exe:workorder' } },
      { path: 'execution/issues', component: () => import('@/views/execution/MaterialIssue.vue'), meta: { title: '领料发料', permission: 'exe:material:issue' } },
      { path: 'execution/cost-gaps', component: () => import('@/views/execution/CostGap.vue'), meta: { title: '成本缺口', permission: 'exe:material:issue' } },
      { path: 'execution/aps', component: () => import('@/views/execution/Schedule.vue'), meta: { title: '生产排程', permission: 'exe:aps' } },
      { path: 'execution/rough-cut', component: () => import('@/views/execution/RoughCut.vue'), meta: { title: '粗能力', permission: 'exe:workorder' } },
      { path: 'execution/atp-check', component: () => import('@/views/execution/AtpCheck.vue'), meta: { title: '交期承诺', permission: 'exe:workorder' } },
      { path: 'execution/andon', component: () => import('@/views/execution/Andon.vue'), meta: { title: '安灯看板', permission: 'exe:workorder' } },
      { path: 'trace/batch', component: () => import('@/views/trace/BatchTrace.vue'), meta: { title: '批次追溯', permission: 'tra:batch' } },
      { path: 'trace/serial', component: () => import('@/views/trace/SerialTrace.vue'), meta: { title: '序列号追溯', permission: 'tra:batch' } },
      { path: 'quality/inspection', component: () => import('@/views/quality/Inspection.vue'), meta: { title: '检验管理', permission: 'qua:inspection' } },
      { path: 'report/board', component: () => import('@/views/report/Board.vue'), meta: { title: '车间看板', permission: 'rpt:board', bare: true } },
      { path: 'report/oee', component: () => import('@/views/report/Analysis.vue'), meta: { title: 'OEE 分析', permission: 'rpt:oee' } },
      { path: 'report/equipment-loss', component: () => import('@/views/report/EquipmentLoss.vue'), meta: { title: '损失分析', permission: 'rpt:oee' } },
      { path: 'report/oee-trend', component: () => import('@/views/report/OeeTrend.vue'), meta: { title: 'OEE 趋势', permission: 'rpt:oee' } },
      { path: 'report/equipment-reliability', component: () => import('@/views/report/EquipmentReliability.vue'), meta: { title: '设备可靠性', permission: 'rpt:oee' } },
      { path: 'report/spc', component: () => import('@/views/report/Analysis.vue'), meta: { title: 'SPC 控制图', permission: 'rpt:spc' } },
      { path: 'report/erp-reconcile', component: () => import('@/views/report/ErpReconcile.vue'), meta: { title: 'ERP 对账', permission: 'rpt:erp-reconcile' } }
    ]
  }
]

const router = createRouter({
  history: createWebHistory(),
  routes
})

router.beforeEach((to) => {
  const token = localStorage.getItem('token')
  if (to.path !== '/login' && !token) {
    return '/login'
  }
  if (to.path === '/login' && token) {
    return '/dashboard'
  }
  return true
})

export default router
