<template>
  <el-card>
    <div class="toolbar">
      <el-date-picker v-model="range" type="daterange" unlink-panels value-format="YYYY-MM-DD"
        start-placeholder="起" end-placeholder="止" style="width: 240px" @change="load" />
      <el-button type="primary" style="margin-left: 12px" :loading="loading" @click="load">计算粗能力</el-button>
      <el-checkbox v-model="onlyKey" style="margin-left: 12px" @change="load">只看关键工序</el-checkbox>
      <el-checkbox v-model="includeUnscheduled" style="margin-left: 8px" @change="load">
        含已落单未排程
      </el-checkbox>
      <el-button style="margin-left: 8px" :disabled="!view.cells?.length" @click="exportCsv">导出 CSV</el-button>
      <el-tooltip content="把「还没开工的活」按工序工时折算成工位类型的日负荷，看哪组会爆；已排程的工序不重复计入"
        placement="top">
        <span class="hint">口径</span>
      </el-tooltip>
    </div>

    <el-alert v-for="(note, i) in view.notes || []" :key="`n${i}`" type="warning" :closable="false"
      show-icon class="tip" :title="note" />

    <div class="stats">
      <div>
        <div class="stat-title">窗口</div>
        <div class="range-text">{{ view.from || '—' }} ~ {{ view.to || '—' }}</div>
      </div>
      <el-statistic title="参与需求（条）" :value="view.summary.demandCount || 0" />
      <el-statistic title="资源组（个）" :value="view.summary.groupCount || 0" />
      <el-statistic title="超载格（个）" :value="view.summary.overloadedCells || 0"
        :value-style="view.summary.overloadedCells ? { color: 'var(--el-color-danger)' } : undefined" />
      <el-statistic title="总负荷（分钟）" :value="view.summary.totalLoadMinutes || 0" />
      <el-statistic title="总产能（分钟）" :value="view.summary.totalCapacityMinutes || 0" />
      <el-statistic title="平均利用率" :value="avgPercent" suffix="%" />
      <el-statistic title="未定位（分钟）" :value="view.summary.unassignedMinutes || 0"
        :value-style="view.summary.unassignedMinutes ? { color: 'var(--el-color-warning)' } : undefined" />
      <el-statistic title="已逾期（分钟）" :value="view.summary.overdueMinutes || 0"
        :value-style="view.summary.overdueMinutes ? { color: 'var(--el-color-danger)' } : undefined" />
      <el-statistic title="赶不上交期（工单）" :value="view.summary.lateOrderCount || 0" />
    </div>

    <el-table :data="rows" border size="small" class="grid" v-loading="loading"
      empty-text="没有可用资源组（请先在工厂建模里维护工位与其工位类型）">
      <el-table-column label="资源组" min-width="130" fixed>
        <template #default="{ row }">
          <div class="type">{{ row.stationType }}</div>
          <div class="type-sub">{{ row.stationCount }} 台</div>
        </template>
      </el-table-column>
      <el-table-column v-for="d in dates" :key="d" min-width="92" align="center">
        <template #header>
          <div class="head-day">{{ d.slice(5) }}</div>
          <div class="head-week">{{ week(d) }}</div>
        </template>
        <template #default="{ row }">
          <div v-if="row.cells[d]" :class="['cell', row.cells[d].overloaded ? 'over' : '']"
            :title="`${row.stationType} ${d}：负荷 ${row.cells[d].loadMinutes} / 产能 ${row.cells[d].capacityMinutes} 分钟`">
            <div class="cell-load">{{ row.cells[d].loadMinutes }}</div>
            <div class="cell-cap">/ {{ row.cells[d].capacityMinutes }}</div>
            <div class="cell-pct">{{ percent(row.cells[d].utilization) }}%</div>
          </div>
          <span v-else class="off">休</span>
        </template>
      </el-table-column>
    </el-table>

    <div v-if="view.unassigned?.length" class="unassigned">
      <el-divider content-position="left">
        未定位：{{ view.summary.unassignedCount }} 条 / {{ view.summary.unassignedMinutes }} 分钟
        <span class="dim">（最多显示 20 条，其余见导出）</span>
      </el-divider>
      <el-table :data="view.unassigned" border size="small">
        <el-table-column label="来源" width="90">
          <template #default="{ row }">{{ row.source === 'DEMAND' ? '净需求' : '工单' }}</template>
        </el-table-column>
        <el-table-column label="单号" prop="docNo" min-width="150" show-overflow-tooltip />
        <el-table-column label="物料" prop="materialCode" width="130" />
        <el-table-column label="工序" width="180">
          <template #default="{ row }">
            <span v-if="row.operationSeq">{{ row.operationSeq }} · {{ row.operationName }}</span>
            <span v-else class="dim">—</span>
          </template>
        </el-table-column>
        <el-table-column label="分钟" prop="minutes" width="90" align="right" />
        <el-table-column label="原因" min-width="180">
          <template #default="{ row }">
            <span class="reason">{{ row.reasonText || row.reason }}</span>
          </template>
        </el-table-column>
      </el-table>
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { mrpApi } from '@/api/execution'
import { downloadCsv } from '@/utils/csv'

const loading = ref(false)
const onlyKey = ref(false)
const includeUnscheduled = ref(true)
const range = ref<[string, string] | null>(defaultRange())

const view = reactive<any>({ cells: [], summary: {}, unassigned: [], notes: [] })

function defaultRange(): [string, string] {
  const start = new Date()
  const end = new Date(start.getTime() + 13 * 86400000)
  const fmt = (d: Date) => `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
  return [fmt(start), fmt(end)]
}

/** 行 = 资源组；日期列由 cells 反推（非工作日不产出行，所以不能按 from..to 硬铺） */
const dates = computed<string[]>(() => {
  const set = new Set<string>((view.cells || []).map((c: any) => c.date))
  return Array.from(set).sort()
})

const rows = computed(() => {
  const byType = new Map<string, any>()
  for (const cell of view.cells || []) {
    let row = byType.get(cell.stationType)
    if (!row) {
      row = { stationType: cell.stationType, stationCount: cell.stationCount, cells: {} }
      byType.set(cell.stationType, row)
    }
    row.cells[cell.date] = cell
  }
  return Array.from(byType.values()).sort((a, b) => a.stationType.localeCompare(b.stationType))
})

const avgPercent = computed(() => {
  const cap = Number(view.summary.totalCapacityMinutes || 0)
  if (!cap) return 0
  return Math.round((Number(view.summary.totalLoadMinutes || 0) / cap) * 100)
})

function percent(value: any) {
  if (value === null || value === undefined) return '—'
  return Math.round(Number(value) * 100)
}

const WEEK = ['日', '一', '二', '三', '四', '五', '六']
function week(date: string) {
  return WEEK[new Date(`${date}T00:00:00`).getDay()]
}

async function load() {
  loading.value = true
  try {
    const data = await mrpApi.roughCut({
      from: range.value?.[0] || undefined,
      to: range.value?.[1] || undefined,
      onlyKey: onlyKey.value || undefined,
      includeUnscheduled: includeUnscheduled.value
    })
    Object.assign(view, { cells: [], summary: {}, unassigned: [], notes: [] }, data)
  } catch (e: any) {
    ElMessage.error(e?.message || '计算失败')
  } finally {
    loading.value = false
  }
}

/** 导出「已算出的格子 + 未定位」，不再翻页聚合（一次查询就是全量，62 天上限） */
function exportCsv() {
  const header = ['资源组', '日期', '负荷（分钟）', '产能（分钟）', '利用率', '超载', '工位数']
  const cellRows = (view.cells || []).map((c: any) => [
    c.stationType, c.date, c.loadMinutes, c.capacityMinutes,
    c.utilization === null || c.utilization === undefined ? '' : Number(c.utilization).toFixed(3),
    c.overloaded ? '是' : '否', c.stationCount
  ])
  const unHeader = ['来源', '单号', '物料', '工序序号', '工序', '分钟', '原因']
  const unRows = (view.unassigned || []).map((u: any) => [
    u.source === 'DEMAND' ? '净需求' : '工单', u.docNo || '', u.materialCode || '',
    u.operationSeq || '', u.operationName || '', u.minutes, u.reasonText || u.reason
  ])
  const stamp = new Date().toISOString().slice(0, 10)
  downloadCsv(`粗能力-${view.from || ''}_${view.to || ''}.csv`, header, cellRows)
  if (unRows.length) {
    // 未定位另存一张表，避免两张表拼在一份 CSV 里（Excel 无法直接筛选）
    downloadCsv(`粗能力未定位-${stamp}.csv`, unHeader, unRows)
  }
}

onMounted(load)
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  row-gap: 8px;
}

.hint {
  margin-left: auto;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  border-bottom: 1px dashed var(--el-border-color);
  cursor: help;
}

.tip {
  margin-top: 12px;
}

.stats {
  display: flex;
  gap: 28px;
  margin: 16px 0;
  flex-wrap: wrap;
  align-items: center;
}

.stat-title {
  color: var(--el-text-color-regular);
  font-size: 12px;
  margin-bottom: 6px;
}

.range-text {
  font-size: 15px;
  line-height: 1;
  color: var(--el-color-primary);
  font-weight: 600;
}

.grid :deep(.el-table__cell) {
  padding: 4px 0;
}

.type {
  font-weight: 600;
}

.type-sub {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.head-day {
  font-weight: 600;
}

.head-week {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.cell {
  line-height: 1.35;
  border-radius: 4px;
  padding: 2px 0;
}

.cell-load {
  font-weight: 600;
}

.cell-cap {
  font-size: 11px;
  color: var(--el-text-color-secondary);
}

.cell-pct {
  font-size: 12px;
  color: var(--el-text-color-regular);
}

/* 超载：整格标红，且不使用 min(100%) —— 125% 必须显示成 125% */
.cell.over {
  background: var(--el-color-danger-light-9);
}

.cell.over .cell-load,
.cell.over .cell-pct {
  color: var(--el-color-danger);
}

.off {
  color: var(--el-text-color-placeholder);
  font-size: 12px;
}

.unassigned {
  margin-top: 8px;
}

.dim {
  color: var(--el-text-color-secondary);
  font-weight: 400;
}

.reason {
  color: var(--el-color-warning);
}
</style>
