<template>
  <div v-loading="loading">
    <el-card shadow="never">
      <template #header>
        <div class="card-head">
          <span>MES ↔ ERP 出入库对账（{{ rangeText }}）</span>
          <div class="head-actions">
            <el-date-picker
              v-model="dates"
              type="daterange"
              value-format="YYYY-MM-DD"
              size="small"
              :shortcuts="shortcuts"
              style="width: 250px"
              @change="load()"
            />
            <el-select v-model="docType" size="small" style="width: 130px" @change="load()">
              <el-option label="全部单据" value="" />
              <el-option label="领料出库" value="ISSUE" />
              <el-option label="退料入库" value="RETURN" />
              <el-option label="完工入库" value="COMPLETE" />
            </el-select>
            <el-switch
              v-model="diffOnly"
              size="small"
              active-text="只看差异"
              style="margin-right: 6px"
              @change="load()"
            />
            <el-button size="small" @click="load()">刷新</el-button>
          </div>
        </div>
      </template>

      <el-alert v-if="!result.erpReachable" type="warning" :closable="false" class="tip">
        ERP 暂不可达：事件层结论（缺事件 / 事件未送达）仍然有效，流水与凭证两层本轮没有核对。
        这不是账错，先确认 ERP 服务与开放接口凭据，再刷新一次。
      </el-alert>

      <el-alert v-if="result.legacyEvents > 0" type="info" :closable="false" class="tip">
        区间内有 {{ result.legacyEvents }} 条历史事件没带单号（M106 之前写的），只能靠 payload 检索，
        不参与本次对账；要纳入对账需按单号补 doc_no。
      </el-alert>

      <div class="metrics">
        <div v-for="m in metrics" :key="m.label" class="metric">
          <div class="metric-label">{{ m.label }}</div>
          <div class="metric-value" :class="m.cls">{{ m.value }}</div>
          <div class="metric-hint">{{ m.hint }}</div>
        </div>
      </div>

      <div v-if="codeTags.length" class="codes">
        <span class="codes-label">差异分布：</span>
        <el-tag
          v-for="t in codeTags"
          :key="t.code"
          :type="t.type"
          size="small"
          effect="light"
          class="code-tag"
        >
          {{ t.label }} {{ t.count }}
        </el-tag>
      </div>

      <el-table :data="result.rows" size="small" border :row-class-name="rowClass">
        <el-table-column prop="docNo" label="单号" width="150" show-overflow-tooltip />
        <el-table-column label="类型" width="86">
          <template #default="{ row }">{{ typeLabel(row.docType) }}</template>
        </el-table-column>
        <el-table-column prop="docDate" label="业务日期" width="100" />
        <el-table-column prop="workOrderDocNo" label="工单号" width="130" show-overflow-tooltip />
        <el-table-column label="MES 数量" width="92" align="right">
          <template #default="{ row }">{{ qty(row.mesQty) }}</template>
        </el-table-column>
        <el-table-column label="ERP 净量" width="92" align="right">
          <template #default="{ row }">{{ row.erpQty === null ? '—' : qty(row.erpQty) }}</template>
        </el-table-column>
        <el-table-column label="MES 金额" width="100" align="right">
          <template #default="{ row }">{{ money(row.mesAmount) }}</template>
        </el-table-column>
        <el-table-column label="ERP 金额" width="100" align="right">
          <template #default="{ row }">{{ row.erpAmount === null ? '—' : money(row.erpAmount) }}</template>
        </el-table-column>
        <el-table-column label="凭证号" width="140" show-overflow-tooltip>
          <template #default="{ row }">{{ voucherText(row) }}</template>
        </el-table-column>
        <el-table-column prop="eventStatus" label="事件" width="86" />
        <el-table-column label="结论" width="118">
          <template #default="{ row }">
            <el-tag :type="codeType(row.diffCode)" size="small" effect="light">
              {{ codeLabel(row.diffCode) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="diffNote" label="说明" min-width="240" show-overflow-tooltip />
      </el-table>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { reportApi } from '@/api/report'
import { ElMessage } from 'element-plus'

interface Row {
  docNo: string
  docType: string
  docDate: string
  workOrderDocNo: string
  mesQty: number | null
  mesAmount: number | null
  docStatus: string
  eventStatus: string
  erpQty: number | null
  erpAmount: number | null
  voucherNos: string[]
  erpLines: unknown[]
  diffCode: string
  diffNote: string
}

interface Result {
  from: string
  to: string
  erpReachable: boolean
  scannedDocs: number
  scannedEvents: number
  legacyEvents: number
  summary: {
    issueCount: number
    returnCount: number
    completeCount: number
    okCount: number
    diffCount: number
    byCode: Record<string, number>
  }
  rows: Row[]
}

const EMPTY: Result = {
  from: '',
  to: '',
  erpReachable: true,
  scannedDocs: 0,
  scannedEvents: 0,
  legacyEvents: 0,
  summary: {
    issueCount: 0,
    returnCount: 0,
    completeCount: 0,
    okCount: 0,
    diffCount: 0,
    byCode: {}
  },
  rows: []
}

/** 差异码文案（与后端 ErpReconcileRow 常量一一对应，改一处要同步） */
const CODE_LABELS: Record<string, string> = {
  OK: '一致',
  EVENT_MISSING: '缺事件',
  EVENT_PENDING: '事件未送达',
  ERP_TX_MISSING: 'ERP 无流水',
  QTY_MISMATCH: '数量不符',
  AMOUNT_MISSING: '金额未过账',
  VOUCHER_MISSING: '缺凭证',
  ERP_UNREACHABLE: 'ERP 不可达'
}

const CODE_TYPES: Record<string, 'success' | 'info' | 'warning' | 'danger'> = {
  OK: 'success',
  EVENT_MISSING: 'danger',
  EVENT_PENDING: 'warning',
  ERP_TX_MISSING: 'danger',
  QTY_MISMATCH: 'danger',
  AMOUNT_MISSING: 'warning',
  VOUCHER_MISSING: 'warning',
  ERP_UNREACHABLE: 'info'
}

const TYPE_LABELS: Record<string, string> = {
  ISSUE: '领料出库',
  RETURN: '退料入库',
  COMPLETE: '完工入库'
}

const loading = ref(false)
const dates = ref<[string, string] | null>(null)
const docType = ref('')
const diffOnly = ref(true)
const result = ref<Result>({ ...EMPTY })

const shortcuts = [
  {
    text: '本周',
    value: () => {
      const now = new Date()
      const day = (now.getDay() + 6) % 7
      const start = new Date(now)
      start.setDate(now.getDate() - day)
      return [start, now]
    }
  },
  {
    text: '本月',
    value: () => {
      const now = new Date()
      return [new Date(now.getFullYear(), now.getMonth(), 1), now]
    }
  },
  {
    text: '近 30 天',
    value: () => {
      const now = new Date()
      const start = new Date(now)
      start.setDate(now.getDate() - 29)
      return [start, now]
    }
  }
]

const rangeText = computed(() => (dates.value ? dates.value.join(' ~ ') : '—'))

const metrics = computed(() => {
  const s = result.value.summary
  return [
    { label: '扫描单据', value: String(result.value.scannedDocs), hint: `领料 ${s.issueCount} / 退料 ${s.returnCount} / 完工 ${s.completeCount}`, cls: '' },
    { label: '一致', value: String(s.okCount), hint: '三层全部对上', cls: 'ok' },
    { label: '差异', value: String(s.diffCount), hint: '需人工排查', cls: s.diffCount > 0 ? 'bad' : '' },
    { label: '关联事件', value: String(result.value.scannedEvents), hint: '不含质检判定事件', cls: '' },
    { label: '未带单号事件', value: String(result.value.legacyEvents), hint: '历史数据，不参与对账', cls: '' }
  ]
})

const codeTags = computed(() => {
  const byCode = result.value.summary.byCode || {}
  return Object.keys(byCode).map((code) => ({
    code,
    label: codeLabel(code),
    type: codeType(code),
    count: byCode[code]
  }))
})

function codeLabel(code: string) {
  return CODE_LABELS[code] || code
}

function codeType(code: string) {
  return CODE_TYPES[code] || 'info'
}

function typeLabel(type: string) {
  return TYPE_LABELS[type] || type
}

function qty(value: number | null) {
  if (value === null || value === undefined) return '—'
  return Number(value).toFixed(4).replace(/\.?0+$/, '')
}

function money(value: number | null) {
  if (value === null || value === undefined) return '—'
  return Number(value).toFixed(2)
}

function voucherText(row: Row) {
  if (!row.voucherNos || row.voucherNos.length === 0) return '—'
  return row.voucherNos.join(', ')
}

function rowClass({ row }: { row: Row }) {
  return row.diffCode === 'OK' ? '' : 'diff-row'
}

/** 本月头 → 今天；右端点必须 cap 到今天，后端会拒绝未来日期 */
function defaultRange(): [string, string] {
  const now = new Date()
  const start = new Date(now.getFullYear(), now.getMonth(), 1)
  return [fmt(start), fmt(now)]
}

function fmt(d: Date) {
  const m = `${d.getMonth() + 1}`.padStart(2, '0')
  const day = `${d.getDate()}`.padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
}

/**
 * 显式把区间传进来，不读 dates.value：el-date-picker 挂载时会把 v-model 回写一次，
 * 刚设的初值可能已被清空（AGENTS 坑 68）。
 */
async function load(range?: [string, string]) {
  const target = range || dates.value || defaultRange()
  if (!range) {
    dates.value = target
  }
  loading.value = true
  try {
    const params: { from: string; to: string; docType?: string; diffOnly?: boolean } = {
      from: target[0],
      to: target[1],
      diffOnly: diffOnly.value
    }
    if (docType.value) {
      params.docType = docType.value
    }
    // request 拦截器已解包 body.data，axios 类型层面仍是 AxiosResponse，这里显式断言
    result.value = (await reportApi.erpReconcile(params)) as unknown as Result
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '对账查询失败')
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  const range = defaultRange()
  dates.value = range
  load(range)
})
</script>

<style scoped>
.card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.head-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.tip {
  margin-bottom: 10px;
}

.metrics {
  display: flex;
  gap: 10px;
  margin-bottom: 10px;
}

.metric {
  flex: 1;
  padding: 8px 12px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
}

.metric-label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.metric-value {
  font-size: 20px;
  font-weight: 600;
}

.metric-value.ok {
  color: var(--el-color-success);
}

.metric-value.bad {
  color: var(--el-color-danger);
}

.metric-hint {
  font-size: 11px;
  color: var(--el-text-color-placeholder);
}

.codes {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 10px;
}

.codes-label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.code-tag {
  margin-right: 2px;
}

:deep(.diff-row) {
  background: var(--el-color-warning-light-9);
}
</style>
