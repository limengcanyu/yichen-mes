<template>
  <div>
    <el-card shadow="never">
      <div class="head">
        <div class="cards">
          <div class="metric">
            <div class="label">缺口行数</div>
            <div class="v">{{ summary.gapLines }}</div>
          </div>
          <div class="metric">
            <div class="label">涉及单据</div>
            <div class="v">{{ summary.gapDocs }}</div>
          </div>
          <div class="metric">
            <div class="label">缺口数量</div>
            <div class="v">{{ summary.gapQty }}</div>
          </div>
        </div>
        <el-button type="primary" :loading="backfilling" @click="backfillAll">一键补齐</el-button>
      </div>
      <div class="tip">
        缺口 = 已发料但 <b>已发成本仍为 0</b> 的领料行（M21-B 的成本回写是尽力而为，失败只留日志）。
        「事件状态」决定怎么处理：<el-tag size="small" type="success">已投递</el-tag> 直接补齐；
        <el-tag size="small" type="warning">待投递</el-tag> 先去「事件投递」页重投；
        <el-tag size="small" type="danger">死信</el-tag> 先查原因；
        <el-tag size="small" type="info">无事件</el-tag> 多半是历史单，补齐会落到「查不到成本」。
      </div>

      <div class="toolbar">
        <el-input v-model="query.docNo" placeholder="领料单号" clearable style="width: 180px"
          @keyup.enter="load(1)" @clear="load(1)" />
        <el-input v-model="query.workOrderDocNo" placeholder="工单号" clearable style="width: 180px"
          @keyup.enter="load(1)" @clear="load(1)" />
        <el-input v-model="query.materialCode" placeholder="物料编码" clearable style="width: 160px"
          @keyup.enter="load(1)" @clear="load(1)" />
        <el-button @click="load(1)">查询</el-button>
        <el-button @click="reset">重置</el-button>
      </div>

      <el-alert v-if="lastResult" :type="lastResult.gapLinesAfter > 0 ? 'warning' : 'success'"
        :closable="true" show-icon style="margin-bottom: 12px" @close="lastResult = null">
        <template #title>
          补齐完成：请求 {{ lastResult.requestedDocs }} 张单，处理 {{ lastResult.pricedLines }} 行，
          跳过 {{ lastResult.skippedLines }} 行，剩余缺口 <b>{{ lastResult.gapLinesAfter }}</b> 行
        </template>
        <div v-if="lastResult.truncated" class="alert-line">
          缺口单号超过 50 张，本次只补了前 50 张，请缩小筛选范围后继续。
        </div>
        <div v-if="lastResult.fallbackLines > 0" class="alert-line">
          其中 {{ lastResult.fallbackLines }} 行是<b>批次对不上</b>（MES 有批次、ERP 记 DEFAULT），
          按物料级单价 × 本行数量估算补的，建议到 ERP 核对这几行的出库成本。
        </div>
        <div v-if="lastResult.missingDocs && lastResult.missingDocs.length" class="alert-line">
          ERP 查不到成本的单号（{{ lastResult.missingDocs.length }} 张）：{{ missingPreview }}
        </div>
      </el-alert>

      <el-table :data="records" v-loading="loading" border>
        <el-table-column prop="issueDocNo" label="领料单号" min-width="170" />
        <el-table-column prop="lineNo" label="行号" width="70" />
        <el-table-column prop="workOrderDocNo" label="工单号" min-width="170" />
        <el-table-column prop="materialCode" label="物料编码" min-width="150" show-overflow-tooltip />
        <el-table-column label="发料数量" width="110" align="right">
          <template #default="{ row }">{{ num(row.issueQty) }}</template>
        </el-table-column>
        <el-table-column label="已退" width="90" align="right">
          <template #default="{ row }">{{ num(row.returnedQty) }}</template>
        </el-table-column>
        <el-table-column label="已发成本" width="110" align="right">
          <template #default="{ row }">
            <span class="gap-amount">{{ num(row.issuedCostAmount) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="发料时间" min-width="160">
          <template #default="{ row }">{{ fmtTime(row.issueTime) }}</template>
        </el-table-column>
        <el-table-column label="事件状态" width="110">
          <template #default="{ row }">
            <el-tag :type="stateType(row.eventState)" size="small">{{ stateLabel(row.eventState) }}</el-tag>
          </template>
        </el-table-column>
      </el-table>

      <el-pagination class="pager" layout="total, sizes, prev, pager, next" :total="total"
        :page-sizes="[20, 50, 100]" :page-size="query.pageSize" :current-page="query.pageNum"
        @current-change="load" @size-change="onSizeChange" />

      <el-empty v-if="!loading && !records.length" description="没有成本缺口" />
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { costGapApi } from '@/api/issue'

const loading = ref(false)
const backfilling = ref(false)
const records = ref<any[]>([])
const total = ref(0)
const summary = reactive({ gapLines: 0, gapDocs: 0, gapQty: 0 })
const lastResult = ref<any>(null)

const query = reactive({
  pageNum: 1,
  pageSize: 20,
  docNo: '',
  workOrderDocNo: '',
  materialCode: ''
})

const missingPreview = computed(() => {
  const list = lastResult.value?.missingDocs || []
  if (list.length <= 5) return list.join('、')
  return list.slice(0, 5).join('、') + ` 等 ${list.length} 张`
})

const num = (v: any) => (v === null || v === undefined ? '0' : String(v))
const fmtTime = (v?: string) => (v ? String(v).replace('T', ' ').slice(0, 19) : '-')

const STATE_LABEL: Record<string, string> = {
  SENT: '已投递',
  PENDING: '待投递',
  DEAD: '死信',
  NONE: '无事件'
}
const STATE_TYPE: Record<string, string> = {
  SENT: 'success',
  PENDING: 'warning',
  DEAD: 'danger',
  NONE: 'info'
}
const stateLabel = (s?: string) => STATE_LABEL[s || ''] || s || '-'
const stateType = (s?: string) => (STATE_TYPE[s || ''] || 'info') as any

async function load(page = query.pageNum) {
  query.pageNum = page
  loading.value = true
  try {
    const data: any = await costGapApi.list({
      pageNum: query.pageNum,
      pageSize: query.pageSize,
      docNo: query.docNo || undefined,
      workOrderDocNo: query.workOrderDocNo || undefined,
      materialCode: query.materialCode || undefined
    })
    records.value = data?.records || []
    total.value = data?.total || 0
    summary.gapLines = data?.summary?.gapLines || 0
    summary.gapDocs = data?.summary?.gapDocs || 0
    summary.gapQty = data?.summary?.gapQty || 0
  } finally {
    loading.value = false
  }
}

function onSizeChange(size: number) {
  query.pageSize = size
  load(1)
}

function reset() {
  query.docNo = ''
  query.workOrderDocNo = ''
  query.materialCode = ''
  load(1)
}

async function backfillAll() {
  if (!summary.gapLines) {
    ElMessage.info('当前没有成本缺口')
    return
  }
  backfilling.value = true
  try {
    const data: any = await costGapApi.backfill()
    lastResult.value = data
    if (data?.gapLinesAfter === 0) {
      ElMessage.success('缺口已清零')
    } else {
      ElMessage.warning(`仍有 ${data?.gapLinesAfter} 行缺口，请看上方提示`)
    }
    await load(1)
  } finally {
    backfilling.value = false
  }
}

onMounted(() => load(1))
</script>

<style scoped>
.head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 12px;
}
.cards {
  display: flex;
  gap: 32px;
}
.metric .label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.metric .v {
  font-size: 24px;
  font-weight: 600;
  margin-top: 4px;
}
.tip {
  font-size: 12px;
  line-height: 22px;
  color: var(--el-text-color-secondary);
  background: var(--el-fill-color-lighter);
  border-radius: var(--el-border-radius-base);
  padding: 8px 12px;
  margin-bottom: 12px;
}
.toolbar {
  display: flex;
  gap: 8px;
  margin-bottom: 12px;
}
.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
.gap-amount {
  color: var(--el-color-danger);
  font-weight: 600;
}
.alert-line {
  margin-top: 4px;
  font-size: 12px;
}
</style>
