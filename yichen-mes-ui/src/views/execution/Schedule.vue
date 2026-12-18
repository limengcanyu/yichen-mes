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
        排程顺序：交期近的先排 → 优先级（1 最高）→ 工单号；工单内工序串行、同工位串行占用。
        预览只出方案，点「应用」才回写工单计划时间。
      </div>
    </el-card>

    <el-card v-if="plan" class="plan-card" shadow="never">
      <div class="plan-head">
        <div class="plan-title">
          <span class="doc-no">{{ plan.docNo }}</span>
          <el-tag :type="planType(plan.planStatus)" size="small">{{ planLabel(plan.planStatus) }}</el-tag>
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
            <el-tag v-if="row.delayMinutes == null" size="small" type="info">—</el-tag>
            <el-tag v-else-if="row.delayMinutes > 0" size="small" type="danger">
              延期 {{ humanize(row.delayMinutes) }}
            </el-tag>
            <el-tag v-else size="small" type="success">按期</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="结果" width="110">
          <template #default="{ row }">
            <el-tag :type="itemType(row.itemStatus)" size="small">{{ itemLabel(row.itemStatus) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="message" label="说明" min-width="220" show-overflow-tooltip />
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
