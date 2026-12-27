<template>
  <el-container class="layout">
    <el-aside width="220px" class="aside">
      <div class="logo">易宸 MES</div>
      <el-menu :default-active="route.path" router background-color="#001529" text-color="#bfcbd9" active-text-color="#409eff">
        <el-menu-item index="/dashboard">
          <el-icon><DataLine /></el-icon><span>工作台</span>
        </el-menu-item>
        <el-sub-menu v-if="hasPermission('sys:manage')" index="system">
          <template #title><el-icon><Setting /></el-icon><span>系统管理</span></template>
          <el-menu-item v-if="hasPermission('sys:role')" index="/system/roles">角色管理</el-menu-item>
          <el-menu-item v-if="hasPermission('sys:outbox')" index="/system/outbox">事件投递</el-menu-item>
        </el-sub-menu>
        <el-sub-menu v-if="hasPermission('base:manage')" index="base">
          <template #title><el-icon><OfficeBuilding /></el-icon><span>基础建模</span></template>
          <el-menu-item v-if="hasPermission('base:factory')" index="/base/factory">厂区管理</el-menu-item>
          <el-menu-item v-if="hasPermission('base:factory')" index="/base/stations">工位产能</el-menu-item>
          <el-menu-item v-if="hasPermission('base:factory')" index="/base/equipments">设备台账</el-menu-item>
          <el-menu-item v-if="hasPermission('base:routing')" index="/base/routing">工艺路线</el-menu-item>
          <el-menu-item v-if="hasPermission('base:routing')" index="/base/operations">工序维护</el-menu-item>
          <el-menu-item v-if="hasPermission('base:bom')" index="/base/bom">制造 BOM</el-menu-item>
          <el-menu-item v-if="hasPermission('base:calendar')" index="/base/calendars">工作日历</el-menu-item>
          <el-menu-item v-if="hasPermission('base:maint')" index="/base/maint-plans">设备保养</el-menu-item>
          <el-menu-item v-if="hasPermission('base:maint')" index="/base/maint-tasks">保养任务</el-menu-item>
          <el-menu-item v-if="hasPermission('base:maint')" index="/base/check-templates">点检模板</el-menu-item>
          <el-menu-item v-if="hasPermission('base:maint')" index="/base/check-sheets">设备点检</el-menu-item>
          <el-menu-item v-if="hasPermission('base:maint')" index="/base/spare-issues">备件领用</el-menu-item>
          <el-menu-item v-if="hasPermission('collector:device')" index="/collector/devices">设备接入</el-menu-item>
          <el-menu-item v-if="hasPermission('collector:stop-reason')" index="/collector/stop-reasons">停机原因</el-menu-item>
        </el-sub-menu>
        <el-sub-menu v-if="hasPermission('exe:manage')" index="execution">
          <template #title><el-icon><Tickets /></el-icon><span>生产执行</span></template>
          <el-menu-item v-if="hasPermission('exe:workorder')" index="/execution/wo">工单管理</el-menu-item>
          <el-menu-item v-if="hasPermission('exe:material:issue')" index="/execution/issues">领料发料</el-menu-item>
          <el-menu-item v-if="hasPermission('exe:material:issue')" index="/execution/cost-gaps">成本缺口</el-menu-item>
          <el-menu-item v-if="hasPermission('exe:workorder')" index="/execution/requirements">需求汇总</el-menu-item>
          <el-menu-item v-if="hasPermission('exe:workorder')" index="/execution/mrp">MRP 需求</el-menu-item>
          <el-menu-item v-if="hasPermission('exe:workorder')" index="/execution/demands">需求池</el-menu-item>
          <el-menu-item v-if="hasPermission('exe:workorder')" index="/execution/rough-cut">粗能力</el-menu-item>
          <el-menu-item v-if="hasPermission('exe:workorder')" index="/execution/atp-check">交期承诺</el-menu-item>
          <el-menu-item v-if="hasPermission('exe:workorder')" index="/execution/andon">安灯看板</el-menu-item>
          <el-menu-item v-if="hasPermission('exe:aps')" index="/execution/aps">生产排程</el-menu-item>
        </el-sub-menu>
        <el-sub-menu v-if="hasPermission('tra:manage')" index="trace">
          <template #title><el-icon><Connection /></el-icon><span>批次追溯</span></template>
          <el-menu-item v-if="hasPermission('tra:batch')" index="/trace/batch">批次台账</el-menu-item>
          <el-menu-item v-if="hasPermission('tra:batch')" index="/trace/serial">序列号追溯</el-menu-item>
        </el-sub-menu>
        <el-sub-menu v-if="hasPermission('qua:manage')" index="quality">
          <template #title><el-icon><CircleCheck /></el-icon><span>质量管理</span></template>
          <el-menu-item v-if="hasPermission('qua:inspection')" index="/quality/inspection">检验管理</el-menu-item>
        </el-sub-menu>
        <el-sub-menu v-if="hasPermission('rpt:manage')" index="report">
          <template #title><el-icon><TrendCharts /></el-icon><span>报表分析</span></template>
          <el-menu-item v-if="hasPermission('rpt:board')" index="/report/board">车间看板</el-menu-item>
          <el-menu-item v-if="hasPermission('rpt:oee')" index="/report/oee">OEE 分析</el-menu-item>
          <el-menu-item v-if="hasPermission('rpt:oee')" index="/report/equipment-loss">损失分析</el-menu-item>
          <el-menu-item v-if="hasPermission('rpt:oee')" index="/report/oee-trend">OEE 趋势</el-menu-item>
          <el-menu-item v-if="hasPermission('rpt:oee')" index="/report/equipment-reliability">设备可靠性</el-menu-item>
          <el-menu-item v-if="hasPermission('rpt:spc')" index="/report/spc">SPC 控制图</el-menu-item>
          <el-menu-item v-if="hasPermission('rpt:erp-reconcile')" index="/report/erp-reconcile">ERP 对账</el-menu-item>
        </el-sub-menu>
      </el-menu>
    </el-aside>
    <el-container>
      <el-header class="header">
        <div class="breadcrumb">{{ route.meta.title || '易宸 MES' }}</div>
        <div class="user">
          <span>{{ userStore.realName || '管理员' }}</span>
          <el-button type="text" @click="handleLogout">退出</el-button>
        </div>
      </el-header>
      <el-main class="main">
        <router-view />
      </el-main>
    </el-container>
  </el-container>
</template>

<script setup lang="ts">
import { OfficeBuilding } from '@element-plus/icons-vue'
import { useRoute, useRouter } from 'vue-router'
import { useUserStore } from '@/store/user'

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()
const hasPermission = (code?: string) => userStore.hasPermission(code)

// 登录后立即刷新、或 /me 首次请求失败时，本地权限为空会让整个侧栏只剩「工作台」；
// 布局挂载时补一次，保证侧栏可自愈。
if (userStore.token && userStore.permissionCodes.length === 0) userStore.fetchMe()

function handleLogout() {
  userStore.logout()
  router.push('/login')
}
</script>

<style scoped>
.layout { height: 100vh; }
.aside { background: #001529; }
.logo { height: 60px; line-height: 60px; text-align: center; color: #fff; font-size: 18px; font-weight: 500; letter-spacing: 1px; }
.header { display: flex; align-items: center; justify-content: space-between; background: #fff; border-bottom: 1px solid #e4e7ed; }
.breadcrumb { font-size: 16px; }
.user { display: flex; align-items: center; gap: 12px; }
.main { background: #f0f2f5; padding: 20px; }
</style>
