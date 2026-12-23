<template>
  <div v-loading="loading">
    <el-card shadow="never">
      <template #header>
        <div class="card-head">
          <span>设备损失分析（{{ rangeText }}）</span>
          <div class="head-actions">
            <el-date-picker
              v-model="dates"
              type="daterange"
              value-format="YYYY-MM-DD"
              size="small"
              style="width: 240px"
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
            <el-input-number
              v-model="minStopSeconds"
              size="small"
              :min="0"
              :max="3600"
              :step="10"
              controls-position="right"
              style="width: 130px"
              @change="load"
            />
            <span class="unit">秒内算微停</span>
            <el-button size="small" @click="load">刷新</el-button>
          </div>
        </div>
      </template>

      <el-alert
        v-if="loss && loss.unclassified.minutes > 0"
        type="warning"
        :closable="false"
        class="loose-alert"
      >
        <div class="alert-row">
          <span>
            有 {{ loss.unclassified.minutes }} 分钟的停机没有原因（占停机损失
            {{ pct(loss.unclassified.ratio) }}），未分类不会被算成设备故障，请补录后重看
          </span>
          <el-button size="small" type="warning" plain @click="openUnclassified">去补原因</el-button>
        </div>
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

      <el-row :gutter="16">
        <el-col :span="11">
          <div class="section-title">时间瀑布（分钟）· 班次口径，非班次时间不进任何比率分母</div>
          <el-table :data="loss?.waterfall || []" size="small" border :row-class-name="waterfallRowClass">
            <el-table-column label="项目" min-width="170">
              <template #default="{ row }">
                <span :style="{ paddingLeft: row.level * 14 + 'px' }">{{ row.label }}</span>
              </template>
            </el-table-column>
            <el-table-column label="分钟" width="100" align="right">
              <template #default="{ row }">{{ row.minutes }}</template>
            </el-table-column>
          </el-table>
        </el-col>
        <el-col :span="13">
          <div class="section-title">停机原因帕累托</div>
          <el-table :data="loss?.pareto || []" size="small" border empty-text="窗口内没有停机损失">
            <el-table-column prop="reasonName" label="原因" min-width="140" show-overflow-tooltip />
            <el-table-column prop="lossCategoryLabel" label="分类" min-width="100" />
            <el-table-column label="分钟" width="80" align="right">
              <template #default="{ row }">{{ row.minutes }}</template>
            </el-table-column>
            <el-table-column prop="count" label="次数" width="70" align="right" />
            <el-table-column label="占比" width="80" align="right">
              <template #default="{ row }">{{ pct(row.ratio) }}</template>
            </el-table-column>
            <el-table-column label="累计" width="150">
              <template #default="{ row }">
                <el-progress
                  :percentage="Math.min(100, Math.round(row.cumulativeRatio * 100))"
                  :stroke-width="8"
                  :show-text="false"
                />
                <span class="cum">{{ pct(row.cumulativeRatio) }}</span>
              </template>
            </el-table-column>
          </el-table>
        </el-col>
      </el-row>

      <div class="note">{{ loss?.note }}</div>
    </el-card>

    <el-drawer v-model="drawerVisible" title="未分类停机（补原因）" size="60%">
      <el-table :data="spanRows" size="small" border empty-text="窗口内没有未分类停机">
        <el-table-column prop="equipmentCode" label="设备" min-width="120" />
        <el-table-column prop="equipmentName" label="设备名称" min-width="140" show-overflow-tooltip />
        <el-table-column label="开始" min-width="150">
          <template #default="{ row }">{{ fmt(row.startTime) }}</template>
        </el-table-column>
        <el-table-column label="结束" min-width="150">
          <template #default="{ row }">{{ row.endTime ? fmt(row.endTime) : '仍在停机' }}</template>
        </el-table-column>
        <el-table-column prop="minutes" label="时长(分)" width="90" align="right" />
        <el-table-column label="补原因" min-width="250">
          <template #default="{ row }">
            <div class="assign">
              <el-select v-model="pick[row.id]" size="small" placeholder="选择原因" style="flex: 1">
                <el-option
                  v-for="r in reasons"
                  :key="r.code"
                  :label="`${r.name}（${r.lossCategoryLabel}）`"
                  :value="r.code"
                />
              </el-select>
              <el-button size="small" type="primary" :disabled="!pick[row.id]" @click="assign(row)">
                确定
              </el-button>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { reportApi } from '@/api/report'
import { collectorApi } from '@/api/collector'
import { equipmentApi } from '@/api/base'

const loading = ref(false)
const loss = ref<any>(null)
const equipments = ref<any[]>([])
const reasons = ref<any[]>([])
/** 默认留空：el-date-picker 挂载会回写 null，初值放在 load() 里算，避免首次请求丢区间 */
const dates = ref<[string, string] | null>(null)
const equipmentId = ref<number | string | null>(null)
const minStopSeconds = ref(60)

const drawerVisible = ref(false)
const spanRows = ref<any[]>([])
const pick = ref<Record<string, string>>({})

const rangeText = computed(() => {
  const [from, to] = resolveRange()
  return `${from} ~ ${to}`
})

const metricCards = computed(() => {
  const s = loss.value?.summary
  if (!s) return []
  return [
    { label: 'OEE', value: ratio(s.oee), hint: '可用×性能×质量' },
    { label: '可用性', value: ratio(s.availability), hint: '运行 / (日历 − 计划停机)' },
    { label: '性能', value: ratio(s.performance), hint: `原始 ${ratio(s.performanceRaw)}` },
    { label: '质量', value: ratio(s.quality), hint: '合格/(合格+报废)' },
    { label: '日历 / 可用', value: `${s.calendarMinutes} / ${s.availableMinutes}`, hint: `窗口 ${s.windowMinutes}，非班次 ${s.offShiftMinutes}` },
    { label: '停机损失', value: `${s.downLossMinutes} 分`, hint: `全部停机 ${s.downMinutes} 分` }
  ]
})

function resolveRange(): [string, string] {
  if (dates.value && dates.value[0] && dates.value[1]) return dates.value
  const to = new Date()
  const from = new Date()
  from.setDate(from.getDate() - 6)
  return [fmtDate(from), fmtDate(to)]
}

function fmtDate(d: Date) {
  const m = `${d.getMonth() + 1}`.padStart(2, '0')
  const day = `${d.getDate()}`.padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
}

const ratio = (v?: number | null) => (v == null ? '—' : `${Math.round(v * 1000) / 10}%`)
const pct = (v?: number | null) => (v == null ? '—' : `${Math.round(v * 1000) / 10}%`)
const fmt = (v?: string) => (v ? v.replace('T', ' ').slice(0, 16) : '—')

const LOSS_KEYS = ['PLANNED', 'DOWN', 'DOWN_EQUIPMENT', 'DOWN_EXTERNAL', 'DOWN_UNCLASSIFIED',
  'DOWN_MICRO', 'IDLE', 'MISSING', 'SPEED', 'QUALITY']

function waterfallRowClass({ row }: any) {
  if (['CALENDAR', 'AVAILABLE', 'RUN', 'NET_RUN', 'GOOD'].includes(row.key)) return 'row-total'
  if (LOSS_KEYS.includes(row.key)) return 'row-loss'
  return ''
}

async function load() {
  const [from, to] = resolveRange()
  loading.value = true
  try {
    loss.value = await reportApi.equipmentLoss({
      from,
      to,
      equipmentId: equipmentId.value || undefined,
      minStopSeconds: minStopSeconds.value
    })
  } catch {
    /* 拦截器已提示 */
  } finally {
    loading.value = false
  }
}

async function openUnclassified() {
  const [from, to] = resolveRange()
  try {
    spanRows.value = (await collectorApi.unclassifiedSpans({ from: `${from}T00:00:00`, to: `${to}T23:59:59`, limit: 100 })) as any
    pick.value = {}
    drawerVisible.value = true
  } catch {
    /* 拦截器已提示 */
  }
}

async function assign(row: any) {
  await collectorApi.assignSpanReason(row.id, pick.value[row.id])
  ElMessage.success('已补录原因')
  spanRows.value = spanRows.value.filter((r) => r.id !== row.id)
  if (spanRows.value.length === 0) drawerVisible.value = false
  await load()
}

onMounted(async () => {
  await load()
  try {
    const data = (await equipmentApi.list({ pageNum: 1, pageSize: 500 })) as any
    equipments.value = data.records || []
    reasons.value = (await collectorApi.stopReasons(false)) as any
  } catch {
    /* 下拉拿不到不影响主报表 */
  }
})
</script>

<style scoped>
.card-head { display: flex; align-items: center; justify-content: space-between; }
.head-actions { display: flex; align-items: center; gap: 8px; }
.unit { color: var(--el-text-color-secondary); font-size: 12px; }
.loose-alert { margin-bottom: 12px; }
.alert-row { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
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
.section-title { font-weight: 600; margin: 8px 0; }
.cum { font-size: 12px; color: var(--el-text-color-secondary); }
.note {
  margin-top: 12px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.6;
}
.assign { display: flex; gap: 6px; align-items: center; }
:deep(.row-loss) { color: var(--el-color-danger); }
:deep(.row-total) { font-weight: 600; }
</style>
