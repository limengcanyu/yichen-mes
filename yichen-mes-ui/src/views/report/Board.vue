<template>
  <div ref="boardEl" class="board">
    <div class="board-head">
      <div class="brand">
        <span class="dot"></span>
        <span class="title">易宸 MES · 车间生产看板</span>
        <span class="sub">机加工车间 / 传动轴生产线</span>
      </div>
      <div class="tools">
        <span class="stamp">更新于 {{ updatedAt }}</span>
        <el-radio-group v-model="days" size="small" @change="loadAll">
          <el-radio-button :value="7">近 7 天</el-radio-button>
          <el-radio-button :value="14">近 14 天</el-radio-button>
          <el-radio-button :value="30">近 30 天</el-radio-button>
        </el-radio-group>
        <el-button size="small" plain @click="toggleFullscreen">{{ isFull ? '退出全屏' : '全屏' }}</el-button>
      </div>
    </div>

    <div class="kpis">
      <div v-for="k in kpis" :key="k.label" class="kpi" :class="k.tone">
        <div class="kpi-label">{{ k.label }}</div>
        <div class="kpi-value">
          {{ k.value }}<small v-if="k.unit">{{ k.unit }}</small>
        </div>
        <div class="kpi-hint">{{ k.hint }}</div>
      </div>
    </div>

    <div class="charts">
      <div class="panel wide">
        <div class="panel-title">产量趋势<span>末道工序合格产出 / 全工序报废</span></div>
        <div ref="trendEl" class="chart"></div>
      </div>
      <div class="panel">
        <div class="panel-title">工单状态分布<span>共 {{ overview.totalWorkOrders }} 张</span></div>
        <div ref="pieEl" class="chart"></div>
      </div>
    </div>

    <div class="foot">
      <span>数据口径：产量取末道工序已确认报工；达成率 = 按期完工工单 / 窗口内完工工单；检验合格率取已判定检验单。</span>
      <span>每 30 秒自动刷新 · <el-link type="primary" @click="loadAll">立即刷新</el-link></span>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import echarts, { type ECharts } from '@/utils/echarts'
import { reportApi } from '@/api/report'

const days = ref(7)
const boardEl = ref<HTMLElement>()
const trendEl = ref<HTMLElement>()
const pieEl = ref<HTMLElement>()
const isFull = ref(false)
const updatedAt = ref('--:--:--')

let trendChart: ECharts | null = null
let pieChart: ECharts | null = null
let timer: number | undefined

const overview = reactive<any>({
  outputQty: 0, scrapQty: 0, yieldRate: 0, todayOutput: 0,
  wipWorkOrders: 0, totalWorkOrders: 0, completedWorkOrders: 0, onTimeRate: 0,
  inspectionCount: 0, inspectionPassRate: 0, openNcrCount: 0, pendingTasks: 0,
  workOrderStatus: [] as any[]
})
const trend = ref<any[]>([])

const STATUS_TEXT: Record<string, string> = {
  CREATED: '待排程', SCHEDULED: '已排程', RELEASED: '已下达', IN_PROGRESS: '生产中',
  ON_HOLD: '挂起', COMPLETED: '已完工', CLOSED: '已关闭', CANCELED: '已取消'
}

const kpis = computed(() => [
  { label: '今日产出', value: num(overview.todayOutput), unit: ' 件', hint: '末道工序合格数', tone: 'primary' },
  { label: `${days.value} 天累计产出`, value: num(overview.outputQty), unit: ' 件', hint: `报废 ${num(overview.scrapQty)} 件`, tone: '' },
  { label: '良率', value: overview.yieldRate.toFixed(2), unit: '%', hint: '合格 / (合格 + 报废)', tone: overview.yieldRate >= 98 ? 'good' : 'warn' },
  { label: '在制工单', value: overview.wipWorkOrders, unit: ' 张', hint: `待办工序 ${overview.pendingTasks} 项`, tone: 'primary' },
  { label: '计划达成率', value: overview.onTimeRate.toFixed(1), unit: '%', hint: `完工 ${overview.completedWorkOrders} 张`, tone: overview.onTimeRate >= 90 ? 'good' : 'warn' },
  { label: '检验合格率', value: overview.inspectionPassRate.toFixed(1), unit: '%', hint: `${overview.inspectionCount} 张检验单`, tone: overview.inspectionPassRate >= 98 ? 'good' : 'warn' },
  { label: '未关闭 NCR', value: overview.openNcrCount, unit: ' 项', hint: '不合格品待处置', tone: overview.openNcrCount > 0 ? 'warn' : 'good' }
])

function num(v: any) {
  const n = Number(v || 0)
  return Number.isInteger(n) ? n : n.toFixed(2)
}

async function loadAll() {
  try {
    const [o, t]: any[] = await Promise.all([
      reportApi.overview(days.value),
      reportApi.trend(days.value)
    ])
    Object.assign(overview, o || {})
    trend.value = t || []
    updatedAt.value = new Date().toLocaleTimeString('zh-CN', { hour12: false })
    renderTrend()
    renderPie()
  } catch {
    /* 拦截器已提示 */
  }
}

function renderTrend() {
  if (!trendEl.value) return
  trendChart = trendChart || echarts.init(trendEl.value)
  const dates = trend.value.map((p: any) => p.date.slice(5))
  trendChart.setOption({
    backgroundColor: 'transparent',
    grid: { left: 46, right: 20, top: 30, bottom: 30 },
    tooltip: { trigger: 'axis', backgroundColor: 'rgba(15,23,42,.92)', borderColor: '#1e293b', textStyle: { color: '#e2e8f0' } },
    legend: { data: ['合格产出', '报废'], right: 10, top: 0, textStyle: { color: '#94a3b8' }, itemWidth: 10, itemHeight: 10 },
    xAxis: {
      type: 'category', data: dates, boundaryGap: false,
      axisLine: { lineStyle: { color: '#334155' } },
      axisLabel: { color: '#94a3b8' }
    },
    yAxis: {
      type: 'value',
      splitLine: { lineStyle: { color: 'rgba(51,65,85,.5)' } },
      axisLabel: { color: '#94a3b8' }
    },
    series: [
      {
        name: '合格产出', type: 'line', smooth: true, symbolSize: 7,
        data: trend.value.map((p: any) => Number(p.qualifiedQty)),
        itemStyle: { color: '#38bdf8' }, lineStyle: { width: 2.5 },
        areaStyle: {
          color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [
            { offset: 0, color: 'rgba(56,189,248,.35)' },
            { offset: 1, color: 'rgba(56,189,248,.02)' }
          ])
        }
      },
      {
        name: '报废', type: 'bar', barWidth: 10,
        data: trend.value.map((p: any) => Number(p.scrapQty)),
        itemStyle: { color: '#f97316', borderRadius: [3, 3, 0, 0] }
      }
    ]
  })
}

function renderPie() {
  if (!pieEl.value) return
  pieChart = pieChart || echarts.init(pieEl.value)
  const palette = ['#38bdf8', '#22c55e', '#f59e0b', '#a855f7', '#f43f5e', '#64748b', '#0ea5e9', '#94a3b8']
  const data = (overview.workOrderStatus || []).map((s: any, i: number) => ({
    name: STATUS_TEXT[s.status] || s.status,
    value: s.count,
    itemStyle: { color: palette[i % palette.length] }
  }))
  pieChart.setOption({
    backgroundColor: 'transparent',
    tooltip: { trigger: 'item', backgroundColor: 'rgba(15,23,42,.92)', borderColor: '#1e293b', textStyle: { color: '#e2e8f0' } },
    legend: { orient: 'vertical', right: 4, top: 'center', textStyle: { color: '#94a3b8' }, itemWidth: 8, itemHeight: 8 },
    series: [{
      type: 'pie', radius: ['46%', '72%'], center: ['34%', '50%'],
      data, avoidLabelOverlap: true,
      label: { color: '#e2e8f0', formatter: '{b}\n{c}' },
      labelLine: { lineStyle: { color: '#475569' } }
    }]
  })
}

function resize() {
  trendChart?.resize()
  pieChart?.resize()
}

function toggleFullscreen() {
  const el = boardEl.value
  if (!el) return
  if (!document.fullscreenElement) {
    el.requestFullscreen?.().then(() => { isFull.value = true }).catch(() => {})
  } else {
    document.exitFullscreen?.().then(() => { isFull.value = false }).catch(() => {})
  }
}

onMounted(() => {
  loadAll()
  timer = window.setInterval(loadAll, 30000)
  window.addEventListener('resize', resize)
})

onBeforeUnmount(() => {
  if (timer) window.clearInterval(timer)
  window.removeEventListener('resize', resize)
  trendChart?.dispose()
  pieChart?.dispose()
})
</script>

<style scoped>
.board {
  min-height: calc(100vh - 100px);
  margin: -20px;
  padding: 20px 24px 12px;
  background: radial-gradient(1200px 500px at 20% -10%, #10233c 0%, #0b1220 45%, #070c16 100%);
  color: #e2e8f0;
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.board:fullscreen { padding: 28px 32px; min-height: 100vh; }
.board-head { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 12px; }
.brand { display: flex; align-items: baseline; gap: 10px; }
.brand .dot { width: 8px; height: 8px; border-radius: 50%; background: #22c55e; box-shadow: 0 0 10px #22c55e; align-self: center; }
.brand .title { font-size: 20px; font-weight: 600; letter-spacing: 1px; }
.brand .sub { font-size: 12px; color: #64748b; }
.tools { display: flex; align-items: center; gap: 12px; }
.stamp { font-size: 12px; color: #64748b; }
.kpis { display: grid; grid-template-columns: repeat(7, 1fr); gap: 12px; }
.kpi {
  background: linear-gradient(180deg, rgba(30,41,59,.85), rgba(15,23,42,.85));
  border: 1px solid rgba(56,189,248,.12);
  border-radius: 10px; padding: 14px 16px;
}
.kpi-label { font-size: 12px; color: #94a3b8; }
.kpi-value { font-size: 28px; font-weight: 600; margin-top: 6px; font-variant-numeric: tabular-nums; }
.kpi-value small { font-size: 13px; font-weight: 400; color: #94a3b8; margin-left: 2px; }
.kpi-hint { font-size: 12px; color: #64748b; margin-top: 4px; }
.kpi.primary .kpi-value { color: #38bdf8; }
.kpi.good .kpi-value { color: #22c55e; }
.kpi.warn .kpi-value { color: #f59e0b; }
.charts { display: grid; grid-template-columns: 2fr 1fr; gap: 16px; flex: 1; min-height: 320px; }
.panel {
  background: linear-gradient(180deg, rgba(30,41,59,.75), rgba(15,23,42,.75));
  border: 1px solid rgba(56,189,248,.10);
  border-radius: 10px; padding: 14px 16px 8px; display: flex; flex-direction: column; min-height: 0;
}
.panel-title { font-size: 14px; font-weight: 500; display: flex; justify-content: space-between; align-items: baseline; }
.panel-title span { font-size: 12px; color: #64748b; font-weight: 400; }
.chart { flex: 1; min-height: 260px; }
.foot { display: flex; justify-content: space-between; font-size: 12px; color: #475569; flex-wrap: wrap; gap: 8px; }
@media (max-width: 1400px) {
  .kpis { grid-template-columns: repeat(4, 1fr); }
  .charts { grid-template-columns: 1fr; }
}
</style>
