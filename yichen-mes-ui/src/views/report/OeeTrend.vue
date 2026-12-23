<template>
  <div v-loading="loading">
    <el-card shadow="never">
      <template #header>
        <div class="card-head">
          <span>OEE 趋势{{ data ? `（${data.equipmentCode} ${data.equipmentName} · ${data.from} ~ ${data.to}）` : '' }}</span>
          <div class="head-actions">
            <el-date-picker
              v-model="dates"
              type="daterange"
              value-format="YYYY-MM-DD"
              size="small"
              :clearable="false"
              style="width: 240px"
              @change="() => load()"
            />
            <el-select
              v-model="equipmentId"
              size="small"
              filterable
              placeholder="选择设备（必选）"
              style="width: 200px"
              @change="() => load()"
            >
              <el-option
                v-for="eq in equipments"
                :key="eq.id"
                :label="`${eq.code} ${eq.name}`"
                :value="eq.id"
              />
            </el-select>
            <el-button size="small" @click="load">刷新</el-button>
          </div>
        </div>
      </template>

      <el-empty v-if="!equipmentId" description="请选择一台设备查看逐日趋势" />

      <template v-else>
        <el-alert
          v-if="data && data.calendarSource !== 'EQUIPMENT'"
          type="warning"
          :closable="false"
          class="hint-alert"
        >
          该设备没有绑定工作日历，当前按{{
            data.calendarSource === 'DEFAULT' ? '默认日历' : '内置兜底单班（周一至周五 8 小时）'
          }}计算分母；绑定日历后分母才与实际班次一致。
        </el-alert>

        <el-row :gutter="12" class="metrics">
          <el-col v-for="m in metricCards" :key="m.label" :span="4">
            <div class="metric">
              <div class="metric-label">{{ m.label }}</div>
              <div class="metric-value">{{ m.value }}</div>
              <div class="metric-hint">{{ m.hint }}</div>
            </div>
          </el-col>
        </el-row>

        <div class="section-title">
          逐日四比率（%）· 无效日（非工作日 / 未采集 / 今天进行中）断线不补 0
        </div>
        <div ref="chartEl" class="chart" />

        <div class="section-title">逐日明细</div>
        <el-table :data="data?.points || []" size="small" border :row-class-name="rowClass">
          <el-table-column prop="date" label="日期" width="110" />
          <el-table-column label="状态" width="90">
            <template #default="{ row }">
              <el-tag v-if="row.inProgress" size="small" type="info">进行中</el-tag>
              <el-tag v-else-if="row.holiday" size="small" type="info">非工作日</el-tag>
              <el-tag v-else-if="!row.collected" size="small" type="warning">未采集</el-tag>
              <el-tag v-else size="small" type="success">有效</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="calendarMinutes" label="日历(分)" width="86" align="right" />
          <el-table-column prop="plannedProductionMinutes" label="计划生产" width="86" align="right" />
          <el-table-column prop="runMinutes" label="运行" width="76" align="right" />
          <el-table-column prop="downMinutes" label="停机" width="76" align="right" />
          <el-table-column prop="idleMinutes" label="空闲" width="76" align="right" />
          <el-table-column prop="goodQty" label="良品" width="76" align="right" />
          <el-table-column prop="scrapQty" label="报废" width="76" align="right" />
          <el-table-column label="可用性" width="86" align="right">
            <template #default="{ row }">{{ ratio(row.availability) }}</template>
          </el-table-column>
          <el-table-column label="性能" width="86" align="right">
            <template #default="{ row }">{{ ratio(row.performance) }}</template>
          </el-table-column>
          <el-table-column label="质量" width="86" align="right">
            <template #default="{ row }">{{ ratio(row.quality) }}</template>
          </el-table-column>
          <el-table-column label="OEE" width="86" align="right">
            <template #default="{ row }">{{ ratio(row.oee) }}</template>
          </el-table-column>
          <el-table-column label="达标" width="80" align="center" fixed="right">
            <template #default="{ row }">
              <span v-if="row.metTarget === null || row.metTarget === undefined" class="muted">—</span>
              <el-tag v-else-if="row.metTarget" size="small" type="success">达标</el-tag>
              <el-tag v-else size="small" type="danger">未达标</el-tag>
            </template>
          </el-table-column>
        </el-table>

        <div class="note">{{ data?.note }}</div>
      </template>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import echarts, { type ECharts } from '@/utils/echarts'
import { reportApi } from '@/api/report'
import { equipmentApi } from '@/api/base'

const DEFAULT_DAYS = 14

const loading = ref(false)
const data = ref<any>(null)
const equipments = ref<any[]>([])
const equipmentId = ref<number | string | null>(null)
/** 默认留空：el-date-picker 挂载会回写 null，初值只在 load() 里算并显式传下去（踩过坑） */
const dates = ref<[string, string] | null>(null)

const chartEl = ref<HTMLElement | null>(null)
let chart: ECharts | null = null

const ratio = (v?: number | null) => (v == null ? '—' : `${Math.round(v * 1000) / 10}%`)
/** 达标率后端直接给百分数（80.0 = 80%），与 0~1 的比率不是同一口径，别混用 */
const pctValue = (v?: number | null) => (v == null ? '—' : `${Math.round(v * 10) / 10}%`)

const metricCards = computed(() => {
  const d = data.value
  if (!d) return []
  const s = d.summary
  return [
    { label: 'OEE', value: ratio(s.oee), hint: s.oee == null ? '无有效产出' : '可用×性能×质量（区间重算）' },
    { label: '可用性', value: ratio(s.availability), hint: '运行 / 计划生产' },
    { label: '性能', value: ratio(s.performance), hint: '理想工时 / 运行' },
    { label: '质量', value: ratio(s.quality), hint: '良品 /(良品+报废)' },
    {
      label: 'OEE 达标率',
      value: s.achievementRate == null ? '未设目标' : pctValue(s.achievementRate),
      hint: s.achievementRate == null
        ? '在设备台账里设置 OEE 目标'
        : `${s.targetDays} / ${s.validDays} 个有效日达标`
    },
    {
      label: '可用性达标率',
      value: s.availabilityAchievementRate == null ? '未设目标' : pctValue(s.availabilityAchievementRate),
      hint: s.availabilityAchievementRate == null
        ? '在设备台账里设置可用性目标'
        : `${s.availabilityTargetDays} / ${s.validDays} 个有效日达标`
    }
  ]
})

function fmtDate(d: Date) {
  const m = `${d.getMonth() + 1}`.padStart(2, '0')
  const day = `${d.getDate()}`.padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
}

/** 默认近 14 天；右端不能晚于今天（后端硬校验，晚一天就 10001） */
function resolveRange(): [string, string] {
  if (dates.value && dates.value[0] && dates.value[1]) return dates.value
  const to = new Date()
  const from = new Date()
  from.setDate(from.getDate() - (DEFAULT_DAYS - 1))
  return [fmtDate(from), fmtDate(to)]
}

function rowClass({ row }: any) {
  if (!row.valid) return 'row-invalid'
  return row.metTarget === false ? 'row-miss' : ''
}

function renderChart() {
  if (!chartEl.value) return
  chart = chart || echarts.init(chartEl.value)
  const points = data.value?.points || []
  const target = data.value?.oeeTarget
  const pct = (v?: number | null) => (v == null ? null : Math.round(v * 1000) / 10)
  const disabled = points.map((p: any) => !p.valid)

  chart.setOption(
    {
      backgroundColor: 'transparent',
      grid: { left: 48, right: 72, top: 36, bottom: 32 },
      tooltip: {
        trigger: 'axis',
        backgroundColor: 'rgba(15,23,42,.92)',
        borderColor: '#1e293b',
        textStyle: { color: '#e2e8f0' },
        valueFormatter: (v: number) => (v == null ? '—' : `${v}%`)
      },
      legend: {
        data: ['OEE', '可用性', '性能', '质量'],
        right: 10,
        top: 0,
        textStyle: { color: '#94a3b8' },
        itemWidth: 10,
        itemHeight: 10
      },
      xAxis: {
        type: 'category',
        data: points.map((p: any) => p.date.slice(5)),
        boundaryGap: false,
        axisLine: { lineStyle: { color: '#334155' } },
        axisLabel: { color: '#94a3b8' }
      },
      yAxis: {
        type: 'value',
        min: 0,
        max: 100,
        splitLine: { lineStyle: { color: 'rgba(51,65,85,.5)' } },
        axisLabel: { color: '#94a3b8', formatter: '{value}%' }
      },
      series: [
        {
          name: 'OEE',
          type: 'line',
          symbolSize: 7,
          connectNulls: false,
          data: points.map((p: any) => (p.valid ? pct(p.oee) : null)),
          itemStyle: { color: '#38bdf8' },
          lineStyle: { width: 2.5 },
          markArea: {
            silent: true,
            itemStyle: { color: 'rgba(148,163,184,.12)' },
            data: disabled
              .map((d: boolean, i: number) => (d ? i : -1))
              .filter((i: number) => i >= 0)
              .map((i: number) => [{ xAxis: i }, { xAxis: i }])
          },
          markLine:
            target == null
              ? undefined
              : {
                  silent: true,
                  symbol: 'none',
                  lineStyle: { color: '#f97316', type: 'dashed' },
                  label: {
                    color: '#f97316',
                    position: 'insideEndTop',
                    formatter: `目标 ${Number(target)}%`
                  },
                  data: [{ yAxis: Number(target) }]
                }
        },
        {
          name: '可用性',
          type: 'line',
          symbolSize: 5,
          connectNulls: false,
          data: points.map((p: any) => (p.valid ? pct(p.availability) : null)),
          itemStyle: { color: '#22c55e' },
          lineStyle: { width: 1.6 }
        },
        {
          name: '性能',
          type: 'line',
          symbolSize: 5,
          connectNulls: false,
          data: points.map((p: any) => (p.valid ? pct(p.performance) : null)),
          itemStyle: { color: '#f59e0b' },
          lineStyle: { width: 1.6 }
        },
        {
          name: '质量',
          type: 'line',
          symbolSize: 5,
          connectNulls: false,
          data: points.map((p: any) => (p.valid ? pct(p.quality) : null)),
          itemStyle: { color: '#a855f7' },
          lineStyle: { width: 1.6 }
        }
      ]
    },
    true
  )
}

async function load(next?: [string, string]) {
  if (!equipmentId.value) {
    data.value = null
    return
  }
  // 显式传区间：不读 dates.value，picker 挂载回写会把它清空
  const [from, to] = next && next[0] && next[1] ? next : resolveRange()
  dates.value = [from, to]
  loading.value = true
  try {
    data.value = await reportApi.equipmentOeeTrend({ from, to, equipmentId: equipmentId.value })
    await nextTick()
    renderChart()
  } catch {
    /* 拦截器已提示 */
  } finally {
    loading.value = false
  }
}

function resize() {
  chart?.resize()
}

onMounted(async () => {
  const range = resolveRange()
  await load(range)
  try {
    const page = (await equipmentApi.list({ pageNum: 1, pageSize: 500 })) as any
    equipments.value = page.records || []
    if (!equipmentId.value && equipments.value.length > 0) {
      equipmentId.value = equipments.value[0].id
      await load(range)
    }
  } catch {
    /* 下拉拿不到不影响主区 */
  }
  window.addEventListener('resize', resize)
})

onBeforeUnmount(() => {
  window.removeEventListener('resize', resize)
  chart?.dispose()
  chart = null
})
</script>

<style scoped>
.card-head { display: flex; align-items: center; justify-content: space-between; }
.head-actions { display: flex; align-items: center; gap: 8px; }
.hint-alert { margin-bottom: 12px; }
.metrics { margin-bottom: 6px; }
.metric {
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  padding: 10px 12px;
  margin-bottom: 12px;
}
.metric-label { color: var(--el-text-color-secondary); font-size: 12px; }
.metric-value { font-size: 18px; font-weight: 600; margin: 2px 0; }
.metric-hint { color: var(--el-text-color-secondary); font-size: 12px; }
.section-title { font-weight: 600; margin: 10px 0 8px; }
.chart { height: 340px; width: 100%; }
.muted { color: var(--el-text-color-placeholder); }
.note {
  margin-top: 12px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.6;
}
:deep(.row-invalid) { color: var(--el-text-color-secondary); }
:deep(.row-miss) .cell { color: var(--el-color-danger); }
</style>
