<template>
  <div>
    <el-card shadow="never">
      <div class="head">
        <div class="cards">
          <div class="metric">
            <div class="label">领料缺口</div>
            <div class="v danger">{{ summary.issueGapLines }}</div>
          </div>
          <div class="metric">
            <div class="label">退料偏差</div>
            <div class="v warning">{{ summary.returnGapLines }}</div>
          </div>
          <div class="metric">
            <div class="label">在册单据</div>
            <div class="v">{{ summary.gapDocs }}</div>
          </div>
          <div class="metric">
            <div class="label">数量合计</div>
            <div class="v">{{ summary.gapQty }}</div>
          </div>
        </div>
        <div class="actions">
          <el-tooltip :disabled="hasDead" content="当前页没有死信行：ERP 侧没收到出库请求的才需要重推" placement="top">
            <span>
              <el-button :disabled="!hasDead" :loading="repushing" @click="repushDead">重推死信</el-button>
            </span>
          </el-tooltip>
          <el-button type="primary" :loading="backfilling" @click="backfillAll">一键补齐</el-button>
        </div>
      </div>
      <div class="tip">
        本台账两类行（M109 起合并）：
        <b>领料缺口</b> = 已发料但<b>已发成本仍为 0</b>（M21-B 的成本回写是尽力而为，失败只留日志）；
        <b>退料偏差</b> = 退过料、但<b>退料成本 ≠ 原领料单价 × 累计退量</b>（分次退曾只写一半）。
        「事件状态」决定怎么处理：<el-tag size="small" type="success">已投递</el-tag> 直接补齐；
        <el-tag size="small" type="warning">待投递</el-tag> 等调度器自动重试（每 5 秒一轮）；
        <el-tag size="small" type="danger">死信</el-tag> 点「重推死信」重投一次（悬停标签看失败原因）；
        <el-tag size="small" type="info">无事件</el-tag> 多半是历史单，补齐会落到「查不到成本」。
        一键补齐对两类行都会处理：领料行按 ERP 出库成本补，退料行按本地单价覆盖重算。
      </div>

      <el-alert v-if="repushResult" :type="repushResult.eventsReset > 0 ? 'success' : 'info'"
        :closable="true" show-icon style="margin-bottom: 12px" @close="repushResult = null">
        <template #title>
          重推完成：请求 {{ repushResult.requestedDocs }} 张单，重置 <b>{{ repushResult.eventsReset }}</b> 条事件，
          本轮投递成功 {{ repushResult.dispatched }} 条，剩余缺口 <b>{{ repushResult.gapLinesAfter }}</b> 行
        </template>
        <div v-if="repushResult.eventsReset === 0 && repushResult.requestedDocs === 0" class="alert-line">
          台账里没有死信事件，无需重推。
        </div>
        <div v-if="repushResult.truncated" class="alert-line">
          死信单号超过 50 张，本次只重推了前 50 张，请缩小筛选范围后继续。
        </div>
        <div v-if="repushResult.docsWithoutEvent && repushResult.docsWithoutEvent.length" class="alert-line">
          没有出库事件的单号（{{ repushResult.docsWithoutEvent.length }} 张，重推也无从下手，需人工处理）：
          {{ noEventPreview }}
        </div>
        <div v-if="repushResult.eventsReset > 0 && repushResult.dispatched === 0" class="alert-line">
          本轮投递<b>全部失败</b>：事件状态未变成「已投递」，剩余缺口不会自动减少。
          把鼠标移到表格里红色的「死信」标签上可以看到 ERP 的拒绝原因（常见是批次库存不足 / 主数据缺失），
          处理完再点一次重推即可。
        </div>
        <div v-if="repushResult.eventsReset > 0 && repushResult.dispatched > 0" class="alert-line">
          已投递成功的事件状态会变成「已投递」，随后点「一键补齐」把成本补上；
          ERP 按「单号 + 行号」幂等，重推不会重复扣库存。
        </div>
      </el-alert>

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
          补齐完成：请求 {{ lastResult.requestedDocs }} 张单，补齐领料 <b>{{ lastResult.issuePricedLines }}</b> 行，
          纠正退料 <b>{{ lastResult.returnCorrectedLines }}</b> 行，
          跳过 {{ lastResult.skippedLines }} 行，剩余台账 <b>{{ lastResult.gapLinesAfter }}</b> 行
        </template>
        <div v-if="lastResult.truncated" class="alert-line">
          台账单号超过 50 张，本次只补了前 50 张，请缩小筛选范围后继续。
        </div>
        <div v-if="lastResult.fallbackLines > 0" class="alert-line">
          领料行里有 {{ lastResult.fallbackLines }} 行是<b>批次对不上</b>（MES 有批次、ERP 记 DEFAULT），
          按物料级单价 × 本行数量估算补的，建议到 ERP 核对这几行的出库成本。
        </div>
        <div v-if="lastResult.returnCorrectedLines > 0" class="alert-line">
          退料行的成本按「<b>原领料单价 × 累计退量</b>」覆盖重算，不取 ERP 侧的退料回库金额
          （退料库位上会有成本调整流水，取它会算成几倍）。
        </div>
        <div v-if="lastResult.missingDocs && lastResult.missingDocs.length" class="alert-line">
          ERP 查不到成本的单号（{{ lastResult.missingDocs.length }} 张）：{{ missingPreview }}
        </div>
      </el-alert>

      <el-table :data="records" v-loading="loading" border>
        <el-table-column label="类型" width="100">
          <template #default="{ row }">
            <el-tag :type="gapTypeOf(row) === 'RETURN' ? 'warning' : 'danger'" size="small">
              {{ gapTypeOf(row) === 'RETURN' ? '退料偏差' : '领料缺口' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="issueDocNo" label="领料单号" min-width="170" />
        <el-table-column prop="lineNo" label="行号" width="70" />
        <el-table-column prop="workOrderDocNo" label="工单号" min-width="150" show-overflow-tooltip />
        <el-table-column prop="materialCode" label="物料编码" min-width="130" show-overflow-tooltip />
        <el-table-column label="发料数量" width="100" align="right">
          <template #default="{ row }">{{ num(row.issueQty) }}</template>
        </el-table-column>
        <el-table-column label="已退" width="80" align="right">
          <template #default="{ row }">{{ num(row.returnedQty) }}</template>
        </el-table-column>
        <el-table-column label="已发成本" width="110" align="right">
          <template #default="{ row }">
            <span :class="gapTypeOf(row) === 'RETURN' ? '' : 'gap-amount'">{{ num(row.issuedCostAmount) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="退料成本（已回写 → 应回写）" width="200" align="right">
          <template #default="{ row }">
            <template v-if="gapTypeOf(row) === 'RETURN'">
              <span class="gap-amount">{{ num(row.returnedCostAmount) }}</span>
              <span class="arrow">→</span>
              <span class="expect">{{ num(row.expectedReturnedCost) }}</span>
            </template>
            <span v-else class="muted">-</span>
          </template>
        </el-table-column>
        <el-table-column label="发料时间" min-width="150">
          <template #default="{ row }">{{ fmtTime(row.issueTime) }}</template>
        </el-table-column>
        <el-table-column label="事件状态" width="110">
          <template #default="{ row }">
            <el-tooltip v-if="row.eventError && row.eventState !== 'SENT'" :content="row.eventError" placement="left">
              <el-tag :type="stateType(row.eventState)" size="small" class="err-tag">
                {{ stateLabel(row.eventState) }}
              </el-tag>
            </el-tooltip>
            <el-tag v-else :type="stateType(row.eventState)" size="small">{{ stateLabel(row.eventState) }}</el-tag>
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
import { ElMessage, ElMessageBox } from 'element-plus'
import { costGapApi } from '@/api/issue'

const loading = ref(false)
const backfilling = ref(false)
const repushing = ref(false)
const records = ref<any[]>([])
const total = ref(0)
const summary = reactive({ gapLines: 0, gapDocs: 0, gapQty: 0, issueGapLines: 0, returnGapLines: 0 })
const lastResult = ref<any>(null)
const repushResult = ref<any>(null)

/** 只按当前页判断：整单是否存在死信由后端决定（不传 docNos 时它自己从台账取）。
 *  退料偏差行不吃重推——退料成本是本地重算的，与出库事件无关（M109）。 */
const hasDead = computed(() =>
  records.value.some((r) => gapTypeOf(r) === 'ISSUE' && r.eventState === 'DEAD')
)

const gapTypeOf = (row: any) => (row?.gapType === 'RETURN' ? 'RETURN' : 'ISSUE')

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

const noEventPreview = computed(() => {
  const list = repushResult.value?.docsWithoutEvent || []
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
    summary.issueGapLines = data?.summary?.issueGapLines || 0
    summary.returnGapLines = data?.summary?.returnGapLines || 0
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
    ElMessage.info('当前没有需要处理的台账行')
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

async function repushDead() {
  try {
    await ElMessageBox.confirm(
      '只重投「领料出库」事件（MATERIAL_ISSUED），ERP 侧按「单号 + 行号」幂等，不会重复扣库存。'
      + '台账里所有死信单号都会被重推一次，确定继续？',
      '重推死信事件',
      { type: 'warning', confirmButtonText: '重推', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  repushing.value = true
  try {
    const data: any = await costGapApi.repush()
    repushResult.value = data
    if (data?.eventsReset > 0) {
      ElMessage.success(`已重推 ${data.eventsReset} 条事件`)
    } else if (data?.docsWithoutEvent?.length) {
      ElMessage.warning('没有可重推的事件，请看上方提示人工处理')
    } else {
      ElMessage.info('台账里没有死信事件')
    }
    await load(1)
  } finally {
    repushing.value = false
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
.actions {
  display: flex;
  gap: 8px;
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
.metric .v.danger {
  color: var(--el-color-danger);
}
.metric .v.warning {
  color: var(--el-color-warning);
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
.expect {
  color: var(--el-color-success);
  font-weight: 600;
}
.arrow {
  margin: 0 6px;
  color: var(--el-text-color-secondary);
}
.muted {
  color: var(--el-text-color-placeholder);
}
/* 有失败原因时给个悬停下划线的暗示，否则用户不知道标签能悬停 */
.err-tag {
  cursor: help;
  text-decoration: underline dotted;
}
.alert-line {
  margin-top: 4px;
  font-size: 12px;
}
</style>
