<template>
  <el-container class="layout">
    <el-aside :width="collapsed ? '64px' : '232px'" class="aside">
      <div class="brand" :class="{ collapsed }">
        <div class="brand-mark"><el-icon :size="20"><Cpu /></el-icon></div>
        <div v-if="!collapsed" class="brand-text">
          <div class="brand-name">易宸 MES</div>
          <div class="brand-sub">MANUFACTURING EXECUTION</div>
        </div>
      </div>

      <el-menu
        :default-active="route.path"
        :collapse="collapsed"
        :collapse-transition="false"
        router
        class="side-menu"
        background-color="transparent"
        text-color="var(--text-sidebar)"
        active-text-color="#ffffff"
      >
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

      <div class="aside-footer" :class="{ collapsed }">
        <span class="status">
          <span class="dot"></span>
          <span v-if="!collapsed" class="status-text">服务运行正常</span>
        </span>
        <span v-if="!collapsed" class="ver">v0.1.0</span>
      </div>
    </el-aside>

    <el-container class="content-wrap">
      <el-header class="header">
        <div class="header-left">
          <button class="collapse-btn" :title="collapsed ? '展开菜单' : '收起菜单'" @click="collapsed = !collapsed">
            <el-icon :size="18"><Expand v-if="collapsed" /><Fold v-else /></el-icon>
          </button>
          <div class="breadcrumb">
            <span class="crumb-root">易宸 MES</span>
            <el-icon class="crumb-sep"><ArrowRight /></el-icon>
            <span class="crumb-current">{{ route.meta.title || '工作台' }}</span>
          </div>
        </div>
        <div class="header-right">
          <button class="icon-btn" title="PDA 工位端" @click="router.push('/pda')">
            <el-icon :size="18"><Monitor /></el-icon>
          </button>
          <el-popover placement="bottom-end" :width="300" trigger="click" popper-class="theme-popper">
            <template #reference>
              <button class="icon-btn" title="偏好设置">
                <el-icon :size="18"><Brush /></el-icon>
              </button>
            </template>
            <div class="theme-panel">
              <div class="theme-panel-head">
                <span class="theme-panel-title">偏好设置</span>
                <span class="theme-panel-sub">配色、信息密度与圆角，仅保存在本机</span>
              </div>

              <div class="theme-grid">
                <button
                  v-for="t in themeStore.options"
                  :key="t.id"
                  class="theme-swatch"
                  :class="{ active: themeStore.current === t.id }"
                  @click="themeStore.apply(t.id)"
                >
                  <span class="swatch-color" :style="{ background: t.color }">
                    <el-icon v-if="themeStore.current === t.id" :size="14"><Check /></el-icon>
                  </span>
                  <span class="swatch-name">{{ t.name }}</span>
                </button>
              </div>

              <div class="pref-row">
                <span class="pref-label">密度</span>
                <div class="pref-seg">
                  <button
                    v-for="d in themeStore.densityOptions"
                    :key="d.id"
                    class="pref-seg-btn"
                    :class="{ active: themeStore.density === d.id }"
                    :title="d.desc"
                    @click="themeStore.applyDensity(d.id)"
                  >
                    <span class="seg-preview den" :class="d.id"><i></i><i></i><i></i></span>
                    <span class="seg-name">{{ d.name }}</span>
                  </button>
                </div>
              </div>

              <div class="pref-row">
                <span class="pref-label">圆角</span>
                <div class="pref-seg">
                  <button
                    v-for="r in themeStore.radiusOptions"
                    :key="r.id"
                    class="pref-seg-btn"
                    :class="{ active: themeStore.radius === r.id }"
                    :title="r.desc"
                    @click="themeStore.applyRadius(r.id)"
                  >
                    <span class="seg-preview rad" :class="r.id"></span>
                    <span class="seg-name">{{ r.name }}</span>
                  </button>
                </div>
              </div>

              <div class="theme-panel-foot">
                <span>偏好已自动保存</span>
                <button class="pref-reset" @click="themeStore.reset()">恢复默认</button>
              </div>
            </div>
          </el-popover>

          <div class="divider-v"></div>
          <el-dropdown @command="onCommand" trigger="click">
            <div class="user-chip">
              <div class="avatar">{{ (userStore.realName || '管').charAt(0) }}</div>
              <span class="user-name">{{ userStore.realName || '管理员' }}</span>
              <el-icon class="user-caret"><ArrowDown /></el-icon>
            </div>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item command="pda">
                  <el-icon><Monitor /></el-icon>PDA 工位端
                </el-dropdown-item>
                <el-dropdown-item command="logout" divided>退出登录</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </el-header>

      <el-main ref="mainRef" class="main" :class="{ 'is-bare': isBare }">
        <!-- 统一页头：工作台有自己的指标区、车间大屏自带标题，均不渲染 -->
        <div v-if="showPageHeader" class="page-header">
          <div class="ph-left">
            <div class="ph-eyebrow">{{ sectionLabel }}</div>
            <h1 class="ph-title">{{ route.meta.title }}</h1>
          </div>
          <div class="ph-right">
            <span class="ph-date">{{ todayLabel }}</span>
          </div>
        </div>
        <router-view />
      </el-main>
    </el-container>
  </el-container>
</template>

<script setup lang="ts">
import { computed, ref, watch, nextTick, onMounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useUserStore } from '@/store/user'
import { useThemeStore } from '@/store/theme'
import { OfficeBuilding } from '@element-plus/icons-vue'

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()
const themeStore = useThemeStore()
const collapsed = ref(false)
const mainRef = ref<any>()

const hasPermission = (code?: string) => userStore.hasPermission(code)

// 登录后立即刷新、或 /me 首次请求失败时，本地权限为空会让整个侧栏只剩「工作台」；
// 布局挂载时补一次，保证侧栏可自愈。
if (userStore.token && userStore.permissionCodes.length === 0) userStore.fetchMe()

/* ---- 统一页头 ---- */
const SECTIONS: Record<string, string> = {
  base: '基础建模', collector: '设备接入', execution: '生产执行',
  trace: '批次追溯', quality: '质量管理', report: '报表分析',
  system: '系统管理'
}
const sectionLabel = computed(() => SECTIONS[route.path.split('/')[1]] || '车间工作台')

const now = new Date()
const weekdays = ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六']
const todayLabel = `${now.getFullYear()}年${now.getMonth() + 1}月${now.getDate()}日 ${weekdays[now.getDay()]}`

/** 车间大屏等路由自带全屏标题与底色，el-main 进入 bare 模式且不显示统一页头 */
const isBare = computed(() => route.meta.bare === true)
const showPageHeader = computed(() =>
  route.path !== '/dashboard' && !isBare.value && route.meta.hideHeader !== true
)

function onCommand(cmd: string) {
  if (cmd === 'logout') {
    userStore.logout()
    router.push('/login')
  } else if (cmd === 'pda') {
    router.push('/pda')
  }
}

// 切换页面后内容区回到顶部（滚动容器是 el-main）
watch(() => route.path, () => {
  nextTick(() => {
    const el = mainRef.value?.$el as HTMLElement | undefined
    if (el) el.scrollTop = 0
  })
})

onMounted(() => {
  if (userStore.token) userStore.fetchMe()
})
</script>

<style scoped>
.layout { height: 100vh; }

/* ---- 侧栏 ---- */
.aside {
  background: var(--bg-sidebar);
  display: flex;
  flex-direction: column;
  transition: width var(--dur) var(--ease);
  overflow: hidden;
}
.brand {
  height: 64px;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 0 18px;
  position: relative;
  border-bottom: 1px solid rgba(255, 255, 255, .07);
  background: radial-gradient(130% 130% at 0% 0%, rgba(255, 255, 255, .06), transparent 62%);
}
.brand::after {
  content: '';
  position: absolute;
  left: 18px;
  right: 40%;
  bottom: -1px;
  height: 1px;
  background: linear-gradient(90deg, color-mix(in srgb, var(--brand-400) 75%, transparent), transparent);
  opacity: .55;
}
.brand.collapsed { padding: 0; justify-content: center; }
.brand.collapsed::after { left: 14px; right: 14px; }
.brand-mark {
  width: 34px; height: 34px;
  flex-shrink: 0;
  border-radius: 10px;
  background: linear-gradient(150deg, var(--brand-400) 0%, var(--brand-600) 58%, var(--brand-700) 100%);
  color: #fff;
  display: flex; align-items: center; justify-content: center;
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, .34),
    inset 0 -1px 0 rgba(0, 0, 0, .16),
    0 6px 14px -5px var(--btn-primary-shadow);
}
.brand-mark::after {
  content: '';
  position: absolute;
  width: 34px; height: 34px;
  border-radius: 10px;
  border: 1px solid rgba(255, 255, 255, .16);
  pointer-events: none;
}
.brand-text { min-width: 0; }
.brand-name {
  color: #fff;
  font-size: 15.5px;
  font-weight: 600;
  letter-spacing: .5px;
  line-height: 1.2;
  white-space: nowrap;
}
.brand-sub {
  color: rgba(185, 205, 194, .42);
  font-size: 8.5px;
  letter-spacing: 1.5px;
  margin-top: 4px;
  white-space: nowrap;
}

.side-menu {
  flex: 1;
  border-right: none;
  padding: 8px 8px 10px;
  overflow-y: auto;
  overflow-x: hidden;
}
.side-menu::-webkit-scrollbar { width: 6px; }
.side-menu::-webkit-scrollbar-track { background: transparent; }
.side-menu::-webkit-scrollbar-thumb { background: rgba(255, 255, 255, .08); border-radius: 3px; }
.side-menu:hover::-webkit-scrollbar-thumb { background: rgba(255, 255, 255, .18); }

/* ---- 菜单项 ---- */
.side-menu :deep(.el-menu-item),
.side-menu :deep(.el-sub-menu__title) {
  height: var(--d-menu-h);
  line-height: var(--d-menu-h);
  border-radius: var(--radius-sm);
  margin-bottom: 2px;
  padding-left: 14px !important;
  color: var(--text-sidebar);
  transition: background var(--dur-fast) var(--ease), color var(--dur-fast) var(--ease);
}
.side-menu :deep(.el-menu-item .el-icon),
.side-menu :deep(.el-sub-menu__title .el-icon) {
  margin-right: 10px;
  opacity: .72;
  transition: opacity var(--dur-fast) var(--ease);
}
.side-menu :deep(.el-sub-menu__title) { padding-right: 36px !important; }

.side-menu :deep(.el-menu-item:hover),
.side-menu :deep(.el-sub-menu__title:hover) {
  background: rgba(255, 255, 255, .055) !important;
  color: #fff;
}
.side-menu :deep(.el-menu-item:hover .el-icon),
.side-menu :deep(.el-sub-menu__title:hover .el-icon) { opacity: 1; }

.side-menu :deep(.el-sub-menu.is-opened > .el-sub-menu__title),
.side-menu :deep(.el-sub-menu.is-active > .el-sub-menu__title) {
  background: rgba(255, 255, 255, .04) !important;
  color: #fff;
}
.side-menu :deep(.el-sub-menu.is-opened > .el-sub-menu__title .el-icon),
.side-menu :deep(.el-sub-menu.is-active > .el-sub-menu__title .el-icon) { opacity: 1; }

/* 当前项：浅品牌胶囊 + 左侧竖条 */
.side-menu :deep(.el-menu-item.is-active) {
  position: relative;
  background: color-mix(in srgb, var(--brand-500) 20%, transparent) !important;
  color: #fff !important;
}
.side-menu :deep(.el-menu-item.is-active::before) {
  content: '';
  position: absolute;
  left: 0;
  top: 50%;
  transform: translateY(-50%);
  width: 3px;
  height: 16px;
  border-radius: 0 2px 2px 0;
  background: var(--brand-400);
}
.side-menu :deep(.el-menu-item.is-active .el-icon) { opacity: 1; }

/* 子项缩进 + 竖向引导线 */
.side-menu :deep(.el-sub-menu .el-menu-item) {
  min-width: 0;
  height: var(--d-submenu-h);
  line-height: var(--d-submenu-h);
  padding-left: 48px !important;
  font-size: 13px;
}
.side-menu :deep(.el-menu--inline) { position: relative; padding-bottom: 4px; }
.side-menu :deep(.el-menu--inline)::before {
  content: '';
  position: absolute;
  left: 34px;
  top: 4px;
  bottom: 10px;
  width: 1px;
  background: rgba(255, 255, 255, .09);
}

/* 折叠态：图标居中（坑 14：折叠类与 side-menu 同一元素，不能写成后代选择器） */
.side-menu.el-menu--collapse :deep(.el-menu-item),
.side-menu.el-menu--collapse :deep(.el-sub-menu__title) {
  padding: 0 !important;
  display: flex;
  align-items: center;
  justify-content: center;
}
.side-menu.el-menu--collapse :deep(.el-menu-item .el-icon),
.side-menu.el-menu--collapse :deep(.el-sub-menu__title .el-icon) {
  margin: 0 !important;
  width: 20px;
}

.aside-footer {
  height: 44px;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 0 16px;
  font-size: 11px;
  color: rgba(185, 205, 194, .5);
  border-top: 1px solid rgba(255, 255, 255, .06);
  background: linear-gradient(180deg, transparent, rgba(0, 0, 0, .08));
  user-select: none;
}
.aside-footer.collapsed { justify-content: center; padding: 0; }
.status { display: flex; align-items: center; gap: 7px; min-width: 0; }
.status-text { white-space: nowrap; }
.ver {
  font-size: 10px;
  letter-spacing: .4px;
  color: rgba(185, 205, 194, .3);
  font-variant-numeric: tabular-nums;
  flex-shrink: 0;
}
.dot {
  width: 6px; height: 6px;
  flex-shrink: 0;
  border-radius: 50%;
  background: var(--brand-400);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--brand-400) 15%, transparent);
  animation: breathe 3s var(--ease) infinite;
}
@keyframes breathe {
  0%, 100% { opacity: 1; }
  50% { opacity: .5; }
}

/* ---- 内容区 ---- */
.content-wrap { background: var(--bg-page); }
.header {
  height: 64px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  background: var(--bg-surface);
  border-bottom: 1px solid var(--border-color-light);
  padding: 0 12px 0 8px;
}
.header-left, .header-right { display: flex; align-items: center; }
.collapse-btn, .icon-btn {
  width: 34px; height: 34px;
  display: flex; align-items: center; justify-content: center;
  border: none;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--text-regular);
  cursor: pointer;
  transition: background var(--dur-fast), color var(--dur-fast);
}
.collapse-btn { margin-right: 14px; }
.icon-btn { margin-right: 6px; }
.collapse-btn:hover, .icon-btn:hover { background: var(--bg-muted); color: var(--brand-600); }

.breadcrumb { display: flex; align-items: center; gap: 8px; font-size: var(--text-sm); }
.crumb-root { color: var(--text-secondary); }
.crumb-sep { color: var(--ink-300); font-size: 12px; }
.crumb-current { color: var(--text-primary); font-weight: 500; }

.divider-v { width: 1px; height: 20px; background: var(--border-color); margin: 0 14px; }
.user-chip { display: flex; align-items: center; gap: 9px; cursor: pointer; outline: none; }
.avatar {
  width: 32px; height: 32px;
  border-radius: 50%;
  background: linear-gradient(135deg, var(--brand-400), var(--brand-700));
  color: #fff;
  display: flex; align-items: center; justify-content: center;
  font-size: 14px; font-weight: 600;
}
.user-name { font-size: var(--text-sm); color: var(--text-primary); font-weight: 500; }
.user-caret { color: var(--text-secondary); font-size: 12px; }

/* ---- 统一页头 ---- */
.page-header {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 14px;
}
.ph-left { min-width: 0; }
.ph-eyebrow {
  font-size: 10.5px;
  font-weight: 600;
  letter-spacing: .14em;
  color: var(--brand-600);
}
.ph-title {
  margin-top: 4px;
  font-size: 21px;
  font-weight: 600;
  line-height: 1.25;
  letter-spacing: -.2px;
  color: var(--text-primary);
}
.ph-right { flex-shrink: 0; padding-bottom: 3px; }
.ph-date { font-size: 11.5px; color: var(--text-placeholder); font-variant-numeric: tabular-nums; }

.main { padding: 20px 12px 24px; overflow-y: auto; }

@media (max-width: 900px) {
  .header { height: 56px; padding: 0 12px 0 6px; }
  .breadcrumb { font-size: 13px; }
  .breadcrumb .crumb-root, .breadcrumb .crumb-sep { display: none; }
  .divider-v { margin: 0 8px; }
  .main { padding: 14px 10px 20px; }
  .page-header { align-items: flex-start; margin-bottom: 12px; gap: 10px; }
  .ph-title { font-size: 19px; }
  .ph-date { display: none; }
}
@media (max-width: 640px) {
  .user-name, .user-caret { display: none; }
  .user-chip { padding: 4px; }
  .ph-title { font-size: 18px; }
}
</style>

<style>
/* 偏好面板 teleport 到 body，需全局样式 */
.theme-popper.el-popover {
  padding: 0;
  border: 1px solid var(--border-color);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-lg);
  background: var(--bg-surface);
}
.theme-panel { color: var(--text-primary); }
.theme-panel-head { padding: 14px 16px 10px; }
.theme-panel-title { display: block; font-size: var(--text-base); font-weight: 600; }
.theme-panel-sub { display: block; font-size: var(--text-xs); color: var(--text-secondary); margin-top: 2px; }
.theme-grid {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 8px;
  padding: 4px 16px 14px;
}
.theme-swatch {
  display: flex; flex-direction: column; align-items: center; gap: 6px;
  padding: 6px 2px;
  border: 1px solid transparent;
  border-radius: var(--radius-sm);
  background: transparent;
  cursor: pointer;
  transition: background var(--dur-fast), border-color var(--dur-fast);
}
.theme-swatch:hover { background: var(--bg-muted); }
.theme-swatch.active { border-color: var(--brand-500); background: var(--brand-50); }
.swatch-color {
  width: 34px; height: 34px;
  border-radius: 10px;
  display: flex; align-items: center; justify-content: center;
  color: #fff;
  box-shadow: inset 0 1px 0 rgba(255,255,255,.25), 0 2px 6px rgba(0,0,0,.15);
}
.swatch-name { font-size: 11px; color: var(--text-regular); line-height: 1.2; text-align: center; }
.theme-swatch.active .swatch-name { color: var(--brand-700); font-weight: 500; }
.theme-panel-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 9px 16px;
  border-top: 1px solid var(--border-color-light);
  font-size: var(--text-xs);
  color: var(--text-placeholder);
}
.pref-reset {
  border: none;
  background: none;
  padding: 3px 6px;
  margin-right: -6px;
  border-radius: 4px;
  font-size: var(--text-xs);
  color: var(--text-secondary);
  cursor: pointer;
  transition: color var(--dur-fast), background var(--dur-fast);
}
.pref-reset:hover { color: var(--brand-600); background: var(--brand-50); }

.pref-row {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 9px 16px 11px;
  border-top: 1px solid var(--border-color-light);
}
.pref-label {
  width: 26px;
  flex-shrink: 0;
  font-size: 11.5px;
  letter-spacing: .05em;
  color: var(--text-secondary);
}
.pref-seg {
  flex: 1;
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 3px;
  padding: 3px;
  border-radius: calc(var(--radius-sm) + 1px);
  background: var(--bg-muted);
}
.pref-seg-btn {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 4px;
  padding: 5px 0 4px;
  border: 1px solid transparent;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--text-secondary);
  cursor: pointer;
  transition: background var(--dur-fast), color var(--dur-fast), border-color var(--dur-fast);
}
.pref-seg-btn:hover { color: var(--text-primary); background: color-mix(in srgb, var(--bg-surface) 65%, transparent); }
.pref-seg-btn.active {
  background: var(--bg-surface);
  border-color: var(--brand-500);
  color: var(--brand-600);
  box-shadow: var(--shadow-xs);
}
.seg-name { font-size: 10.5px; line-height: 1.1; }
.seg-preview.den { display: flex; flex-direction: column; gap: 2px; height: 19px; justify-content: center; }
.seg-preview.den i {
  display: block;
  width: 15px;
  height: 2px;
  border-radius: 1px;
  background: currentColor;
  opacity: .5;
}
.seg-preview.den.compact { gap: 1.5px; }
.seg-preview.den.loose { gap: 5.5px; }
.seg-preview.rad {
  width: 15px;
  height: 15px;
  border: 1.5px solid currentColor;
  opacity: .75;
}
.seg-preview.rad.sharp { border-radius: 1px; }
.seg-preview.rad.standard { border-radius: 3.5px; }
.seg-preview.rad.round { border-radius: 6px; }
</style>
