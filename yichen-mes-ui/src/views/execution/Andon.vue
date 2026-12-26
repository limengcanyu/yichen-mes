<template>
  <el-card>
    <div class="toolbar">
      <el-select v-model="stationId" clearable filterable placeholder="全部工位" style="width: 200px" @change="load">
        <el-option v-for="s in stations" :key="s.id" :label="`${s.code} ${s.name}`" :value="s.id" />
      </el-select>
      <el-button :loading="loading" @click="load">刷新</el-button>
      <el-switch v-model="autoRefresh" active-text="30 秒自动刷新" style="margin-left: 4px" />
      <span class="hint">
        超时按类型阈值现算（升级任务是同一口径的持久化）：缺料 {{ sla('MATERIAL_SHORTAGE') }} /
        设备 {{ sla('DOWNTIME') }} / 质量 {{ sla('QUALITY_ISSUE') }} / 换型 {{ sla('CHANGEOVER') }} 分钟
      </span>
    </div>

    <div class="stats">
      <el-statistic title="未响应" :value="board.unresponded" />
      <el-statistic title="处理中" :value="board.processing" />
      <el-statistic title="已升级" :value="board.escalated"
        :value-style="board.escalated ? { color: 'var(--el-color-danger)' } : undefined" />
      <el-statistic title="实时超时" :value="board.overdue"
        :value-style="board.overdue ? { color: 'var(--el-color-danger)' } : undefined" />
      <el-statistic title="今日已关闭" :value="board.closedToday" />
      <!-- MTTA/MTTR 的展示值带单位（`12.3 分` / `—`），不能用 el-statistic：它的 value 要求 Number，
           传字符串会在控制台打 Invalid prop（M68 收尾时清掉）。 -->
      <div class="stat-text">
        <div class="stat-title">今日平均响应 MTTA</div>
        <div class="stat-value">{{ mtText(board.mttaMinutes) }}</div>
      </div>
      <div class="stat-text">
        <div class="stat-title">今日平均关闭 MTTR</div>
        <div class="stat-value">{{ mtText(board.mttrMinutes) }}</div>
      </div>
    </div>

    <el-table class="main-table" :data="board.open" border size="small" row-key="id" :row-class-name="rowClass" empty-text="车间正常，没有未关闭呼叫">
      <el-table-column label="类型" width="110">
        <template #default="{ row }">
          <el-tag :type="typeTag(row.type)" size="small">{{ row.typeLabel }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="96">
        <template #default="{ row }">
          <el-tag :type="statusTag(row.status)" size="small" effect="plain">{{ statusText(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="已等待" width="120">
        <template #default="{ row }">
          <span :class="{ danger: row.overdue }">{{ waitText(row.waitedMinutes) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="工位" width="130" show-overflow-tooltip>
        <template #default="{ row }">{{ row.stationName || '—' }}</template>
      </el-table-column>
      <el-table-column label="工单 / 工序" min-width="180" show-overflow-tooltip>
        <template #default="{ row }">
          {{ row.workOrderNo || '—' }}<span v-if="row.operationName"> / {{ row.operationName }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="description" label="说明" min-width="200" show-overflow-tooltip />
      <el-table-column label="呼叫时间" width="160">
        <template #default="{ row }">{{ fmt(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column label="响应" width="150">
        <template #default="{ row }">{{ row.respondedAt ? fmt(row.respondedAt) : '未响应' }}</template>
      </el-table-column>
      <el-table-column label="操作" width="150" fixed="right">
        <template #default="{ row }">
          <el-button v-if="row.status !== 'PROCESSING'" link type="primary" @click="process(row)">处理中</el-button>
          <el-button link type="success" @click="openClose(row)">关闭</el-button>
        </template>
      </el-table-column>
    </el-table>

    <div class="groups">
      <div class="group">
        <div class="group-title">今日按类型<span>呼叫数 / 已关闭 / 平均响应</span></div>
        <el-table :data="board.byType" border size="small" empty-text="今日无呼叫">
          <el-table-column label="类型" min-width="110">
            <template #default="{ row }">{{ row.label }}</template>
          </el-table-column>
          <el-table-column prop="calls" label="呼叫" width="70" align="right" />
          <el-table-column prop="closed" label="已关" width="70" align="right" />
          <el-table-column label="平均响应" width="100" align="right">
            <template #default="{ row }">{{ mtText(row.avgRespondMinutes) }}</template>
          </el-table-column>
        </el-table>
      </div>
      <div class="group">
        <div class="group-title">今日按工位<span>只统计有工位的呼叫</span></div>
        <el-table :data="board.byStation" border size="small" empty-text="今日无呼叫">
          <el-table-column prop="label" label="工位" min-width="110" show-overflow-tooltip />
          <el-table-column prop="calls" label="呼叫" width="70" align="right" />
          <el-table-column prop="closed" label="已关" width="70" align="right" />
          <el-table-column label="平均响应" width="100" align="right">
            <template #default="{ row }">{{ mtText(row.avgRespondMinutes) }}</template>
          </el-table-column>
        </el-table>
      </div>
    </div>

    <el-dialog v-model="closeVisible" title="关闭呼叫" width="440px">
      <div class="close-head">{{ closing?.typeLabel }} · {{ closing?.stationName || closing?.workOrderNo || '—' }}</div>
      <el-input v-model="resolution" type="textarea" :rows="3" maxlength="500" show-word-limit
        placeholder="处理结果（必填）：如已补料 / 更换主轴轴承 / 误报" />
      <template #footer>
        <el-button @click="closeVisible = false">取消</el-button>
        <el-button type="primary" :loading="closingBusy" @click="submitClose">确认关闭</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { exceptionApi } from '@/api/execution'
import { stationApi } from '@/api/base'

const board = ref<any>({
  unresponded: 0, processing: 0, escalated: 0, overdue: 0, closedToday: 0,
  mttaMinutes: null, mttrMinutes: null, slaMinutes: {}, open: [], byType: [], byStation: []
})
const stationId = ref<string | undefined>()
const stations = ref<any[]>([])
const loading = ref(false)
const autoRefresh = ref(true)
let timer: number | undefined

const sla = (type: string) => board.value.slaMinutes?.[type] ?? '—'
const mtText = (v: any) => (v === null || v === undefined ? '—' : `${Number(v).toFixed(1)} 分`)
const waitText = (m: number) => (m >= 60 ? `${Math.floor(m / 60)}h ${m % 60}m` : `${m} 分`)
const fmt = (t: string) => (t ? t.replace('T', ' ').slice(0, 16) : '—')

const statusTag = (s: string) => ({ OPEN: 'warning', PROCESSING: 'primary', ESCALATED: 'danger' }[s] || 'info')
const statusText = (s: string) => ({ OPEN: '未响应', PROCESSING: '处理中', ESCALATED: '已升级', CLOSED: '已关闭' }[s] || s)
const typeTag = (t: string) => ({
  MATERIAL_SHORTAGE: 'warning', DOWNTIME: 'danger', QUALITY_ISSUE: 'warning',
  CHANGEOVER: 'primary', OTHER: 'info'
}[t] || 'info')

const rowClass = ({ row }: any) => (row.overdue ? 'overdue-row' : '')

async function load() {
  loading.value = true
  try {
    const data: any = await exceptionApi.andon(stationId.value ? { stationId: stationId.value } : {})
    board.value = data || board.value
  } catch {
    /* 拦截器已提示 */
  } finally {
    loading.value = false
  }
}

async function loadStations() {
  try {
    const page: any = await stationApi.list({ pageNum: 1, pageSize: 200 })
    stations.value = page.records || []
  } catch { /* 拦截器已提示 */ }
}

async function process(row: any) {
  try {
    await exceptionApi.process(row.id)
    ElMessage.success('已标记处理中')
    await load()
  } catch { /* 拦截器已提示 */ }
}

const closing = ref<any>(null)
const closeVisible = ref(false)
const resolution = ref('')
const closingBusy = ref(false)

function openClose(row: any) {
  closing.value = row
  resolution.value = ''
  closeVisible.value = true
}

async function submitClose() {
  if (!resolution.value.trim()) {
    ElMessage.warning('请填写处理结果')
    return
  }
  closingBusy.value = true
  try {
    await exceptionApi.close(closing.value.id, resolution.value.trim())
    ElMessage.success('已关闭')
    closeVisible.value = false
    await load()
  } catch {
    /* 拦截器已提示 */
  } finally {
    closingBusy.value = false
  }
}

function startTimer() {
  stopTimer()
  if (autoRefresh.value) timer = window.setInterval(load, 30000)
}
function stopTimer() {
  if (timer) window.clearInterval(timer)
  timer = undefined
}

onMounted(() => {
  loadStations()
  load()
  startTimer()
})

onBeforeUnmount(stopTimer)
</script>

<style scoped>
.toolbar { display: flex; align-items: center; gap: 10px; margin-bottom: 12px; flex-wrap: wrap; }
.hint { font-size: 12px; color: var(--el-text-color-secondary); }
.stats { display: grid; grid-template-columns: repeat(7, 1fr); gap: 12px; margin-bottom: 14px; }
/* 与 el-statistic 的排版对齐：标题 12px 次级色、数值 20px */
.stat-title { font-size: 12px; color: var(--el-text-color-secondary); margin-bottom: 4px; }
.stat-value { font-size: 20px; line-height: 1.4; }
.groups { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; margin-top: 14px; }
.group-title {
  font-size: 13px; font-weight: 600; margin-bottom: 6px;
  display: flex; justify-content: space-between; align-items: baseline;
}
.group-title span { font-size: 12px; font-weight: 400; color: var(--el-text-color-secondary); }
.danger { color: var(--el-color-danger); font-weight: 600; }
.close-head { margin-bottom: 10px; font-weight: 600; }
:deep(.overdue-row) { background: var(--el-color-danger-light-9); }
@media (max-width: 1400px) {
  .stats { grid-template-columns: repeat(4, 1fr); }
  .groups { grid-template-columns: 1fr; }
}
</style>
