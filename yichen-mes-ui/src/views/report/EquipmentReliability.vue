<template>
  <div v-loading="loading">
    <el-card shadow="never">
      <template #header>
        <div class="card-head">
          <span>设备可靠性（{{ rangeText }}）</span>
          <div class="head-actions">
            <el-date-picker
              v-model="dates"
              type="daterange"
              value-format="YYYY-MM-DD"
              size="small"
              :shortcuts="shortcuts"
              style="width: 250px"
              @change="load"
            />
            <el-select
              v-model="equipmentId"
              size="small"
              clearable
              filterable
              placeholder="全部设备"
              style="width: 190px"
              @change="load"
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

      <el-alert v-if="unclassifiedCount > 0" type="warning" :closable="false" class="loose-alert">
        有 {{ unclassifiedCount }} 次停机没有填原因（{{ unclassifiedMinutes }} 分钟），未分类不会被算成设备故障——
        补录停机原因后 MTBF / MTTR 才准
      </el-alert>

      <el-row :gutter="12" class="metrics">
        <el-col v-for="m in metricCards" :key="m.label" :span="5">
          <div class="metric">
            <div class="metric-label">{{ m.label }}</div>
            <div class="metric-value">{{ m.value }}</div>
            <div class="metric-hint">{{ m.hint }}</div>
          </div>
        </el-col>
      </el-row>

      <el-table
        :data="rows"
        size="small"
        border
        show-summary
        :summary-method="summaryMethod"
        :row-class-name="rowClass"
      >
        <el-table-column prop="equipmentCode" label="设备编码" width="120" />
        <el-table-column prop="equipmentName" label="设备名称" width="150" show-overflow-tooltip />
        <el-table-column label="可用性" width="88" align="right">
          <template #default="{ row }">
            <span :class="{ bad: row.availability != null && row.availability < 0.6 }">
              {{ pct(row.availability) }}
            </span>
          </template>
        </el-table-column>
        <el-table-column prop="failureCount" label="故障次数" width="84" align="right" />
        <el-table-column label="MTTR（停机）" width="100" align="right">
          <template #default="{ row }">{{ num(row.mttrMinutes) }}</template>
        </el-table-column>
        <el-table-column label="MTBF（运行）" width="100" align="right">
          <template #default="{ row }">{{ num(row.mtbfHours) }}</template>
        </el-table-column>
        <el-table-column label="平均修复（工时）" width="112" align="right">
          <template #default="{ row }">{{ num(row.avgRepairMinutes) }}</template>
        </el-table-column>
        <el-table-column label="维修单" width="100" align="right">
          <template #default="{ row }">
            <span>{{ row.correctiveDoneCount }} / {{ row.correctiveOpenCount }}</span>
          </template>
        </el-table-column>
        <el-table-column label="备件成本" width="128" align="right">
          <template #default="{ row }">
            <div>{{ money(row.spareCost) }}</div>
            <div class="sub">其中故障 {{ money(row.correctiveCost) }}</div>
          </template>
        </el-table-column>
        <el-table-column label="点检 / 异常率" width="116" align="right">
          <template #default="{ row }">
            <div>{{ row.checkSheetCount }} 单</div>
            <div class="sub">{{ pct(row.checkNgRate) }}</div>
          </template>
        </el-table-column>
      </el-table>

      <div class="note">
        <div>MTTR：停机区间时长 ÷ 故障次数（设备停着的全部时长，含非班次与等件），单位分钟。</div>
        <div>MTBF：运行分钟 ÷ 60 ÷ 故障次数，单位小时；平均修复：维修任务 started→finished ÷ 完成单数，单位分钟。</div>
        <div>维修单列「完成 / 未完成」，未完成是当前仍未修完的数（不受统计区间限制）。</div>
        <div v-if="note">{{ note }}</div>
      </div>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { reportApi } from '@/api/report'
import { equipmentApi } from '@/api/base'

const loading = ref(false)
const data = ref<any>(null)
const equipments = ref<any[]>([])
/** 默认留空：el-date-picker 挂载会回写 null，初值放在 load() 里算，避免首次请求丢区间（坑 68） */
const dates = ref<[string, string] | null>(null)
const equipmentId = ref<number | string | null>(null)

const rows = computed<any[]>(() => data.value?.rows || [])
const summary = computed<any>(() => data.value?.summary || null)
const note = computed<string>(() => data.value?.note || '')
const unclassifiedCount = computed(() => summary.value?.unclassifiedDownCount || 0)
const unclassifiedMinutes = computed(() => {
  const list = rows.value
  return list.reduce((acc, r) => acc + (r.unclassifiedDownMinutes || 0), 0)
})

const shortcuts = [
  {
    text: '近 30 天',
    value: () => {
      const end = new Date()
      const start = new Date()
      start.setDate(start.getDate() - 29)
      return [start, end]
    }
  },
  {
    text: '近 90 天',
    value: () => {
      const end = new Date()
      const start = new Date()
      start.setDate(start.getDate() - 89)
      return [start, end]
    }
  },
  {
    text: '近 365 天',
    value: () => {
      const end = new Date()
      const start = new Date()
      start.setDate(start.getDate() - 364)
      return [start, end]
    }
  }
]

const rangeText = computed(() => {
  const [from, to] = resolveRange()
  return `${from} ~ ${to}`
})

const metricCards = computed(() => {
  const s = summary.value
  if (!s) return []
  return [
    { label: '有活动设备', value: `${s.activeEquipmentCount} 台`, hint: `台账 ${s.equipmentCount} 台` },
    { label: '故障次数', value: `${s.failureCount}`, hint: `其它原因 ${s.otherDownCount} 次，计划停机 ${s.plannedDownCount} 次` },
    { label: 'MTTR / MTBF', value: `${num(s.mttrMinutes)} 分 / ${num(s.mtbfHours)} h`, hint: '合计为池化口径，不是各行平均' },
    { label: '备件成本', value: money(s.spareCost), hint: `其中故障维修 ${money(s.correctiveCost)}` },
    { label: '待修维修单', value: `${s.correctiveOpenCount}`, hint: `本期完成 ${s.correctiveDoneCount} 张` }
  ]
})

function resolveRange(): [string, string] {
  if (dates.value && dates.value[0] && dates.value[1]) return dates.value
  const to = new Date()
  const from = new Date()
  from.setDate(from.getDate() - 29)
  return [fmtDate(from), fmtDate(to)]
}

function fmtDate(d: Date) {
  const m = `${d.getMonth() + 1}`.padStart(2, '0')
  const day = `${d.getDate()}`.padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
}

const pct = (v?: number | null) => (v == null ? '—' : `${(v * 100).toFixed(1)}%`)
const num = (v?: number | string | null) => (v == null || v === '' ? '—' : `${v}`)
const money = (v?: number | string | null) => {
  if (v == null || v === '') return '—'
  const n = Number(v)
  return `¥${n.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`
}

function rowClass({ row }: any) {
  return row.availability != null && row.availability < 0.6 ? 'row-bad' : ''
}

/** 合计行：全部数字来自后端池化的 summary，前端不做任何再计算 */
function summaryMethod() {
  const s = summary.value
  if (!s) return []
  return [
    '合计',
    `${s.activeEquipmentCount} 台`,
    pct(s.availability),
    `${s.failureCount}`,
    num(s.mttrMinutes),
    num(s.mtbfHours),
    num(s.avgRepairMinutes),
    `${s.correctiveDoneCount} / ${s.correctiveOpenCount}`,
    money(s.spareCost),
    `${s.checkSheetCount} 单 / ${pct(s.checkNgRate)}`
  ]
}

async function load() {
  const [from, to] = resolveRange()
  loading.value = true
  try {
    data.value = await reportApi.equipmentReliability({
      from,
      to,
      equipmentId: equipmentId.value || undefined
    })
  } catch {
    /* 拦截器已提示 */
  } finally {
    loading.value = false
  }
}

onMounted(async () => {
  await load()
  try {
    const list = (await equipmentApi.list({ pageNum: 1, pageSize: 500 })) as any
    equipments.value = list.records || []
  } catch {
    /* 下拉拿不到不影响主报表 */
  }
})
</script>

<style scoped>
.card-head { display: flex; align-items: center; justify-content: space-between; }
.head-actions { display: flex; align-items: center; gap: 8px; }
.loose-alert { margin-bottom: 12px; }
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
.sub { color: var(--el-text-color-secondary); font-size: 12px; }
.bad { color: var(--el-color-danger); }
.note {
  margin-top: 12px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.7;
}
:deep(.row-bad) { color: var(--el-color-danger); }
</style>
