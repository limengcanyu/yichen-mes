<template>
  <el-card>
    <div class="toolbar">
      <el-select v-model="statuses" multiple collapse-tags placeholder="工单状态" style="width: 260px"
        @change="load">
        <el-option v-for="s in statusOptions" :key="s.value" :label="s.label" :value="s.value" />
      </el-select>
      <el-date-picker v-model="range" type="daterange" unlink-panels value-format="YYYY-MM-DD"
        start-placeholder="计划开工起" end-placeholder="计划开工止" style="width: 260px; margin-left: 12px"
        @change="load" />
      <el-checkbox v-model="onlyShortage" style="margin-left: 12px" @change="load">只看缺料</el-checkbox>
      <el-button type="primary" style="margin-left: 12px" :loading="loading" @click="load">查询</el-button>
      <el-button style="margin-left: 8px" :disabled="!result.lines.length" @click="exportCsv">导出 CSV</el-button>
    </div>

    <div class="stats">
      <el-statistic title="涉及工单" :value="result.orderCount" />
      <el-statistic title="物料行数" :value="result.lineCount" />
      <el-statistic title="缺料行数" :value="result.shortageCount" />
      <el-statistic title="建议采购金额" :value="Number(result.amountTotal || 0)" :precision="2" />
    </div>

    <el-alert v-if="result.skipped.length" type="warning" :closable="false" show-icon class="skip-alert"
      :title="`${result.skipped.length} 张工单未计入需求`">
      <div v-for="(s, i) in result.skipped" :key="i" class="skip-line">
        {{ s.orderDocNo || s.materialCode }}：{{ s.message }}
      </div>
    </el-alert>

    <el-table :data="result.lines" v-loading="loading" border size="small" empty-text="没有净需求行">
      <el-table-column prop="materialCode" label="物料编码" min-width="130" />
      <el-table-column prop="materialName" label="物料名称" min-width="150" show-overflow-tooltip />
      <el-table-column prop="unit" label="单位" width="70" />
      <el-table-column label="需求" width="110" align="right">
        <template #default="{ row }">{{ fmt(row.demandQty) }}</template>
      </el-table-column>
      <el-table-column label="已发料" width="110" align="right">
        <template #default="{ row }">{{ fmt(row.issuedQty) }}</template>
      </el-table-column>
      <el-table-column label="ERP 结存" width="120" align="right">
        <template #default="{ row }">
          <span v-if="row.onHandQty != null">{{ fmt(row.onHandQty) }}</span>
          <el-tag v-else type="info" size="small">库存未知</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="未出库需求" width="120" align="right">
        <template #default="{ row }">{{ fmt(row.openDemandQty) }}</template>
      </el-table-column>
      <el-table-column label="净需求（要买）" width="140" align="right">
        <template #default="{ row }">
          <span v-if="row.netQty != null" :class="{ 'short-qty': row.netQty > 0 }">{{ fmt(row.netQty) }}</span>
          <span v-else class="unknown-tip">—</span>
        </template>
      </el-table-column>
      <el-table-column label="采购价" width="110" align="right">
        <template #default="{ row }">{{ row.purchasePrice == null ? '—' : fmt(row.purchasePrice) }}</template>
      </el-table-column>
      <el-table-column label="建议金额" width="120" align="right">
        <template #default="{ row }">{{ row.amount == null ? '—' : money(row.amount) }}</template>
      </el-table-column>
      <el-table-column prop="orderCount" label="涉及工单" width="90" align="center" />
      <el-table-column label="结论" width="100">
        <template #default="{ row }">
          <el-tag v-if="row.unknown" type="info" size="small">待确认</el-tag>
          <el-tag v-else-if="row.netQty > 0" type="danger" size="small">缺料</el-tag>
          <el-tag v-else type="success" size="small">充足</el-tag>
        </template>
      </el-table-column>
    </el-table>

    <div class="hint">
      口径：需求 = 未完工工单按各自的 BOM 多级展开（只算采购件）；净需求 = 未出库需求 − ERP 领料仓结存。
      不含采购在途，也不做批量取整。
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { requirementApi } from '@/api/execution'
import { downloadCsv } from '@/utils/csv'

const statusOptions = [
  { value: 'CREATED', label: '已创建' },
  { value: 'SCHEDULED', label: '已排产' },
  { value: 'RELEASED', label: '已下达' },
  { value: 'IN_PROGRESS', label: '生产中' },
  { value: 'ON_HOLD', label: '已挂起' }
]

const statuses = ref<string[]>(statusOptions.map((s) => s.value))
const range = ref<[string, string] | null>(null)
const onlyShortage = ref(false)
const loading = ref(false)

const result = reactive({
  orderCount: 0,
  lineCount: 0,
  shortageCount: 0,
  unknownCount: 0,
  amountTotal: 0,
  lines: [] as any[],
  skipped: [] as any[]
})

const fmt = (value: number | string | null) => {
  if (value === null || value === undefined) return '—'
  const num = Number(value)
  if (!Number.isFinite(num)) return String(value)
  return String(Number(num.toFixed(4)))
}

const money = (value: number | string) =>
  Number(value).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })

async function load() {
  loading.value = true
  try {
    const data = await requirementApi.plan({
      statuses: statuses.value.length ? statuses.value.join(',') : undefined,
      from: range.value?.[0] || undefined,
      to: range.value?.[1] || undefined,
      onlyShortage: onlyShortage.value
    })
    Object.assign(result, data)
  } catch (e: any) {
    ElMessage.error(e?.message || '查询失败')
  } finally {
    loading.value = false
  }
}

function exportCsv() {
  const header = ['物料编码', '物料名称', '单位', '需求', '已发料', 'ERP结存', '未出库需求', '净需求',
    '采购价', '建议金额', '涉及工单数', '结论']
  const rows = result.lines.map((row) => [
    row.materialCode,
    row.materialName,
    row.unit,
    row.demandQty,
    row.issuedQty,
    row.onHandQty === null ? '' : row.onHandQty,
    row.openDemandQty,
    row.netQty === null ? '' : row.netQty,
    row.purchasePrice,
    row.amount,
    row.orderCount,
    row.unknown ? '库存未知' : row.netQty > 0 ? '缺料' : '充足'
  ])
  const stamp = new Date().toISOString().slice(0, 10)
  downloadCsv(`净需求清单-${stamp}.csv`, header, rows)
}

onMounted(load)
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 0;
  margin-bottom: 12px;
}

.stats {
  display: flex;
  gap: 48px;
  margin-bottom: 12px;
}

.skip-alert {
  margin-bottom: 12px;
}

.skip-line {
  font-size: 12px;
  line-height: 20px;
}

.short-qty {
  color: #f56c6c;
  font-weight: 600;
}

.unknown-tip {
  color: #909399;
}

.hint {
  margin-top: 10px;
  color: #909399;
  font-size: 12px;
}
</style>
