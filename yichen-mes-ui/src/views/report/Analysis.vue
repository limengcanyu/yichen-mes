<template>
  <div>
    <el-tabs v-model="tab" @tab-change="onTabChange">
      <!-- OEE -->
      <el-tab-pane label="OEE 设备综合效率" name="oee">
        <el-card shadow="never">
          <template #header>
            <div class="card-head">
              <span>OEE 三率分解（{{ oee.from || '—' }} ~ {{ oee.to || '—' }}）</span>
              <div class="head-actions">
                <el-radio-group v-model="oeeDays" size="small" @change="loadOee">
                  <el-radio-button :value="7">近 7 天</el-radio-button>
                  <el-radio-button :value="30">近 30 天</el-radio-button>
                  <el-radio-button :value="90">近 90 天</el-radio-button>
                </el-radio-group>
              </div>
            </div>
          </template>

          <el-row :gutter="16">
            <el-col :span="6" v-for="m in oeeMeters" :key="m.key">
              <div class="meter" :class="m.tone">
                <el-progress
                  type="dashboard"
                  :percentage="pct(m.value)"
                  :width="132"
                  :stroke-width="10"
                  :color="m.color"
                />
                <div class="meter-label">{{ m.label }}</div>
                <div class="meter-value">{{ (m.value * 100).toFixed(1) }}%</div>
              </div>
            </el-col>
          </el-row>

          <div v-if="oee.note" class="note">
            <el-icon><InfoFilled /></el-icon>
            <span>{{ oee.note }}</span>
          </div>

          <el-descriptions :column="4" border style="margin-top: 16px">
            <el-descriptions-item label="完工工序任务">{{ oee.taskCount }} 项</el-descriptions-item>
            <el-descriptions-item label="计划时间">{{ oee.plannedMinutes }} 分钟</el-descriptions-item>
            <el-descriptions-item label="实际运行">{{ oee.runMinutes }} 分钟</el-descriptions-item>
            <el-descriptions-item label="异常停机">{{ oee.downtimeMinutes }} 分钟</el-descriptions-item>
            <el-descriptions-item label="合格产出">{{ num(oee.goodQty) }} 件</el-descriptions-item>
            <el-descriptions-item label="报废">{{ num(oee.scrapQty) }} 件</el-descriptions-item>
            <el-descriptions-item label="性能率原值">
              {{ oee.performanceRaw == null ? '—' : (oee.performanceRaw * 100).toFixed(1) + '%' }}
            </el-descriptions-item>
            <el-descriptions-item label="OEE 等级">
              <el-tag :type="oeeGrade.type" size="small">{{ oeeGrade.text }}</el-tag>
            </el-descriptions-item>
          </el-descriptions>
        </el-card>
      </el-tab-pane>

      <!-- SPC -->
      <el-tab-pane label="SPC 过程控制" name="spc">
        <el-card shadow="never">
          <template #header>
            <div class="card-head">
              <span>单值控制图（I 图）与过程能力</span>
              <div class="head-actions">
                <el-select v-model="spcItem" placeholder="选择检验项" size="small" style="width: 180px" @change="loadSpc">
                  <el-option v-for="it in spcItems" :key="it.itemName" :label="`${it.itemName}（${it.count}）`" :value="it.itemName" />
                </el-select>
                <el-button size="small" plain @click="loadSpc">刷新</el-button>
              </div>
            </div>
          </template>

          <el-empty v-if="!spcItems.length" description="暂无可用实测数据（需检验单已判定且记录了实测值）" />

          <template v-else>
            <el-row :gutter="12" class="spc-metrics">
              <el-col :span="4"><div class="metric"><div class="m-label">样本数 n</div><div class="m-value">{{ chart.count }}</div></div></el-col>
              <el-col :span="4"><div class="metric"><div class="m-label">中心线 CL</div><div class="m-value">{{ fmt(chart.cl) }}</div></div></el-col>
              <el-col :span="4"><div class="metric"><div class="m-label">规格 USL / LSL</div><div class="m-value small">{{ fmt(chart.usl) }} / {{ fmt(chart.lsl) }}</div></div></el-col>
              <el-col :span="4">
                <div class="metric">
                  <div class="m-label">Cp</div>
                  <div class="m-value" :class="capClass(chart.cp)">{{ fmt(chart.cp) }}</div>
                </div>
              </el-col>
              <el-col :span="4">
                <div class="metric">
                  <div class="m-label">Cpk</div>
                  <div class="m-value" :class="capClass(chart.cpk)">{{ fmt(chart.cpk) }}</div>
                </div>
              </el-col>
              <el-col :span="4"><div class="metric"><div class="m-label">控制限 UCL / LCL</div><div class="m-value small">{{ fmt(chart.ucl) }} / {{ fmt(chart.lcl) }}</div></div></el-col>
            </el-row>

            <div ref="spcEl" class="spc-chart"></div>

            <div v-if="chart.alarms?.length" class="alarms">
              <div class="alarms-title"><el-icon><WarningFilled /></el-icon> SPC 判异与能力提示</div>
              <ul><li v-for="(a, i) in chart.alarms" :key="i">{{ a }}</li></ul>
            </div>
            <div v-else class="alarms ok">
              <el-icon><CircleCheckFilled /></el-icon> 过程受控，未发现异常模式
            </div>
          </template>
        </el-card>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import echarts, { type ECharts } from '@/utils/echarts'
import { reportApi } from '@/api/report'

const route = useRoute()
const router = useRouter()

const tab = ref(route.path.endsWith('/spc') ? 'spc' : 'oee')
const oeeDays = ref(30)
const oee = reactive<any>({ availability: 0, performance: 0, quality: 0, oee: 0, note: '', workOrderStatus: [] })
const spcItems = ref<any[]>([])
const spcItem = ref('')
const chart = reactive<any>({ points: [], alarms: [] })
const spcEl = ref<HTMLElement>()
let spcChart: ECharts | null = null

const oeeMeters = computed(() => [
  { key: 'a', label: '可用性 Availability', value: oee.availability || 0, color: '#409eff', tone: '' },
  { key: 'p', label: '性能率 Performance', value: oee.performance || 0, color: '#18a058', tone: '' },
  { key: 'q', label: '质量率 Quality', value: oee.quality || 0, color: '#e6a23c', tone: '' },
  { key: 'o', label: 'OEE', value: oee.oee || 0, color: '#7c3aed', tone: 'total' }
])

const oeeGrade = computed(() => {
  const v = oee.oee || 0
  if (v >= 0.85) return { text: '世界级（≥85%）', type: 'success' as const }
  if (v >= 0.7) return { text: '良好（70%~85%）', type: 'primary' as const }
  if (v >= 0.5) return { text: '一般（50%~70%）', type: 'warning' as const }
  return { text: '待改善（<50%）', type: 'danger' as const }
})

function pct(v: number) { return Math.max(0, Math.min(100, Math.round((v || 0) * 1000) / 10)) }
function num(v: any) { const n = Number(v || 0); return Number.isInteger(n) ? n : n.toFixed(2) }
function fmt(v: any) { return v == null ? '—' : Number(v).toFixed(3) }
function capClass(v: any) {
  if (v == null) return ''
  if (v >= 1.33) return 'good'
  if (v >= 1.0) return 'warn'
  return 'bad'
}

async function loadOee() {
  try {
    const data: any = await reportApi.oee(oeeDays.value)
    Object.assign(oee, data || {})
  } catch { /* 已提示 */ }
}

async function loadSpcItems() {
  try {
    const items: any = await reportApi.spcItems()
    spcItems.value = items || []
    if (!spcItem.value && spcItems.value.length) {
      spcItem.value = spcItems.value[0].itemName as string
    }
    if (spcItem.value) await loadSpc()
  } catch { /* 已提示 */ }
}

async function loadSpc() {
  if (!spcItem.value) return
  try {
    const data: any = await reportApi.spcChart(spcItem.value, 30)
    Object.assign(chart, data || {})
    renderSpc()
  } catch { /* 已提示 */ }
}

function renderSpc() {
  // 隐藏的 tab 容器宽度为 0，此时初始化 ECharts 会得到 0 尺寸，等切换 tab 后再渲染
  if (!spcEl.value || spcEl.value.clientWidth === 0) return
  spcChart = spcChart || echarts.init(spcEl.value)
  const points = chart.points || []
  const values = points.map((p: any) => p.value)
  const normal = points.map((p: any) => (p.outOfControl ? null : p.value))
  const abnormal = points.map((p: any) => (p.outOfControl ? p.value : null))
  const markLines: any[] = []
  const push = (y: any, name: string, color: string, type: string) => {
    if (y == null) return
    markLines.push({ yAxis: y, label: { formatter: `${name} ${Number(y).toFixed(3)}`, position: 'insideEndTop', color }, lineStyle: { color, type, width: 1 }, name })
  }
  push(chart.ucl, 'UCL', '#f56c6c', 'dashed')
  push(chart.cl, 'CL', '#409eff', 'solid')
  push(chart.lcl, 'LCL', '#f56c6c', 'dashed')
  push(chart.usl, 'USL', '#e6a23c', 'dotted')
  push(chart.lsl, 'LSL', '#e6a23c', 'dotted')

  spcChart.setOption({
    grid: { left: 56, right: 30, top: 30, bottom: 50 },
    tooltip: {
      trigger: 'axis',
      formatter: (ps: any[]) => {
        const p = points[ps[0].dataIndex]
        if (!p) return ''
        return `${p.label}<br/>实测 ${p.value}${p.outOfControl ? '（失控）' : ''}`
      }
    },
    xAxis: {
      type: 'category', data: points.map((p: any) => p.index),
      axisLabel: { color: '#909399' }, axisLine: { lineStyle: { color: '#dcdfe6' } }
    },
    yAxis: {
      type: 'value', scale: true, axisLabel: { color: '#909399' },
      splitLine: { lineStyle: { color: '#f0f2f5' } }
    },
    series: [
      {
        name: '实测值', type: 'line', data: values, smooth: false, symbolSize: 7,
        lineStyle: { color: '#409eff', width: 2 }, itemStyle: { color: '#409eff' },
        markLine: { silent: true, symbol: 'none', data: markLines }
      },
      {
        name: '失控点', type: 'scatter', data: abnormal, symbolSize: 12,
        itemStyle: { color: '#f56c6c' }, z: 5
      },
      {
        name: '受控点', type: 'scatter', data: normal, symbolSize: 6,
        itemStyle: { color: '#409eff' }, z: 4, symbol: 'circle'
      }
    ],
    legend: { data: ['实测值', '失控点'], right: 10, top: 0 }
  }, true)
}

function onTabChange(name: string) {
  router.replace(name === 'spc' ? '/report/spc' : '/report/oee')
  if (name === 'spc') setTimeout(() => { renderSpc(); spcChart?.resize() }, 60)
}

watch(() => route.path, (p) => {
  const next = p.endsWith('/spc') ? 'spc' : 'oee'
  if (next !== tab.value) tab.value = next
})

onMounted(async () => {
  await Promise.all([loadOee(), loadSpcItems()])
  window.addEventListener('resize', () => spcChart?.resize())
})

onBeforeUnmount(() => {
  spcChart?.dispose()
  spcChart = null
})
</script>

<style scoped>
.card-head { display: flex; justify-content: space-between; align-items: center; }
.head-actions { display: flex; gap: 8px; align-items: center; }
.meter { text-align: center; padding: 4px 0 12px; }
.meter-label { font-size: 13px; color: #606266; margin-top: 4px; }
.meter-value { font-size: 18px; font-weight: 600; color: #303133; }
.meter.total .meter-value { color: #7c3aed; }
.note { margin-top: 16px; padding: 10px 14px; background: #f4f8ff; border-left: 3px solid #409eff; border-radius: 4px; font-size: 13px; color: #4b5563; display: flex; gap: 8px; align-items: flex-start; line-height: 1.6; }
.spc-metrics { margin-bottom: 8px; }
.metric { background: #f7f9fc; border-radius: 6px; padding: 10px 12px; }
.m-label { font-size: 12px; color: #909399; }
.m-value { font-size: 18px; font-weight: 600; color: #303133; margin-top: 4px; }
.m-value.small { font-size: 14px; }
.m-value.good { color: #18a058; }
.m-value.warn { color: #e6a23c; }
.m-value.bad { color: #f56c6c; }
.spc-chart { height: 360px; width: 100%; }
.alarms { margin-top: 12px; padding: 10px 14px; border-radius: 4px; background: #fef6f6; border-left: 3px solid #f56c6c; font-size: 13px; color: #7a2e2e; }
.alarms.ok { background: #f2fbf5; border-left-color: #18a058; color: #1e6b3a; display: flex; align-items: center; gap: 6px; }
.alarms-title { display: flex; align-items: center; gap: 6px; font-weight: 500; margin-bottom: 6px; }
.alarms ul { margin: 0; padding-left: 18px; line-height: 1.8; }
</style>
