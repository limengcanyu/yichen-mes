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
      <el-button type="warning" style="margin-left: 8px" :disabled="!shortageLines.length" :loading="pushing"
        @click="pushRequisition()">生成请购单</el-button>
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

    <el-alert v-if="result.inTransitUnknownCount" type="error" :closable="false" show-icon class="skip-alert"
      :title="`${result.inTransitUnknownCount} 行在途未能查询，建议采购量不可用`">
      <div class="skip-line">ERP 在途查询失败（不可用或缺采购读权限），为避免重复采购，这些行不会进入「生成请购单」。</div>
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
      <el-table-column label="在途（未到货）" width="130" align="right">
        <template #default="{ row }">
          <el-tooltip v-if="row.inTransitUnknown" content="ERP 在途查询失败，不能当作 0" placement="top">
            <el-tag type="info" size="small">在途未知</el-tag>
          </el-tooltip>
          <span v-else :class="{ 'short-qty': row.inTransitQty > 0 }">{{ fmt(row.inTransitQty) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="未出库需求" width="120" align="right">
        <template #default="{ row }">{{ fmt(row.openDemandQty) }}</template>
      </el-table-column>
      <el-table-column label="建议采购量" width="140" align="right">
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
          <el-tag v-if="row.inTransitUnknown" type="info" size="small">在途未知</el-tag>
          <el-tag v-else-if="row.unknown" type="info" size="small">待确认</el-tag>
          <el-tag v-else-if="row.netQty > 0" type="danger" size="small">缺料</el-tag>
          <el-tag v-else-if="row.openDemandQty > 0" type="warning" size="small">在途可补</el-tag>
          <el-tag v-else type="success" size="small">充足</el-tag>
        </template>
      </el-table-column>
    </el-table>

    <div class="hint">
      口径：需求 = 未完工工单按各自的 BOM 多级展开（只算采购件）；建议采购量 = 未出库需求 − ERP 领料仓结存 − 采购在途。
      在途 = 已审核采购订单未收货量 + 未转单请购量（已到货的已在结存里，不重复算）；不做批量取整。
    </div>

    <el-divider content-position="left">最近的推送（MES → ERP 采购申请）</el-divider>

    <el-table :data="pushes" v-loading="pushLoading" border size="small" empty-text="还没有推送过">
      <el-table-column prop="docNo" label="批次号" width="150" />
      <el-table-column prop="erpBizNo" label="ERP 请购单号" width="160">
        <template #default="{ row }">{{ row.erpBizNo || '—' }}</template>
      </el-table-column>
      <el-table-column label="ERP 状态" width="150">
        <template #default="{ row }">
          <el-tooltip v-if="row.progressError" :content="row.progressError" placement="top">
            <el-tag type="info" size="small">状态未知</el-tag>
          </el-tooltip>
          <template v-else-if="row.progress">
            <el-tag :type="prStatusType(row.progress.status)" size="small">
              {{ prStatusLabel(row.progress.status) }}
            </el-tag>
            <!-- M31 审批回执：驳回要看到原因并知道下一步做什么，审批中要看到走到第几步 -->
            <el-tooltip v-if="row.progress.approvalStatus === 'REJECTED'"
              :content="`驳回原因：${row.progress.rejectReason || '（未填写）'}；点上方「生成请购单」可按当前净需求重新推送`"
              placement="top">
              <span class="appr-hint danger">驳回原因</span>
            </el-tooltip>
            <el-tooltip v-else-if="row.progress.approvalStatus === 'RUNNING'"
              :content="`按规则「${row.progress.ruleName || '—'}」审批中，第 ${row.progress.currentStep}/${row.progress.totalSteps} 步`"
              placement="top">
              <span class="appr-hint">审批中 {{ row.progress.currentStep }}/{{ row.progress.totalSteps }}</span>
            </el-tooltip>
            <el-tooltip v-else-if="row.progress.approvalStatus === 'NONE' && row.progress.status === 'SUBMITTED'"
              content="ERP 没有匹配的审批规则，单据停在待审批，需有审核权限的人在 ERP 里点「通过」" placement="top">
              <span class="appr-hint">未走审批</span>
            </el-tooltip>
          </template>
          <span v-else>—</span>
        </template>
      </el-table-column>
      <el-table-column label="采购订单" width="160">
        <template #default="{ row }">{{ row.progress?.orderNo || '—' }}</template>
      </el-table-column>
      <el-table-column label="下单进度" width="150">
        <template #default="{ row }">
          <template v-if="row.progress?.orderNo">
            <span class="mono">{{ fmt(row.progress.convertedQty ?? 0) }} / {{ fmt(row.progress.requestedQty ?? 0) }}</span>
            <el-tooltip v-if="Number(row.progress.remainingQty || 0) > 0"
              :content="`还有 ${fmt(row.progress.remainingQty)} 未下采购，可在 ERP 请购单上继续转单`" placement="top">
              <el-tag type="warning" size="small" effect="light" class="order-left">
                还剩 {{ fmt(row.progress.remainingQty) }}
              </el-tag>
            </el-tooltip>
            <el-tag v-else type="success" size="small" effect="light" class="order-left">已下完</el-tag>
          </template>
          <span v-else>—</span>
        </template>
      </el-table-column>
      <el-table-column label="入库进度" width="130" align="right">
        <template #default="{ row }">{{ receiveProgress(row) }}</template>
      </el-table-column>
      <el-table-column label="状态" width="110">
        <template #default="{ row }">
          <el-tag :type="row.status === 'SUCCESS' ? 'success' : row.status === 'FAILED' ? 'danger' : 'info'"
            size="small">{{ pushStatusLabel(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="lineCount" label="行数" width="80" align="right" />
      <el-table-column label="金额" width="120" align="right">
        <template #default="{ row }">{{ row.totalAmount == null ? '—' : money(row.totalAmount) }}</template>
      </el-table-column>
      <el-table-column prop="createdTime" label="推送时间" width="170">
        <template #default="{ row }">{{ formatDateTime(row.createdTime) }}</template>
      </el-table-column>
      <el-table-column prop="errorMsg" label="失败原因" min-width="200" show-overflow-tooltip />
      <el-table-column label="操作" width="100" align="center">
        <template #default="{ row }">
          <el-button v-if="row.status === 'FAILED'" link type="primary" :loading="pushing"
            @click="pushRequisition(row.docNo)">重试</el-button>
          <span v-else>—</span>
        </template>
      </el-table-column>
    </el-table>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { formatDateTime } from '@/utils/datetime'
import { ElMessage, ElMessageBox } from 'element-plus'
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
  inTransitUnknownCount: 0,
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
  const header = ['物料编码', '物料名称', '单位', '需求', '已发料', 'ERP结存', '在途', '未出库需求', '建议采购量',
    '采购价', '建议金额', '涉及工单数', '结论']
  const rows = result.lines.map((row) => [
    row.materialCode,
    row.materialName,
    row.unit,
    row.demandQty,
    row.issuedQty,
    row.onHandQty === null ? '' : row.onHandQty,
    row.inTransitUnknown ? '' : (row.inTransitQty == null ? '' : row.inTransitQty),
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

onMounted(() => {
  load()
  loadPushes()
})

/** 可推送的行：净需求 > 0 且结存已知，与后端口径一致 */
const shortageLines = computed(() =>
  result.lines.filter((row: any) => !row.unknown && !row.inTransitUnknown
    && row.netQty != null && Number(row.netQty) > 0))

const pushAmount = computed(() =>
  shortageLines.value.reduce((sum: number, row: any) => sum + Number(row.amount || 0), 0))

const pushes = ref<any[]>([])
const pushLoading = ref(false)
const pushing = ref(false)

const pushStatusLabel = (status: string) =>
  ({ SUCCESS: '已推送', FAILED: '失败', PENDING: '推送中' }[status] || status)

/** ERP 请购单状态（与 ERP 侧文案一致） */
const prStatusLabel = (status?: string) =>
  ({ DRAFT: '草稿', SUBMITTED: '待审批', APPROVED: '已审批', REJECTED: '已驳回',
    CONVERTED: '已转单', CLOSED: '已关闭', MISSING: 'ERP 查无此单' }[status || ''] || status || '—')

const prStatusType = (status?: string) =>
  ({ CONVERTED: 'success', APPROVED: 'success', SUBMITTED: 'warning', REJECTED: 'danger',
    MISSING: 'danger', CLOSED: 'info' }[status || ''] || 'info')

/** 下单进度：已转采购 / 请购；部分转单（M12-F）时还有余量没下采购，用橙色标签点出来 */

/** 入库进度：转单后显示「已入库 / 请购数量」，未转单没有意义 */
function receiveProgress(row: any) {
  const progress = row.progress
  if (!progress || !progress.orderNo) return '—'
  return `${fmt(progress.receivedQty ?? 0)} / ${fmt(progress.requestedQty ?? 0)}`
}

async function loadPushes() {
  pushLoading.value = true
  try {
    pushes.value = (await requirementApi.pushes(10)) as any
  } catch (e: any) {
    ElMessage.error(e?.message || '推送记录加载失败')
  } finally {
    pushLoading.value = false
  }
}

/**
 * 生成请购单。pushNo 有值表示重试失败批次（同批次号重推，ERP 侧按幂等键认人）。
 * 注意 confirm 取消会 reject，必须自己吞掉，否则控制台报未捕获异常。
 */
async function pushRequisition(pushNo?: string) {
  if (!shortageLines.value.length && !pushNo) {
    ElMessage.warning('当前没有净需求大于 0 的物料行')
    return
  }
  try {
    await ElMessageBox.confirm(
      pushNo
        ? `将以同一批次号 ${pushNo} 重新推送，ERP 侧不会产生重复单据。确认继续？`
        : `将把当前筛选下 ${shortageLines.value.length} 行净需求（建议金额 ${money(pushAmount.value)}）`
          + '推成 ERP 采购申请（状态：已提交）。确认推送？',
      pushNo ? '重试推送' : '生成请购单',
      { type: 'warning', confirmButtonText: '推送', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  pushing.value = true
  try {
    const res: any = await requirementApi.push({
      statuses: statuses.value,
      from: range.value?.[0] || undefined,
      to: range.value?.[1] || undefined,
      onlyShortage: onlyShortage.value,
      pushNo
    })
    if (res.idempotent) {
      ElMessage.info(`今日已推送过相同明细，复用批次 ${res.docNo}（ERP 请购单 ${res.erpBizNo}），未重复建单`)
    } else {
      ElMessage.success(`已生成 ERP 请购单 ${res.erpBizNo}（批次 ${res.docNo}，${res.lineCount} 行）`)
    }
    await Promise.all([loadPushes(), load()])
  } catch (e: any) {
    ElMessage.error(e?.message || '推送失败')
    await loadPushes()
  } finally {
    pushing.value = false
  }
}
</script>

<style scoped>
.appr-hint {
  display: block;
  margin-top: 2px;
  font-size: 11px;
  color: var(--el-text-color-secondary);
  cursor: help;
}

.appr-hint.danger {
  color: var(--el-color-danger);
}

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

/* 下单进度：数量 + 「还剩/已下完」标签 */
.order-left {
  margin-left: 6px;
}

.hint {
  margin-top: 10px;
  color: #909399;
  font-size: 12px;
}
</style>
