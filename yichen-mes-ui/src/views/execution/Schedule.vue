<template>
  <div>
    <el-card class="filter-card" shadow="never">
      <div class="filter-bar">
        <span class="filter-label">参与排程的工单</span>
        <el-select
          v-model="selected"
          multiple
          filterable
          collapse-tags
          collapse-tags-tooltip
          placeholder="选择未下达的工单"
          style="min-width: 420px; flex: 1"
        >
          <el-option
            v-for="wo in orders"
            :key="wo.id"
            :label="`${wo.docNo} · ${wo.planQty} 件 · 优先级 ${wo.priority ?? 5}`"
            :value="wo.id"
          />
        </el-select>
        <span class="filter-label">方向</span>
        <el-radio-group v-model="direction" size="default">
          <el-radio-button label="FORWARD">正排（从基准往后）</el-radio-button>
          <el-radio-button label="BACKWARD">倒排（从交期往前）</el-radio-button>
        </el-radio-group>
        <span class="filter-label">基准时间</span>
        <el-date-picker
          v-model="anchorTime"
          type="datetime"
          value-format="YYYY-MM-DDTHH:mm:ss"
          placeholder="默认当前时间"
          style="width: 200px"
        />
        <el-input v-model="remark" placeholder="备注（可选）" style="width: 180px" />
        <el-button type="primary" :loading="previewing" @click="doPreview">生成预览</el-button>
      </div>
      <div class="filter-tip">
        正排按「交期近的先排 → 优先级（1 最高）→ 工单号」，回答最早何时完工；
        倒排按交期远的先排，回答最晚何时必须开工。工单内工序串行、同工位串行占用。
        「理论最早完工」忽略其他工单占用，它都晚于交期就说明产能本身不够。
        预览只出方案，点「应用」才回写工单计划时间。
      </div>
    </el-card>

    <el-card v-if="plan" class="plan-card" shadow="never">
      <div class="plan-head">
        <div class="plan-title">
          <span class="doc-no">{{ plan.docNo }}</span>
          <el-tag :type="planType(plan.planStatus)" size="small">{{ planLabel(plan.planStatus) }}</el-tag>
          <el-tag :type="plan.direction === 'BACKWARD' ? 'warning' : 'info'" size="small" effect="plain">
            {{ plan.direction === 'BACKWARD' ? '倒排' : '正排' }}
          </el-tag>
          <span class="plan-meta">
            工单 {{ plan.orderCount }} 张 · 工序 {{ plan.itemCount }} 道 · 基准
            {{ fmt(plan.anchorTime) || '—' }}
          </span>
        </div>
        <el-button
          v-if="plan.planStatus === 'PREVIEW'"
          type="success"
          :loading="applying"
          @click="doApply"
        >应用此方案</el-button>
      </div>

      <el-table :data="plan.orders" v-loading="loading" border size="small" class="order-table">
        <el-table-column prop="orderDocNo" label="工单号" min-width="170" />
        <el-table-column prop="status" label="工单状态" width="110" />
        <el-table-column label="交期" min-width="160">
          <template #default="{ row }">{{ fmt(row.dueTime) || '—' }}</template>
        </el-table-column>
        <el-table-column label="计划完工" min-width="160">
          <template #default="{ row }">{{ fmt(row.plannedEndTime) || '—' }}</template>
        </el-table-column>
        <el-table-column label="交期达成" width="130">
          <template #default="{ row }">
            <!-- 排不进去时「计划完工早于交期」并不代表达得成：倒排会把工序排到基准之前，
                 那种计划现实中开不了工，所以可行性优先于时间比较 -->
            <el-tag v-if="row.feasibility === 'CAPACITY_LATE' || row.feasibility === 'SCHEDULE_LATE'"
                    size="small" type="danger">来不及</el-tag>
            <el-tag v-else-if="row.delayMinutes == null" size="small" type="info">—</el-tag>
            <el-tag v-else-if="row.delayMinutes > 0" size="small" type="danger">
              延期 {{ humanize(row.delayMinutes) }}
            </el-tag>
            <el-tag v-else size="small" type="success">按期</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="最晚开工" min-width="160">
          <template #default="{ row }">{{ fmt(row.latestStart) || '—' }}</template>
        </el-table-column>
        <el-table-column label="理论最早完工" min-width="160">
          <template #default="{ row }">{{ fmt(row.earliestEnd) || '—' }}</template>
        </el-table-column>
        <el-table-column label="可行性" width="120">
          <template #default="{ row }">
            <el-tag v-if="!row.feasibility" size="small" type="info">—</el-tag>
            <el-tooltip v-else :content="feasibilityTip(row.feasibility)" placement="top">
              <el-tag :type="feasibilityType(row.feasibility)" size="small">
                {{ feasibilityLabel(row.feasibility) }}
              </el-tag>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column label="结果" width="110">
          <template #default="{ row }">
            <el-tag :type="itemType(row.itemStatus)" size="small">{{ itemLabel(row.itemStatus) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="message" label="说明" min-width="200" show-overflow-tooltip />
      </el-table>

      <el-table :data="plan.items" v-loading="loading" border size="small" class="item-table">
        <el-table-column prop="workOrderDocNo" label="工单号" min-width="170" />
        <el-table-column prop="seq" label="序号" width="70" />
        <el-table-column prop="operationName" label="工序" min-width="120" />
        <el-table-column label="工位" min-width="140">
          <template #default="{ row }">
            <span v-if="row.stationCode">{{ row.stationCode }} / {{ row.stationName }}</span>
            <span v-else>—</span>
          </template>
        </el-table-column>
        <el-table-column label="计划开始" min-width="160">
          <template #default="{ row }">{{ fmt(row.planStartTime) || '—' }}</template>
        </el-table-column>
        <el-table-column label="计划结束" min-width="160">
          <template #default="{ row }">{{ fmt(row.planEndTime) || '—' }}</template>
        </el-table-column>
        <el-table-column label="交期" min-width="160">
          <template #default="{ row }">{{ fmt(row.dueTime) || '—' }}</template>
        </el-table-column>
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag :type="itemType(row.itemStatus)" size="small">{{ itemLabel(row.itemStatus) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="message" label="说明" min-width="220" show-overflow-tooltip />
      </el-table>
    </el-card>

    <el-card shadow="never">
      <div class="filter-bar history-bar">
        <span class="section-title">历史方案</span>
        <el-button link type="primary" @click="loadPlans">刷新</el-button>
      </div>
      <el-table :data="plans" v-loading="planLoading" border size="small">
        <el-table-column prop="docNo" label="方案单号" min-width="170" />
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag :type="planType(row.planStatus)" size="small">{{ planLabel(row.planStatus) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="方向" width="90">
          <template #default="{ row }">{{ row.direction === 'BACKWARD' ? '倒排' : '正排' }}</template>
        </el-table-column>
        <el-table-column prop="orderCount" label="工单数" width="90" />
        <el-table-column prop="itemCount" label="工序数" width="90" />
        <el-table-column label="基准时间" min-width="160">
          <template #default="{ row }">{{ fmt(row.anchorTime) || '—' }}</template>
        </el-table-column>
        <el-table-column label="创建时间" min-width="160">
          <template #default="{ row }">{{ fmt(row.createdTime) || '—' }}</template>
        </el-table-column>
        <el-table-column label="操作" width="100" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openDetail(row)">查看</el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-pagination
        class="pager"
        layout="total, prev, pager, next"
        :total="planTotal"
        :page-size="planPageSize"
        :current-page="planPageNum"
        @current-change="onPlanPage"
      />
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { apsApi } from '@/api/aps'
import { workOrderApi } from '@/api/execution'

/** 参与排程的状态：与后端 ApsScheduleServiceImpl.SCHEDULABLE 一致 */
const SCHEDULABLE = ['CREATED', 'SCHEDULED']

const orders = ref<any[]>([])
const selected = ref<any[]>([])
const anchorTime = ref<string>('')
/** 排程方向：正排给「最早完工」，倒排给「最晚开工」 */
const direction = ref<'FORWARD' | 'BACKWARD'>('FORWARD')
const remark = ref('')
const plan = ref<any>(null)
const previewing = ref(false)
const applying = ref(false)
const loading = ref(false)

const plans = ref<any[]>([])
const planTotal = ref(0)
const planPageNum = ref(1)
const planPageSize = 20
const planLoading = ref(false)

async function loadOrders() {
  try {
    const data: any = await workOrderApi.list({ pageNum: 1, pageSize: 200 })
    orders.value = (data.records || []).filter((o: any) => SCHEDULABLE.includes(o.status))
  } catch { /* 拦截器已提示，排程页保留空选择 */ }
}

async function loadPlans(page = 1) {
  planPageNum.value = page
  planLoading.value = true
  try {
    const data: any = await apsApi.list({ pageNum: page, pageSize: planPageSize })
    plans.value = data.records || []
    planTotal.value = Number(data.total || 0)
  } catch { /* 同上 */ } finally {
    planLoading.value = false
  }
}

async function doPreview() {
  if (!selected.value.length) {
    ElMessage.warning('请先选择要排程的工单')
    return
  }
  previewing.value = true
  try {
    plan.value = await apsApi.preview({
      workOrderIds: selected.value,
      anchorTime: anchorTime.value || undefined,
      direction: direction.value,
      remark: remark.value || undefined
    })
    ElMessage.success('预览已生成，确认无误后点「应用此方案」')
    await loadPlans(1)
  } catch { /* 拦截器已提示 */ } finally {
    previewing.value = false
  }
}

async function doApply() {
  if (!plan.value) return
  await ElMessageBox.confirm(
    `应用方案 ${plan.value.docNo} 会回写工单计划开工/完工时间，并取代同批工单的旧方案。继续？`,
    '应用排程方案',
    { type: 'warning' }
  )
  applying.value = true
  try {
    plan.value = await apsApi.apply(plan.value.planId)
    ElMessage.success('已应用，工单计划时间已更新')
    await Promise.all([loadPlans(planPageNum.value), loadOrders()])
  } catch { /* 拦截器已提示 */ } finally {
    applying.value = false
  }
}

async function openDetail(row: any) {
  loading.value = true
  try {
    plan.value = await apsApi.get(row.id)
  } catch { /* 同上 */ } finally {
    loading.value = false
  }
}

function onPlanPage(page: number) {
  loadPlans(page)
}

function fmt(value?: string) {
  return value ? String(value).replace('T', ' ') : ''
}

/** 延误分钟 → 人话：不足 1 小时给分钟，否则给小时/天 */
function humanize(minutes: number) {
  const abs = Math.abs(minutes)
  if (abs < 60) return `${abs} 分钟`
  if (abs < 60 * 24) return `${(abs / 60).toFixed(1)} 小时`
  return `${(abs / 60 / 24).toFixed(1)} 天`
}

function planType(status: string) {
  if (status === 'APPLIED') return 'success'
  if (status === 'SUPERSEDED') return 'info'
  return 'warning'
}

function planLabel(status: string) {
  return { PREVIEW: '预览中', APPLIED: '已应用', SUPERSEDED: '已被取代' }[status] || status
}

/** 交期可行性三态：把「延期」拆成产能不够 / 排不进去，计划员才知道该改什么 */
function feasibilityType(value: string) {
  if (value === 'FEASIBLE') return 'success'
  if (value === 'CAPACITY_LATE') return 'danger'
  return 'warning'
}

function feasibilityLabel(value: string) {
  return { FEASIBLE: '来得及', SCHEDULE_LATE: '排不进去', CAPACITY_LATE: '产能不够' }[value] || value
}

function feasibilityTip(value: string) {
  if (value === 'CAPACITY_LATE') return '即使全厂只做这一单也晚于交期：需要改承诺交期或增加产能'
  if (value === 'SCHEDULE_LATE') return '理论来得及，但按当前工位占用排不进交期：调整优先级或加班'
  return '按当前产能与占用可以在交期前完成'
}

function itemType(status: string) {
  if (status === 'SCHEDULED') return 'success'
  if (status === 'UNSCHEDULED') return 'danger'
  return 'info'
}

function itemLabel(status: string) {
  return { SCHEDULED: '已排程', UNSCHEDULED: '未排程', SKIPPED: '跳过' }[status] || status
}

onMounted(() => {
  loadOrders()
  loadPlans()
})
</script>

<style scoped>
.filter-card { margin-bottom: 12px; }
.filter-bar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.filter-label { font-size: 13px; color: var(--el-text-color-regular); }
.filter-tip { margin-top: 8px; font-size: 12px; color: var(--el-text-color-secondary); line-height: 1.6; }
.plan-card { margin-bottom: 12px; }
.plan-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 10px; }
.plan-title { display: flex; align-items: center; gap: 8px; }
.doc-no { font-weight: 600; font-size: 15px; }
.plan-meta { font-size: 12px; color: var(--el-text-color-secondary); }
.order-table { margin-bottom: 12px; }
.item-table :deep(.el-table__cell) { padding: 4px 0; }
.history-bar { margin-bottom: 10px; }
.section-title { font-size: 14px; font-weight: 600; margin-right: auto; }
.pager { margin-top: 12px; justify-content: flex-end; }
</style>
