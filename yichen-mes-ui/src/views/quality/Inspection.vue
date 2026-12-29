<template>
  <el-card>
    <el-tabs v-model="tab">
      <el-tab-pane label="检验单" name="orders">
        <div class="toolbar">
          <el-button type="primary" @click="openCreate">新建检验单</el-button>
        </div>
        <el-table :data="orders" v-loading="loading" border>
          <el-table-column prop="docNo" label="检验单号" min-width="160" />
          <el-table-column prop="inspectionType" label="类型" width="100">
            <template #default="{ row }">{{ typeLabel(row.inspectionType) }}</template>
          </el-table-column>
          <el-table-column prop="batchNo" label="受检批次" min-width="120" />
          <el-table-column prop="sampleQty" label="抽样数" width="80" align="right" />
          <el-table-column prop="result" label="判定" width="90">
            <template #default="{ row }">
              <el-tag v-if="row.result" :type="resultType(row.result)" size="small">{{ resultLabel(row.result) }}</el-tag>
              <span v-else>—</span>
            </template>
          </el-table-column>
          <el-table-column prop="status" label="状态" width="100">
            <template #default="{ row }">
              <el-tag :type="orderStatusType(row.status)" size="small">{{ orderStatusLabel(row.status) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="330" fixed="right" class-name="col-actions">
            <template #default="{ row }">
              <el-button v-if="row.status === 'CREATED'" link type="primary" @click="act(row, 'start')">开始</el-button>
              <el-button v-if="row.status === 'IN_PROGRESS'" link type="primary" @click="openItems(row)">检验项</el-button>
              <el-button v-if="row.status === 'IN_PROGRESS'" link type="primary" @click="openJudge(row)">判定</el-button>
              <el-button v-if="row.status === 'COMPLETED'" link type="primary" @click="confirmOrder(row)">确认</el-button>
              <el-button v-if="row.status === 'CONFIRMED' && ['FAIL','CONCESSION'].includes(row.result)" link type="warning" @click="act(row, 'reinspect')">复检</el-button>
            </template>
          </el-table-column>
        </el-table>
        <el-pagination class="pager" layout="total, prev, pager, next" :total="orderTotal"
          :page-size="pageSize" :current-page="pageNum" @current-change="loadOrders" />
      </el-tab-pane>

      <el-tab-pane label="不合格品 NCR" name="ncr">
        <el-table :data="ncrs" v-loading="ncrLoading" border>
          <el-table-column prop="docNo" label="NCR单号" min-width="150" />
          <el-table-column prop="defectCode" label="缺陷代码" min-width="120" />
          <el-table-column prop="qty" label="数量" width="80" align="right" />
          <el-table-column prop="disposition" label="处置" width="110">
            <template #default="{ row }">{{ dispositionLabel(row.disposition) }}</template>
          </el-table-column>
          <el-table-column prop="status" label="状态" width="100">
            <template #default="{ row }">
              <el-tag :type="ncrStatusType(row.status)" size="small">{{ ncrStatusLabel(row.status) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="340" fixed="right" class-name="col-actions">
            <template #default="{ row }">
              <el-button v-if="row.status === 'OPEN'" link type="primary" @click="ncrAct(row, 'review')">提交评审</el-button>
              <el-button v-if="row.status === 'REVIEWING'" link type="primary" @click="openProcess(row)">评审通过</el-button>
              <el-button v-if="row.status === 'REVIEWING'" link type="warning" @click="openReject(row)">退回</el-button>
              <el-button v-if="row.status === 'PROCESSING' && row.disposition === 'REWORK'" link type="primary" @click="openLinkReinspect(row)">关联复检</el-button>
              <el-button v-if="row.status === 'PROCESSING'" link type="success" @click="closeNcr(row)">关闭</el-button>
            </template>
          </el-table-column>
        </el-table>
        <el-pagination class="pager" layout="total, prev, pager, next" :total="ncrTotal"
          :page-size="pageSize" :current-page="ncrPageNum" @current-change="loadNcrs" />
      </el-tab-pane>
    </el-tabs>

    <!-- 新建检验单 -->
    <el-dialog v-model="createVisible" title="新建检验单" width="480px">
      <el-form :model="createForm" label-width="100px">
        <el-form-item label="检验计划" required>
          <el-select v-model="createForm.planId" filterable style="width: 100%">
            <el-option v-for="p in plans" :key="p.id" :label="`${p.code} ${p.name}`" :value="p.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="工单ID"><el-input v-model="createForm.workOrderId"  placeholder="填 ID" /></el-form-item>
        <el-form-item label="工序任务ID"><el-input v-model="createForm.operationTaskId"  placeholder="填 ID" /></el-form-item>
        <el-form-item label="受检批次"><el-input v-model="createForm.batchNo" /></el-form-item>
        <el-form-item label="抽样数" required>
          <el-input-number v-model="createForm.sampleQty" :min="0.0001" :precision="4" style="width: 100%" />
        </el-form-item>
        <el-form-item label="检验员ID"><el-input v-model="createForm.inspectorId"  placeholder="填 ID" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" @click="createOrder">创建</el-button>
      </template>
    </el-dialog>

    <!-- 检验项抽屉 -->
    <el-drawer v-model="itemsVisible" :title="`检验项 - ${currentOrder?.docNo || ''}`" size="55%">
      <div class="toolbar">
        <el-button type="primary" @click="addItemRow">添加检验项</el-button>
        <el-button type="success" @click="saveItems">保存全部</el-button>
      </div>
      <div v-for="(item, i) in draftItems" :key="i" class="item-row">
        <el-input v-model="item.itemName" placeholder="检验项名称" style="width: 140px" />
        <el-input v-model="item.spec" placeholder="规格" style="width: 130px" />
        <el-input v-model="item.measuredValue" placeholder="实测值" style="width: 110px" />
        <el-select v-model="item.judgement" style="width: 90px">
          <el-option label="OK" value="OK" />
          <el-option label="NG" value="NG" />
          <el-option label="跳过" value="SKIP" />
        </el-select>
        <el-button link type="danger" @click="draftItems.splice(i, 1)">删除</el-button>
      </div>
      <el-empty v-if="!draftItems.length" description="暂无检验项" :image-size="60" />
    </el-drawer>

    <!-- 判定 -->
    <el-dialog v-model="judgeVisible" title="检验判定" width="420px">
      <el-form :model="judgeForm" label-width="110px">
        <el-form-item label="判定结果">
          <el-select v-model="judgeForm.result" style="width: 100%">
            <el-option label="合格 PASS" value="PASS" />
            <el-option label="不合格 FAIL" value="FAIL" />
            <el-option label="让步接收" value="CONCESSION" />
          </el-select>
        </el-form-item>
        <template v-if="judgeForm.result === 'CONCESSION'">
          <el-form-item label="审批人ID"><el-input v-model="judgeForm.concessionApproverId"  placeholder="填 ID" /></el-form-item>
          <el-form-item label="让步原因"><el-input v-model="judgeForm.concessionReason" /></el-form-item>
        </template>
      </el-form>
      <template #footer>
        <el-button @click="judgeVisible = false">取消</el-button>
        <el-button type="primary" @click="submitJudge">判定</el-button>
      </template>
    </el-dialog>

    <!-- NCR 处置/驳回/关联复检 -->
    <el-dialog v-model="ncrVisible" :title="ncrDialogTitle" width="420px">
      <el-form :model="ncrForm" label-width="100px">
        <template v-if="ncrDialog === 'process'">
          <el-form-item label="处置方式">
            <el-select v-model="ncrForm.disposition" style="width: 100%">
              <el-option label="返工 REWORK" value="REWORK" />
              <el-option label="返修 REPAIR" value="REPAIR" />
              <el-option label="报废 SCRAP" value="SCRAP" />
              <el-option label="让步接收" value="CONCESSION" />
              <el-option label="退供应商" value="RETURN_SUPPLIER" />
            </el-select>
          </el-form-item>
          <el-form-item label="评审人ID"><el-input v-model="ncrForm.reviewerId" /></el-form-item>
        </template>
        <el-form-item v-else-if="ncrDialog === 'reject'" label="退回意见">
          <el-input v-model="ncrForm.opinion" type="textarea" />
        </el-form-item>
        <el-form-item v-else-if="ncrDialog === 'reinspect'" label="复检单ID">
          <el-input v-model="ncrForm.inspectionOrderId"  placeholder="填 ID" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="ncrDialog = ''">取消</el-button>
        <el-button type="primary" @click="submitNcrDialog">确定</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { inspectionApi, ncrApi } from '@/api/quality'

interface Order { id: string; docNo: string; status: string; result?: string; [key: string]: any }
interface Ncr { id: string; docNo: string; status: string; disposition?: string; [key: string]: any }

const tab = ref('orders')
const loading = ref(false)
const orders = ref<Order[]>([])
const orderTotal = ref(0)
const pageNum = ref(1)
const pageSize = 20

const ncrLoading = ref(false)
const ncrs = ref<Ncr[]>([])
const ncrTotal = ref(0)
const ncrPageNum = ref(1)

const plans = ref<any[]>([])
const createVisible = ref(false)
const createForm = reactive<any>({ planId: null, workOrderId: null, operationTaskId: null, batchNo: '', sampleQty: 1, inspectorId: null })

const itemsVisible = ref(false)
const currentOrder = ref<Order | null>(null)
const draftItems = ref<any[]>([])

const judgeVisible = ref(false)
const judgeForm = reactive<any>({ result: 'PASS', concessionApproverId: null, concessionReason: '' })

const ncrDialog = ref('')
/** el-dialog 的 v-model 必须是布尔；ncrDialog 是 ''/process/reject/reinspect 模式串，
 *  直接绑定会让初始空串被当成“打开”，渲染出无标题无内容的空弹窗，故用计算属性收口 */
const ncrVisible = computed({
  get: () => ncrDialog.value !== '',
  set: (visible: boolean) => { if (!visible) ncrDialog.value = '' }
})
const ncrDialogTitle = ref('')
const currentNcr = ref<Ncr | null>(null)
const ncrForm = reactive<any>({ disposition: 'REWORK', reviewerId: '', opinion: '', inspectionOrderId: null })

const typeLabel = (t: string) => ({ FIRST: '首检', PATROL: '巡检', FINAL: '终检', INCOMING: '来料检', OUTGOING: '入库检' }[t] || t)
const resultLabel = (r: string) => ({ PASS: '合格', FAIL: '不合格', CONCESSION: '让步' }[r] || r)
const resultType = (r: string) => ({ PASS: 'success', FAIL: 'danger', CONCESSION: 'warning' }[r] || 'info') as any
const orderStatusLabel = (s: string) => ({ CREATED: '待开始', IN_PROGRESS: '检验中', COMPLETED: '待确认', CONFIRMED: '已确认', REINSPECTING: '复检中' }[s] || s)
const orderStatusType = (s: string) => ({ CREATED: 'info', IN_PROGRESS: 'primary', COMPLETED: 'warning', CONFIRMED: 'success', REINSPECTING: 'danger' }[s] || 'info') as any
const ncrStatusLabel = (s: string) => ({ OPEN: '待评审', REVIEWING: '评审中', PROCESSING: '处理中', CLOSED: '已关闭' }[s] || s)
const ncrStatusType = (s: string) => ({ OPEN: 'danger', REVIEWING: 'warning', PROCESSING: 'primary', CLOSED: 'success' }[s] || 'info') as any
const dispositionLabel = (d?: string) => ({ REWORK: '返工', REPAIR: '返修', SCRAP: '报废', CONCESSION: '让步接收', RETURN_SUPPLIER: '退供应商' }[d || ''] || d || '—')

async function loadOrders(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data: any = await inspectionApi.orders({ pageNum: pageNum.value, pageSize })
    orders.value = data.records as Order[]
    orderTotal.value = Number(data.total)
  } catch { /* 请求拦截器已统一提示 */ } finally { loading.value = false }
}

async function loadNcrs(page = 1) {
  ncrPageNum.value = page
  ncrLoading.value = true
  try {
    const data: any = await ncrApi.list({ pageNum: page, pageSize })
    ncrs.value = data.records as Ncr[]
    ncrTotal.value = Number(data.total)
  } finally { ncrLoading.value = false }
}

async function act(row: Order, action: string) {
  if (action === 'reinspect') {
    await ElMessageBox.confirm('确认发起复检？', '提示', { type: 'warning' })
    await inspectionApi.reinspect(row.id)
    ElMessage.success('复检单已创建')
  } else {
    await inspectionApi.start(row.id)
    ElMessage.success('检验已开始')
  }
  await loadOrders(pageNum.value)
}

function openCreate() {
  Object.assign(createForm, { planId: null, workOrderId: null, operationTaskId: null, batchNo: '', sampleQty: 1, inspectorId: null })
  createVisible.value = true
}

async function createOrder() {
  if (!createForm.planId || !createForm.sampleQty) {
    ElMessage.warning('检验计划和抽样数必填')
    return
  }
  const params: any = { planId: createForm.planId, sampleQty: createForm.sampleQty }
  if (createForm.workOrderId) params.workOrderId = createForm.workOrderId
  if (createForm.operationTaskId) params.operationTaskId = createForm.operationTaskId
  if (createForm.batchNo) params.batchNo = createForm.batchNo
  if (createForm.inspectorId) params.inspectorId = createForm.inspectorId
  await inspectionApi.create(params)
  ElMessage.success('检验单已创建')
  createVisible.value = false
  await loadOrders(pageNum.value)
}

async function openItems(row: Order) {
  currentOrder.value = row
  const existing: any[] = await inspectionApi.items(row.id) as unknown as any[]
  draftItems.value = existing.length ? existing.map(i => ({ ...i })) : []
  itemsVisible.value = true
}

function addItemRow() {
  draftItems.value.push({ itemName: '', spec: '', measuredValue: '', judgement: 'OK' })
}

async function saveItems() {
  if (!currentOrder.value || !draftItems.value.length) {
    ElMessage.warning('至少添加一个检验项')
    return
  }
  await inspectionApi.recordItems(currentOrder.value.id, draftItems.value)
  ElMessage.success('检验项已保存')
  itemsVisible.value = false
}

function openJudge(row: Order) {
  currentOrder.value = row
  Object.assign(judgeForm, { result: 'PASS', concessionApproverId: null, concessionReason: '' })
  judgeVisible.value = true
}

async function submitJudge() {
  if (!currentOrder.value) return
  const data: any = { result: judgeForm.result }
  if (judgeForm.result === 'CONCESSION') {
    data.concessionApproverId = judgeForm.concessionApproverId
    data.concessionReason = judgeForm.concessionReason
  }
  await inspectionApi.judge(currentOrder.value.id, data)
  ElMessage.success('检验判定已提交')
  judgeVisible.value = false
  await loadOrders(pageNum.value)
}

async function confirmOrder(row: Order) {
  await ElMessageBox.confirm('确认检验结果？确认后不可修改。', '提示', { type: 'warning' })
  await inspectionApi.confirm(row.id)
  ElMessage.success('检验单已确认')
  await loadOrders(pageNum.value)
  await loadNcrs()
}

async function ncrAct(row: Ncr, action: string) {
  await ElMessageBox.confirm(`确认${action === 'review' ? '提交评审' : ''}？`, '提示', { type: 'warning' })
  await ncrApi.review(row.id)
  ElMessage.success('已提交评审')
  await loadNcrs()
}

function openProcess(row: Ncr) {
  currentNcr.value = row
  Object.assign(ncrForm, { disposition: 'REWORK', reviewerId: '' })
  ncrDialog.value = 'process'
  ncrDialogTitle.value = '评审通过 - 设置处置'
}

function openReject(row: Ncr) {
  currentNcr.value = row
  Object.assign(ncrForm, { opinion: '' })
  ncrDialog.value = 'reject'
  ncrDialogTitle.value = '退回补充'
}

function openLinkReinspect(row: Ncr) {
  currentNcr.value = row
  Object.assign(ncrForm, { inspectionOrderId: null })
  ncrDialog.value = 'reinspect'
  ncrDialogTitle.value = '关联复检单'
}

async function submitNcrDialog() {
  if (!currentNcr.value) return
  if (ncrDialog.value === 'process') {
    await ncrApi.process(currentNcr.value.id, ncrForm.disposition, ncrForm.reviewerId || undefined)
  } else if (ncrDialog.value === 'reject') {
    await ncrApi.reject(currentNcr.value.id, ncrForm.opinion)
  } else if (ncrDialog.value === 'reinspect') {
    await ncrApi.linkReinspection(currentNcr.value.id, ncrForm.inspectionOrderId)
  }
  ElMessage.success('操作成功')
  ncrDialog.value = ''
  await loadNcrs()
}

async function closeNcr(row: Ncr) {
  await ElMessageBox.confirm('确认关闭 NCR？', '提示', { type: 'warning' })
  await ncrApi.close(row.id, '处置完成')
  ElMessage.success('NCR 已关闭')
  await loadNcrs()
}

onMounted(async () => {
  await Promise.all([loadOrders(), loadNcrs()])
  try { plans.value = await inspectionApi.plans({ pageNum: 1, pageSize: 200 }) as unknown as any[] } catch { /* ignore */ }
})
</script>

<style scoped>
.toolbar { display: flex; gap: 8px; margin-bottom: 12px; }
.pager { margin-top: 12px; justify-content: flex-end; }
.item-row { display: flex; gap: 8px; align-items: center; margin-bottom: 8px; }
</style>
