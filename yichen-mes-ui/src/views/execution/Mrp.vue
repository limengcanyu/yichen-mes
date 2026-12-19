<template>
  <el-card>
    <div class="toolbar">
      <el-date-picker v-model="range" type="daterange" unlink-panels value-format="YYYY-MM-DD"
        start-placeholder="交期起" end-placeholder="交期止" style="width: 260px" @change="load" />
      <el-button type="primary" style="margin-left: 12px" :loading="loading" @click="load">计算毛需求</el-button>
      <el-button style="margin-left: 8px" :disabled="!allLines.length" @click="exportCsv">导出 CSV</el-button>
    </div>

    <el-alert v-if="result.erpMissing" type="error" :closable="false" show-icon class="tip"
      title="ERP 未配置或暂时不可用，销售需求未知">
      <div class="tip-line">{{ result.message }}。这不是「没有需求」，请先确认开放平台连通性与 sales:read 权限。</div>
    </el-alert>

    <el-alert type="warning" :closable="false" show-icon class="tip" title="这里出的是毛需求：不减库存、不减在途、不减在制">
      <div class="tip-line">
        毛需求 = 待交销售订单行按 BOM 逐层展开的需求量（含各层损耗）。抵减供给后的净需求在 M24-B 提供，
        当前请勿直接照此下单，否则仓里已有的货会被重复采购。
      </div>
    </el-alert>

    <div class="stats">
      <div class="stat">
        <div class="stat-title">交期区间</div>
        <div class="range-text">{{ result.from || '—' }} ~ {{ result.to || '—' }}</div>
      </div>
      <el-statistic title="涉及订单" :value="result.orderCount" />
      <el-statistic title="需求行" :value="result.demandLineCount" />
      <el-statistic title="自制件" :value="result.makeCount" />
      <el-statistic title="采购件" :value="result.buyCount" />
    </div>

    <el-alert v-if="result.notes.length || result.skipped.length" type="warning" :closable="false"
      show-icon class="tip" :title="`${result.skipped.length} 个物料未计入需求`">
      <div v-for="(s, i) in result.skipped" :key="`s${i}`" class="tip-line">
        {{ s.materialCode }}：{{ s.message }}
      </div>
      <div v-for="(n, i) in result.notes" :key="`n${i}`" class="tip-line">{{ n }}</div>
    </el-alert>

    <el-divider content-position="left">自制件毛需求（需要开工）</el-divider>
    <el-table :data="result.makeLines" v-loading="loading" border size="small" empty-text="没有自制件需求">
      <el-table-column prop="materialCode" label="物料编码" min-width="130" />
      <el-table-column prop="materialName" label="物料名称" min-width="150" show-overflow-tooltip />
      <el-table-column prop="unit" label="单位" width="70" />
      <el-table-column label="毛需求" width="120" align="right">
        <template #default="{ row }"><span class="qty">{{ fmt(row.demandQty) }}</span></template>
      </el-table-column>
      <el-table-column label="层级" width="70" align="center">
        <template #default="{ row }">{{ row.minLevel }}</template>
      </el-table-column>
      <el-table-column label="需求日" width="120">
        <template #default="{ row }">{{ row.earliestDate || '—' }}</template>
      </el-table-column>
      <el-table-column label="来源订单" min-width="200" show-overflow-tooltip>
        <template #default="{ row }">{{ (row.orderNos || []).join('、') || '—' }}</template>
      </el-table-column>
      <el-table-column label="展开路径" min-width="240" show-overflow-tooltip>
        <template #default="{ row }">{{ (row.paths || []).join('；') || '—' }}</template>
      </el-table-column>
    </el-table>

    <el-divider content-position="left">采购件毛需求（需要买料）</el-divider>
    <el-table :data="result.buyLines" v-loading="loading" border size="small" empty-text="没有采购件需求">
      <el-table-column prop="materialCode" label="物料编码" min-width="130" />
      <el-table-column prop="materialName" label="物料名称" min-width="150" show-overflow-tooltip />
      <el-table-column prop="unit" label="单位" width="70" />
      <el-table-column label="毛需求" width="120" align="right">
        <template #default="{ row }"><span class="qty">{{ fmt(row.demandQty) }}</span></template>
      </el-table-column>
      <el-table-column label="层级" width="70" align="center">
        <template #default="{ row }">{{ row.minLevel }}</template>
      </el-table-column>
      <el-table-column label="需求日" width="120">
        <template #default="{ row }">{{ row.earliestDate || '—' }}</template>
      </el-table-column>
      <el-table-column label="来源订单" min-width="200" show-overflow-tooltip>
        <template #default="{ row }">{{ (row.orderNos || []).join('、') || '—' }}</template>
      </el-table-column>
      <el-table-column label="展开路径" min-width="240" show-overflow-tooltip>
        <template #default="{ row }">{{ (row.paths || []).join('；') || '—' }}</template>
      </el-table-column>
    </el-table>

    <div class="hint">
      口径：需求源 = ERP 已审核销售订单里未交完的行（按交期窗口筛选）；同物料多行合并、交期取最早。
      展开一律走制造 BOM 多级展开（损耗逐层累乘），「有生效 BOM = 自制，无 = 采购」；
      无 BOM 的顶层物料按采购处理，并在上方提示里点名。
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { mrpApi } from '@/api/execution'
import { downloadCsv } from '@/utils/csv'

const range = ref<[string, string] | null>(null)
const loading = ref(false)

const result = reactive({
  from: '',
  to: '',
  erpMissing: false,
  message: '',
  orderCount: 0,
  demandLineCount: 0,
  materialCount: 0,
  makeCount: 0,
  buyCount: 0,
  makeLines: [] as any[],
  buyLines: [] as any[],
  skipped: [] as any[],
  notes: [] as string[]
})

const fmt = (value: number | string | null) => {
  if (value === null || value === undefined) return '—'
  const num = Number(value)
  if (!Number.isFinite(num)) return String(value)
  return String(Number(num.toFixed(4)))
}

const allLines = computed(() =>
  [...result.makeLines.map((r) => ({ ...r, kind: '自制' })),
   ...result.buyLines.map((r) => ({ ...r, kind: '采购' }))])

async function load() {
  loading.value = true
  try {
    const data = await mrpApi.salesDemand({
      from: range.value?.[0] || undefined,
      to: range.value?.[1] || undefined
    })
    Object.assign(result, data)
  } catch (e: any) {
    ElMessage.error(e?.message || '计算失败')
  } finally {
    loading.value = false
  }
}

function exportCsv() {
  const header = ['类型', '物料编码', '物料名称', '单位', '毛需求', '层级', '需求日', '来源订单', '展开路径']
  const rows = allLines.value.map((row) => [
    row.kind, row.materialCode, row.materialName, row.unit, row.demandQty, row.minLevel,
    row.earliestDate || '', (row.orderNos || []).join('、'), (row.paths || []).join('；')
  ])
  const stamp = new Date().toISOString().slice(0, 10)
  downloadCsv(`MRP毛需求-${stamp}.csv`, header, rows)
}

onMounted(() => {
  load()
})
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
}

.tip {
  margin-top: 12px;
}

.tip-line {
  line-height: 1.7;
}

.stats {
  display: flex;
  gap: 32px;
  margin: 16px 0;
  flex-wrap: wrap;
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

.qty {
  font-weight: 600;
}

.hint {
  margin-top: 16px;
  padding: 12px;
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.7;
}
</style>
