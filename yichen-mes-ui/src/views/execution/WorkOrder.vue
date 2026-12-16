<template>
  <el-card>
    <div class="toolbar">
      <el-button type="primary" @click="openCreate">新建工单</el-button>
      <el-select v-model="statusFilter" placeholder="状态筛选" clearable style="width: 150px; margin-left: 12px" @change="load(1)">
        <el-option v-for="s in statuses" :key="s.value" :label="s.label" :value="s.value" />
      </el-select>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="工单号" min-width="170" />
      <el-table-column prop="sourceOrderNo" label="来源订单" min-width="120" />
      <el-table-column prop="planQty" label="计划数" width="90" />
      <el-table-column prop="producedQty" label="合格数" width="90" />
      <el-table-column prop="scrapQty" label="报废数" width="90" />
      <el-table-column prop="priority" label="优先级" width="80" />
      <el-table-column prop="status" label="状态" width="110">
        <template #default="{ row }">
          <el-tag :type="statusType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="createdTime" label="创建时间" min-width="160" />
      <el-table-column label="操作" width="360" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openTasks(row)">工序</el-button>
          <el-button v-if="row.status === 'CREATED'" link type="primary" @click="act(row, 'schedule')">排程</el-button>
          <el-button v-if="row.status === 'SCHEDULED'" link type="primary" @click="openCheck(row)">齐套 / 下达</el-button>
          <el-button v-if="row.status === 'IN_PROGRESS'" link type="primary" @click="act(row, 'complete')">完工</el-button>
          <el-button v-if="row.status === 'COMPLETED'" link type="primary" @click="act(row, 'close')">关闭</el-button>
          <el-button v-if="['CREATED', 'SCHEDULED'].includes(row.status)" link type="danger" @click="act(row, 'cancel')">取消</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-pagination
      class="pager"
      layout="total, prev, pager, next"
      :total="total"
      :page-size="pageSize"
      :current-page="pageNum"
      @current-change="load"
    />

    <!-- 新建工单 -->
    <el-dialog v-model="formVisible" title="新建工单" width="520px">
      <el-form :model="form" label-width="110px">
        <el-form-item label="工艺路线" required>
          <el-select v-model="form.routingId" filterable placeholder="请选择工艺路线" style="width: 100%">
            <el-option v-for="r in routings" :key="r.id" :label="`${r.code} ${r.name}`" :value="r.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="计划数量" required>
          <el-input-number v-model="form.planQty" :min="0.0001" :precision="4" style="width: 100%" />
        </el-form-item>
        <el-form-item label="来源订单号">
          <el-input v-model="form.sourceOrderNo" placeholder="ERP 生产订单号（可空）" />
        </el-form-item>
        <el-form-item label="成品批次">
          <el-input v-model="form.productBatchNo" placeholder="可空，按追踪策略" />
        </el-form-item>
        <el-form-item label="优先级">
          <el-input-number v-model="form.priority" :min="1" :max="99" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">创建</el-button>
      </template>
    </el-dialog>

    <!-- 工序任务抽屉 -->
    <el-drawer v-model="taskDrawer" :title="`工序任务 - ${currentOrder?.docNo || ''}`" size="60%">
      <div v-if="currentStatus === 'RELEASED' || currentStatus === 'IN_PROGRESS'" class="drawer-tip">
        <el-alert type="info" :closable="false"
          text="首个工序开工后工单进入执行中；每道工序报工完成后才能派工下一道。" />
      </div>
      <el-table :data="tasks" border v-loading="taskLoading">
        <el-table-column prop="seq" label="序号" width="70" />
        <el-table-column prop="operationName" label="工序" min-width="120">
          <template #default="{ row }">{{ operationName(row) }}</template>
        </el-table-column>
        <el-table-column prop="status" label="状态" width="100">
          <template #default="{ row }">
            <el-tag :type="taskStatusType(row.status)" size="small">{{ taskStatusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="planQty" label="计划" width="80" />
        <el-table-column prop="qualifiedQty" label="合格" width="80" />
        <el-table-column prop="scrapQty" label="报废" width="80" />
        <el-table-column label="操作" width="230" fixed="right">
          <template #default="{ row }">
            <el-button v-if="row.status === 'PENDING'" link type="primary" @click="taskAct(row, 'dispatch')">派工</el-button>
            <el-button v-if="row.status === 'DISPATCHED'" link type="primary" @click="taskAct(row, 'start')">开工</el-button>
            <el-button v-if="row.status === 'IN_PROGRESS'" link type="primary" @click="openReport(row)">报工</el-button>
            <el-button v-if="row.status === 'IN_PROGRESS'" link type="primary" @click="taskAct(row, 'complete')">完工</el-button>
          </template>
        </el-table-column>
      </el-table>
      <div class="variance-box">
        <el-divider content-position="left">用料差异（BOM 标准需求 vs 实耗 = 已发 − 已退）</el-divider>
        <div class="variance-tip">
          <span v-if="variance && variance.bomCode">BOM {{ variance.bomCode }} / {{ variance.bomVersion }}</span>
          <span v-else>工单没有 BOM，只列实际领料</span>
          <span class="tip-sub">差异为负 = 少耗（负差异），退料只减少净耗用，不会重新打开倒冲缺口</span>
        </div>
        <el-table :data="variance?.lines || []" border size="small" v-loading="varianceLoading">
          <el-table-column prop="materialCode" label="物料" min-width="140">
            <template #default="{ row }">
              {{ row.materialCode || row.materialId }}
              <el-tag v-if="row.backflush" type="warning" size="small">倒冲</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="标准需求" width="110">
            <template #default="{ row }">{{ row.demandQty }}</template>
          </el-table-column>
          <el-table-column label="已领" width="100">
            <template #default="{ row }">{{ row.issuedQty }}</template>
          </el-table-column>
          <el-table-column label="已退" width="100">
            <template #default="{ row }">{{ row.returnedQty }}</template>
          </el-table-column>
          <el-table-column label="净耗" width="100">
            <template #default="{ row }">{{ row.netQty }}</template>
          </el-table-column>
          <el-table-column label="差异" width="110">
            <template #default="{ row }">
              <el-tag :type="row.verdict === 'OVER' ? 'danger' : row.verdict === 'UNDER' ? 'success' : 'info'" size="small">
                {{ row.verdict === 'MATCH' ? '相符' : row.variance }}
              </el-tag>
            </template>
          </el-table-column>
        </el-table>
        <el-table v-if="(variance?.extraLines || []).length" :data="variance?.extraLines || []" border size="small" class="mt12">
          <el-table-column label="计划外领料（BOM 里没有）" min-width="160">
            <template #default="{ row }">{{ row.materialCode || row.materialId }}</template>
          </el-table-column>
          <el-table-column label="已领" width="110">
            <template #default="{ row }">{{ row.issuedQty }}</template>
          </el-table-column>
          <el-table-column label="已退" width="110">
            <template #default="{ row }">{{ row.returnedQty }}</template>
          </el-table-column>
          <el-table-column label="净耗" width="110">
            <template #default="{ row }">{{ row.netQty }}</template>
          </el-table-column>
        </el-table>
      </div>

      <div class="backflush-box">
        <el-divider content-position="left">倒冲记录（末工序报工后按 BOM 自动扣料）</el-divider>
        <el-table :data="backflushRecords" border size="small" v-loading="backflushLoading">
          <el-table-column prop="docNo" label="倒冲流水" min-width="150" />
          <el-table-column prop="issueDocNo" label="生成领料单" min-width="160">
            <template #default="{ row }">{{ row.issueDocNo || '-' }}</template>
          </el-table-column>
          <el-table-column prop="status" label="结果" width="100">
            <template #default="{ row }">
              <el-tag :type="row.status === 'DONE' ? 'success' : row.status === 'PARTIAL' ? 'warning' : 'danger'" size="small">
                {{ row.status === 'DONE' ? '已扣料' : row.status === 'PARTIAL' ? '部分扣料' : '失败' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="补领量" width="100">
            <template #default="{ row }">{{ row.supplementedQty || '-' }}</template>
          </el-table-column>
          <el-table-column label="已扣" width="90">
            <template #default="{ row }">{{ row.issuedQty ?? '-' }}</template>
          </el-table-column>
          <el-table-column label="已退" width="90">
            <template #default="{ row }">{{ row.returnedQty ?? '-' }}</template>
          </el-table-column>
          <el-table-column label="净耗" width="90">
            <template #default="{ row }">{{ row.netQty ?? '-' }}</template>
          </el-table-column>
          <el-table-column prop="message" label="说明" min-width="260" show-overflow-tooltip>
            <template #default="{ row }">{{ row.message || '-' }}</template>
          </el-table-column>
          <el-table-column label="操作" width="150">
            <template #default="{ row }">
              <el-button v-if="row.status === 'FAILED'" link type="primary"
                :loading="backflushRetrying === row.id" @click="retryBackflush(row)">补倒冲</el-button>
              <el-button v-else-if="row.status === 'PARTIAL'" link type="warning"
                :loading="backflushRetrying === row.id" @click="supplementBackflush(row)">补领</el-button>
              <span v-else>-</span>
            </template>
          </el-table-column>
        </el-table>
      </div>

      <div class="exception-box">
        <el-divider content-position="left">异常事件</el-divider>
        <el-form :inline="true" :model="exceptionForm">
          <el-form-item label="类型">
            <el-select v-model="exceptionForm.type" style="width: 140px">
              <el-option label="物料短缺" value="MATERIAL_SHORTAGE" />
              <el-option label="设备故障" value="EQUIPMENT_DOWN" />
              <el-option label="质量问题" value="QUALITY_ISSUE" />
              <el-option label="其他" value="OTHER" />
            </el-select>
          </el-form-item>
          <el-form-item label="描述">
            <el-input v-model="exceptionForm.description" placeholder="异常描述" style="width: 180px" />
          </el-form-item>
          <el-form-item>
            <el-button type="warning" @click="createException">登记并挂起</el-button>
          </el-form-item>
        </el-form>
        <div v-if="currentStatus === 'ON_HOLD'" class="hold-tip">
          <span>工单已挂起，关闭异常后可恢复：</span>
          <el-input v-model="resolution" placeholder="处理结果" style="width: 200px" />
          <el-button type="success" @click="resolveAndResume">关闭异常并恢复</el-button>
        </div>
      </div>
    </el-drawer>

    <!-- 报工 -->
    <el-dialog v-model="reportVisible" title="工序报工" width="460px">
      <el-form :model="reportForm" label-width="110px">
        <el-form-item label="合格数量" required>
          <el-input-number v-model="reportForm.qualifiedQty" :min="0" :precision="4" style="width: 100%" />
        </el-form-item>
        <el-form-item label="报废数量">
          <el-input-number v-model="reportForm.scrapQty" :min="0" :precision="4" style="width: 100%" />
        </el-form-item>
        <el-form-item label="工时(分钟)">
          <el-input-number v-model="reportForm.workMinutes" :min="0" />
        </el-form-item>
        <el-form-item label="幂等键">
          <el-input v-model="reportForm.clientRef" placeholder="可选，防重复提交" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="reportVisible = false">取消</el-button>
        <el-button type="primary" @click="submitReport">提交报工</el-button>
      </template>
    </el-dialog>

    <!-- 齐套检查 / 下达 -->
    <el-dialog v-model="checkVisible" :title="`齐套检查 - ${currentCheck?.docNo || ''}`" width="720px">
      <div v-loading="checkLoading">
        <el-alert v-if="checkData?.message" :title="checkData.message" type="info" :closable="false" show-icon />
        <div v-else-if="checkData" class="check-summary">
          <el-tag :type="checkData.ready ? 'success' : 'danger'" size="small">
            {{ checkData.ready ? '齐套，可下达' : '缺料，不建议下达' }}
          </el-tag>
          <span v-if="checkData.bomCode" class="check-meta">BOM {{ checkData.bomCode }} {{ checkData.bomVersion }}</span>
          <span v-if="checkData.unknownCount" class="check-meta warn">
            {{ checkData.unknownCount }} 项库存未知（不视为缺料）
          </span>
        </div>
        <el-table :data="checkData?.lines || []" border size="small" class="check-table">
          <el-table-column prop="materialCode" label="物料编码" width="130" />
          <el-table-column prop="materialName" label="物料名称" min-width="160" show-overflow-tooltip />
          <el-table-column prop="requiredQty" label="需求" width="110" />
          <el-table-column label="ERP 结存" width="120">
            <template #default="{ row }">
              <span v-if="row.onHandQty != null">{{ row.onHandQty }}</span>
              <span v-else class="check-meta">库存未知</span>
            </template>
          </el-table-column>
          <el-table-column label="缺口" width="110">
            <template #default="{ row }">
              <span :class="shortageClass(row)">{{ row.shortage == null ? '-' : row.shortage }}</span>
            </template>
          </el-table-column>
        </el-table>
      </div>
      <template #footer>
        <el-button @click="checkVisible = false">取消</el-button>
        <el-button v-if="checkData && !checkData.ready" type="danger" plain
          @click="releaseFromCheck(true)">强制下达</el-button>
        <el-button v-else type="primary" :disabled="checkLoading" @click="releaseFromCheck(false)">下达</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { workOrderApi, taskApi, exceptionApi } from '@/api/execution'
import { routingApi, operationApi } from '@/api/base'

interface Row { id: number; docNo: string; status: string; planQty: number; producedQty: number; [key: string]: any }

const statuses = [
  { value: 'CREATED', label: '已创建' }, { value: 'SCHEDULED', label: '已排程' },
  { value: 'RELEASED', label: '已下达' }, { value: 'IN_PROGRESS', label: '执行中' },
  { value: 'ON_HOLD', label: '已挂起' }, { value: 'COMPLETED', label: '已完工' },
  { value: 'CLOSED', label: '已关闭' }, { value: 'CANCELED', label: '已取消' }
]

const records = ref<Row[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const loading = ref(false)
const statusFilter = ref('')

const formVisible = ref(false)
const saving = ref(false)
const form = reactive<Record<string, any>>({ routingId: null, planQty: 1, sourceOrderNo: '', productBatchNo: '', priority: 5 })
const routings = ref<any[]>([])

const taskDrawer = ref(false)
const taskLoading = ref(false)
const currentOrder = ref<Row | null>(null)
const tasks = ref<any[]>([])
const variance = ref<any>(null)
const varianceLoading = ref(false)
const backflushRecords = ref<any[]>([])
const backflushLoading = ref(false)
const backflushRetrying = ref<string | null>(null)
const operations = ref<any[]>([])
const exceptionForm = reactive({ type: 'EQUIPMENT_DOWN', description: '' })
const resolution = ref('')
const currentExceptionId = ref<number | null>(null)

const checkVisible = ref(false)
const checkLoading = ref(false)
const checkData = ref<any>(null)
const currentCheck = ref<Row | null>(null)

const reportVisible = ref(false)
const reportTaskId = ref<number | null>(null)
const reportForm = reactive({ qualifiedQty: 0, scrapQty: 0, workMinutes: 0, clientRef: '' })

const currentStatus = computed(() => currentOrder.value?.status || '')

const statusLabel = (s: string) => statuses.find(x => x.value === s)?.label || s
const statusType = (s: string) => ({
  CREATED: 'info', SCHEDULED: 'info', RELEASED: 'warning', IN_PROGRESS: 'primary',
  ON_HOLD: 'danger', COMPLETED: 'success', CLOSED: 'success', CANCELED: 'info'
}[s] || 'info') as any
const taskStatusLabel = (s: string) => ({
  PENDING: '待派工', DISPATCHED: '已派工', IN_PROGRESS: '执行中', PAUSED: '暂停',
  COMPLETED: '已完工', CANCELED: '已取消'
}[s] || s)
const taskStatusType = (s: string) => ({
  PENDING: 'info', DISPATCHED: 'warning', IN_PROGRESS: 'primary',
  COMPLETED: 'success', PAUSED: 'danger', CANCELED: 'info'
}[s] || 'info') as any

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data: any = await workOrderApi.list({
      pageNum: pageNum.value, pageSize, ...(statusFilter.value ? { status: statusFilter.value } : {})
    })
    records.value = data.records
    total.value = Number(data.total)
  } catch { /* 请求拦截器已统一提示错误，这里只负责复位状态 */ 
  } finally {
    loading.value = false
  }
}

function openCreate() {
  Object.assign(form, { routingId: null, planQty: 1, sourceOrderNo: '', productBatchNo: '', priority: 5 })
  formVisible.value = true
}

async function save() {
  if (!form.routingId || !form.planQty) {
    ElMessage.warning('工艺路线和计划数量必填')
    return
  }
  saving.value = true
  try {
    await workOrderApi.create({ ...form })
    ElMessage.success('工单已创建')
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function act(row: Row, action: string) {
  const labels: Record<string, string> = {
    schedule: '排程', release: '下达', complete: '完工', close: '关闭', cancel: '取消'
  }
  // 确认框取消是 reject，业务错误也可能抛，统一吞掉：提示由拦截器负责
  try {
    await ElMessageBox.confirm(`确认${labels[action]}工单 ${row.docNo} 吗？`, '提示', { type: 'warning' })
    await (workOrderApi as any)[action](row.id)
    ElMessage.success(`${labels[action]}成功`)
    await load(pageNum.value)
  } catch { /* 已统一提示 / 用户取消 */ }
}

/** 齐套检查弹窗：缺料时只给「强制下达」，齐套时给「下达」 */
async function openCheck(row: Row) {
  currentCheck.value = row
  checkData.value = null
  checkVisible.value = true
  checkLoading.value = true
  try {
    checkData.value = await workOrderApi.shortageCheck(row.id) as unknown as any
  } catch { /* 拦截器已提示 */ } finally { checkLoading.value = false }
}

async function releaseFromCheck(force: boolean) {
  const row = currentCheck.value
  if (!row) return
  const text = force
    ? `强制下达 ${row.docNo}？缺料会生成一条异常事件留痕，请确认已与生产确认。`
    : `确认下达工单 ${row.docNo} 吗？`
  try {
    await ElMessageBox.confirm(text, force ? '强制下达' : '下达', { type: 'warning' })
    await workOrderApi.release(row.id, force)
    ElMessage.success(force ? '已强制下达，缺料已记为异常事件' : '下达成功')
    checkVisible.value = false
    await load(pageNum.value)
  } catch { /* 取消或业务错误（如缺料 30032）已提示 */ }
}

function shortageClass(line: any) {
  return line.shortage != null && Number(line.shortage) > 0 ? 'short-line' : ''
}

async function openTasks(row: Row) {
  currentOrder.value = row
  taskDrawer.value = true
  await loadTasks()
  await loadBackflush()
}

async function loadVariance() {
  if (!currentOrder.value?.id) return
  varianceLoading.value = true
  try {
    variance.value = await workOrderApi.materialVariance(currentOrder.value.id) as unknown as any
  } catch (e: any) {
    variance.value = null
    ElMessage.error(e?.message || '用料差异加载失败')
  } finally { varianceLoading.value = false }
}

async function loadBackflush() {
  if (!currentOrder.value) return
  loadVariance()
  backflushLoading.value = true
  try {
    backflushRecords.value = await workOrderApi.backflush(currentOrder.value.id) as unknown as any[]
  } catch { /* 请求拦截器已统一提示 */
  } finally { backflushLoading.value = false }
}

async function retryBackflush(record: any) {
  try {
    await ElMessageBox.confirm(`补倒冲：重试报工流水 ${record.docNo} 的倒冲？`, '补倒冲', { type: 'warning' })
    backflushRetrying.value = record.id
    const res: any = await workOrderApi.retryBackflush(record.reportId)
    if (res && res.status === 'DONE') ElMessage.success('补倒冲成功')
    else if (res && res.status === 'PARTIAL') ElMessage.warning('仍缺料，已部分扣料，请补料后再试')
    else ElMessage.error(res?.message || '补倒冲仍失败')
    await loadBackflush()
  } catch { /* 取消或业务错误已提示 */
  } finally { backflushRetrying.value = null }
}

/** 差异补领：按工单累计缺口补扣，可能补满也可能仍缺 */
async function supplementBackflush(record: any) {
  try {
    await ElMessageBox.confirm(
      `补领：按 BOM 总需求补扣 ${record.docNo} 的缺口？库存不足只补到能补的量。`,
      '倒冲差异补领', { type: 'warning' })
    backflushRetrying.value = record.id
    const res: any = await workOrderApi.supplementBackflush(record.id)
    if (res && res.status === 'DONE') ElMessage.success('补领成功，缺口已补齐')
    else if (res && res.status === 'PARTIAL') ElMessage.warning(res.message || '仍缺料，已补部分')
    else ElMessage.error(res?.message || '补领失败')
    await loadBackflush()
  } catch { /* 取消或业务错误已提示 */
  } finally { backflushRetrying.value = null }
}

async function loadTasks() {
  if (!currentOrder.value) return
  taskLoading.value = true
  try {
    tasks.value = await workOrderApi.tasks(currentOrder.value.id) as unknown as any[]
    if (operations.value.length === 0) {
      operations.value = await operationApi.list({ pageNum: 1, pageSize: 500 }) as unknown as any[]
    }
    const ops: any[] = []
    for (const t of tasks.value) {
      let op = operations.value.find((o: any) => o.id === t.operationId)
      if (!op) {
        op = await operationApi.get(t.operationId) as unknown as any
        operations.value.push(op)
      }
      ops.push({ ...t, operationName: op?.name || op?.code || '' })
    }
    tasks.value = ops
  } catch { /* 请求拦截器已统一提示错误，这里只负责复位状态 */ 
  } finally {
    taskLoading.value = false
  }
}

const operationName = (row: any) => row.operationName || `工序${row.seq}`

async function taskAct(row: any, action: string) {
  await ElMessageBox.confirm(`确认${action === 'dispatch' ? '派工' : action === 'start' ? '开工' : '完工'}该工序吗？`, '提示', { type: 'warning' })
  if (action === 'dispatch') {
    await taskApi.dispatch(row.id, {})
  } else {
    await (taskApi as any)[action](row.id)
  }
  ElMessage.success('操作成功')
  await loadTasks()
  await load(pageNum.value)
}

function openReport(row: any) {
  reportTaskId.value = row.id
  Object.assign(reportForm, { qualifiedQty: Math.max(0, Number(row.planQty) - Number(row.qualifiedQty) - Number(row.scrapQty)), scrapQty: 0, workMinutes: 0, clientRef: '' })
  reportVisible.value = true
}

async function submitReport() {
  if (!reportTaskId.value) return
  await taskApi.report(reportTaskId.value, { ...reportForm })
  ElMessage.success('报工成功')
  reportVisible.value = false
  await loadTasks()
  await load(pageNum.value)
}

async function createException() {
  if (!currentOrder.value) return
  if (!exceptionForm.description) {
    ElMessage.warning('异常描述必填')
    return
  }
  const ex: any = await exceptionApi.create({
    workOrderId: currentOrder.value.id, ...exceptionForm
  })
  currentExceptionId.value = ex.id
  await workOrderApi.hold(currentOrder.value.id, ex.id)
  ElMessage.success('异常已登记，工单已挂起')
  await load(pageNum.value)
  currentOrder.value = records.value.find(r => r.id === currentOrder.value?.id) || currentOrder.value
}

async function resolveAndResume() {
  if (!currentOrder.value || !currentExceptionId.value) return
  if (!resolution.value) {
    ElMessage.warning('处理结果必填')
    return
  }
  await exceptionApi.process(currentExceptionId.value)
  await exceptionApi.close(currentExceptionId.value, resolution.value)
  await workOrderApi.resume(currentOrder.value.id, currentExceptionId.value)
  ElMessage.success('异常已关闭，工单已恢复')
  resolution.value = ''
  currentExceptionId.value = null
  await load(pageNum.value)
  await loadTasks()
}

onMounted(async () => {
  await load()
  try {
    routings.value = await routingApi.list({ pageNum: 1, pageSize: 200 }) as unknown as any[]
  } catch { /* 路由加载失败不阻塞页面 */ }
})
</script>

<style scoped>
.toolbar { display: flex; align-items: center; margin-bottom: 12px; }
.pager { margin-top: 12px; justify-content: flex-end; }
.drawer-tip { margin-bottom: 12px; }
.variance-box { margin-bottom: 8px; }
.variance-tip { display: flex; gap: 12px; align-items: baseline; margin-bottom: 8px; font-size: 13px; }
.variance-tip .tip-sub { color: var(--el-text-color-secondary); }
.exception-box { margin-top: 20px; }
.hold-tip { display: flex; align-items: center; gap: 8px; color: #f56c6c; margin-top: 8px; }
.check-summary {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 10px;
}
.check-meta {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.check-meta.warn {
  color: var(--el-color-warning);
}
.check-table {
  margin-top: 6px;
}
.short-line {
  color: var(--el-color-danger);
  font-weight: 600;
}
</style>
