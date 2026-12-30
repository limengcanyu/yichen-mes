<template>
  <el-card>
    <div class="toolbar">
      <el-select v-model="filters.status" clearable placeholder="全部状态" style="width: 130px" @change="load(1)">
        <el-option label="可用" value="AVAILABLE" />
        <el-option label="已锁定" value="LOCKED" />
        <el-option label="已消耗" value="CONSUMED" />
        <el-option label="已过期" value="EXPIRED" />
        <el-option label="已停用" value="VOID" />
      </el-select>
      <el-select v-model="filters.erpBucket" clearable placeholder="全部 ERP 桶" style="width: 150px" @change="load(1)">
        <el-option label="ERP 有桶" value="YES" />
        <el-option label="ERP 无桶" value="NO" />
        <el-option label="未校验" value="UNKNOWN" />
      </el-select>
      <el-input v-model="filters.keyword" clearable placeholder="批次号 / 物料编码"
        style="width: 220px" @keyup.enter="load(1)" @clear="load(1)" />
      <el-button @click="load(1)">查询</el-button>
      <el-button :loading="verifyLoading" @click="verifyErp">与 ERP 核对</el-button>
      <el-button type="primary" @click="createVisible = true">新建批次</el-button>
      <el-button @click="produceVisible = true">产出成品</el-button>
      <el-button @click="consumeVisible = true">投料消耗</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="batchNo" label="批次号" min-width="180" />
      <el-table-column prop="materialCode" label="物料编码" min-width="110" />
      <el-table-column prop="batchType" label="类型" width="110">
        <template #default="{ row }">{{ typeLabel(row.batchType) }}</template>
      </el-table-column>
      <el-table-column prop="qty" label="数量" width="100" align="right" />
      <el-table-column prop="remainingQty" label="剩余" width="100" align="right" />
      <el-table-column prop="status" label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="statusType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="ERP 桶" width="130">
        <template #default="{ row }">
          <el-tooltip :content="bucketHint(row.erpBucket)" placement="top">
            <el-tag :type="bucketType(row.erpBucket)" size="small">{{ bucketLabel(row.erpBucket) }}</el-tag>
          </el-tooltip>
        </template>
      </el-table-column>
      <el-table-column prop="sourceOrderNo" label="来源单号" min-width="120" />
      <el-table-column label="操作" width="260" fixed="right" class-name="col-actions">
        <template #default="{ row }">
          <el-button link type="primary" @click="openTrace(row)">追溯</el-button>
          <el-button v-if="row.status === 'AVAILABLE'" link type="primary" @click="act(row, 'lock')">锁定</el-button>
          <el-button v-if="row.status === 'LOCKED'" link type="primary" @click="act(row, 'unlock')">解锁</el-button>
          <el-button v-if="row.status === 'AVAILABLE'" link type="warning" @click="act(row, 'expire')">过期</el-button>
          <el-button v-if="canVoid(row)" link type="danger" @click="openVoid(row)">停用</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-pagination class="pager" layout="total, prev, pager, next" :total="total"
      :page-size="pageSize" :current-page="pageNum" @current-change="load" />

    <!-- 新建批次 -->
    <el-dialog v-model="createVisible" title="新建批次" width="480px">
      <el-form :model="createForm" label-width="100px">
        <el-form-item label="物料编码" required><el-input v-model="createForm.materialCode" /></el-form-item>
        <el-form-item label="批次类型" required>
          <el-select v-model="createForm.batchType" style="width: 100%">
            <el-option label="来料" value="INCOMING" />
            <el-option label="在制品" value="PRODUCTION" />
            <el-option label="成品" value="PRODUCT" />
          </el-select>
        </el-form-item>
        <el-form-item label="数量" required>
          <el-input-number v-model="createForm.qty" :min="0.0001" :precision="4" style="width: 100%" />
        </el-form-item>
        <el-form-item label="来源单号"><el-input v-model="createForm.sourceOrderNo" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" @click="createBatch">创建</el-button>
      </template>
    </el-dialog>

    <!-- 产出成品 -->
    <el-dialog v-model="produceVisible" title="产出成品批次" width="480px">
      <el-form :model="produceForm" label-width="100px">
        <el-form-item label="物料编码" required><el-input v-model="produceForm.materialCode" /></el-form-item>
        <el-form-item label="产出数量" required>
          <el-input-number v-model="produceForm.qty" :min="0.0001" :precision="4" style="width: 100%" />
        </el-form-item>
        <el-form-item label="工单ID"><el-input v-model="produceForm.workOrderId"  placeholder="填 ID" /></el-form-item>
        <el-form-item label="投入批次">
          <el-select v-model="produceForm.inputBatchIds" multiple filterable style="width: 100%">
            <el-option v-for="b in allBatches" :key="b.id" :label="b.batchNo" :value="b.id" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="produceVisible = false">取消</el-button>
        <el-button type="primary" @click="produceBatch">产出</el-button>
      </template>
    </el-dialog>

    <!-- 投料消耗 -->
    <el-dialog v-model="consumeVisible" title="投料消耗" width="480px">
      <el-form :model="consumeForm" label-width="100px">
        <el-form-item label="批次" required>
          <el-select v-model="consumeForm.batchId" filterable style="width: 100%">
            <el-option v-for="b in allBatches" :key="b.id" :label="`${b.batchNo} (剩${b.remainingQty})`" :value="b.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="消耗数量" required>
          <el-input-number v-model="consumeForm.qty" :min="0.0001" :precision="4" style="width: 100%" />
        </el-form-item>
        <el-form-item label="工单ID"><el-input v-model="consumeForm.workOrderId"  placeholder="填 ID" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="consumeVisible = false">取消</el-button>
        <el-button type="primary" @click="consumeBatch">消耗</el-button>
      </template>
    </el-dialog>

    <!-- 停用批次（M123）：只对「本地手工建 + ERP 确认无此批号桶」开放 -->
    <el-dialog v-model="voidVisible" title="停用批次" width="520px">
      <el-alert type="warning" :closable="false" show-icon
        title="停用后该批次不再参与任何领料分配，账面余量清零并留一条谱系流水">
        <template #default>
          <div class="void-tip">
            ① 批次状态置为「已停用」；② 账面余量清零（这些量在 ERP 从未存在过）；
            ③ 写一条 VOID 谱系边留痕。差额本身仍在对账看板可见，不会被抹平。
          </div>
        </template>
      </el-alert>
      <el-form label-width="90px" style="margin-top: 12px">
        <el-form-item label="批次">
          <span class="void-batch">{{ voidTarget?.batchNo }}（{{ voidTarget?.materialCode }}，账面余量 {{ voidTarget?.remainingQty }}）</span>
        </el-form-item>
        <el-form-item label="停用原因" required>
          <el-input v-model="voidReason" type="textarea" :rows="3"
            placeholder="例如：ERP 无此批号桶，本地期初自造，已由 M122 撤销对应领料单" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="voidVisible = false">取消</el-button>
        <el-button type="danger" :loading="voidLoading" @click="confirmVoid">确认停用</el-button>
      </template>
    </el-dialog>

    <!-- 追溯抽屉 -->
    <el-drawer v-model="traceVisible" :title="`批次追溯 - ${currentBatch?.batchNo || ''}`" size="55%">
      <el-tabs v-model="traceTab">
        <el-tab-pane label="正向追溯（投入→产出）" name="forward">
          <div class="trace-chain">
            <div class="trace-root">{{ currentBatch?.batchNo }}</div>
            <div v-for="(item, i) in forward" :key="i" class="trace-item">
              <span class="arrow">↓</span>
              <span>{{ item.batchNo }} · {{ typeLabel(item.batchType) }} · {{ item.qty }}</span>
            </div>
            <el-empty v-if="!forward.length" description="无下游批次" :image-size="60" />
          </div>
        </el-tab-pane>
        <el-tab-pane label="反向追溯（产出→投入）" name="backward">
          <div class="trace-chain">
            <div class="trace-root">{{ currentBatch?.batchNo }}</div>
            <div v-for="(item, i) in backward" :key="i" class="trace-item">
              <span class="arrow">↓</span>
              <span>{{ item.batchNo }} · {{ typeLabel(item.batchType) }} · {{ item.qty }}</span>
            </div>
            <el-empty v-if="!backward.length" description="无上游批次" :image-size="60" />
          </div>
        </el-tab-pane>
        <el-tab-pane label="谱系图" name="graph">
          <div class="graph">
            <div v-for="node in graphNodes" :key="node.id" class="graph-node"
              :class="node.batchType?.toLowerCase()">
              <div class="node-title">{{ node.materialCode || node.batchNo }}</div>
              <div class="node-sub">{{ node.batchNo }}</div>
              <div class="node-sub">数量 {{ node.qty }} · {{ statusLabel(node.status) }}</div>
            </div>
            <div v-if="!graphNodes.length" class="graph-empty">暂无谱系关系</div>
          </div>
        </el-tab-pane>
      </el-tabs>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { batchApi, traceApi } from '@/api/trace'

interface Batch { id: string; batchNo: string; batchType: string; status: string; qty: number; remainingQty: number; [key: string]: any }

const records = ref<Batch[]>([])
const allBatches = ref<Batch[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const loading = ref(false)

const createVisible = ref(false)
const produceVisible = ref(false)
const consumeVisible = ref(false)
const filters = reactive({ status: '', erpBucket: '', keyword: '' })
const verifyLoading = ref(false)
const voidVisible = ref(false)
const voidLoading = ref(false)
const voidReason = ref('')
const voidTarget = ref<Batch | null>(null)
const createForm = reactive({ materialCode: '', batchType: 'INCOMING', qty: 1, sourceOrderNo: '' })
const produceForm = reactive({ materialCode: '', qty: 1, workOrderId: null as number | null, inputBatchIds: [] as number[] })
const consumeForm = reactive({ batchId: null as number | null, qty: 1, workOrderId: null as number | null })

const traceVisible = ref(false)
const currentBatch = ref<Batch | null>(null)
const traceTab = ref('forward')
const forward = ref<any[]>([])
const backward = ref<any[]>([])
const graphNodes = ref<any[]>([])

const typeLabel = (t: string) => ({ INCOMING: '来料', PRODUCTION: '在制品', PRODUCT: '成品' }[t] || t)
const statusLabel = (s: string) => ({ AVAILABLE: '可用', LOCKED: '已锁定', CONSUMED: '已消耗', EXPIRED: '已过期', VOID: '已停用' }[s] || s)
const statusType = (s: string) => ({ AVAILABLE: 'success', LOCKED: 'warning', CONSUMED: 'info', EXPIRED: 'danger', VOID: 'danger' }[s] || 'info') as any

/** ERP 桶标记（M123）：YES 真有桶 / NO ERP 里没有这个批号 / UNKNOWN 还没校验过 */
const bucketLabel = (b: string) => ({ YES: 'ERP 有桶', NO: 'ERP 无桶', UNKNOWN: '未校验' }[b] || '未校验')
const bucketType = (b: string) => ({ YES: 'success', NO: 'danger', UNKNOWN: 'info' }[b] || 'info') as any
const bucketHint = (b: string) => ({
  YES: 'ERP 有同名批次桶，发料时按批号精确出库',
  NO: 'ERP 里没有这个批号（本地自造），发料必报库存不足，应停用',
  UNKNOWN: '还没和 ERP 核对过；发起一次领料/选批后会自动打标'
}[b] || '还没和 ERP 核对过')

/** 只有「本地手工建 + ERP 确认无桶 + 还没停用」的批次能停用（与后端守卫一致） */
const canVoid = (row: Batch) => row.source !== 'ERP' && row.erpBucket === 'NO' && row.status !== 'VOID'

/**
 * 与 ERP 核对：对当前页涉及的物料逐个打一次 ERP 批次接口。
 * 核对结果不做二次加工——标记由后端落库，这里只负责提示「哪些批号在 ERP 没有桶」。
 */
async function verifyErp() {
  const materialIds = Array.from(new Set(records.value.map((b: Batch) => b.materialId).filter(Boolean)))
  if (!materialIds.length) return ElMessage.warning('当前页没有可核对的物料')
  verifyLoading.value = true
  try {
    const noBucket: string[] = []
    let checked = 0
    for (const mid of materialIds) {
      const res: any = await batchApi.verifyErp(String(mid))
      if (res?.queried) checked++
      if (Array.isArray(res?.noBucketBatchNos)) noBucket.push(...res.noBucketBatchNos)
    }
    await load(pageNum.value)
    if (noBucket.length) {
      ElMessage.warning(`已核对 ${checked} 个物料：${noBucket.length} 个批号在 ERP 无桶（${noBucket.join('、')}），可停用`)
    } else {
      ElMessage.success(`已核对 ${checked} 个物料，未发现 ERP 无桶的批次`)
    }
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    verifyLoading.value = false
  }
}

function openVoid(row: Batch) {
  voidTarget.value = row
  voidReason.value = ''
  voidVisible.value = true
}

async function confirmVoid() {
  if (!voidTarget.value) return
  if (!voidReason.value.trim()) return ElMessage.warning('请填写停用原因')
  voidLoading.value = true
  try {
    const res: any = await batchApi.voidBatch(voidTarget.value.id, voidReason.value.trim())
    ElMessage.success(`已停用 ${res?.batchNo || ''}，清零 ${res?.clearedQty ?? 0}`)
    voidVisible.value = false
    await load(pageNum.value)
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    voidLoading.value = false
  }
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data: any = await batchApi.list({
      pageNum: pageNum.value, pageSize,
      status: filters.status || undefined,
      erpBucket: filters.erpBucket || undefined,
      keyword: filters.keyword || undefined
    })
    records.value = data.records as Batch[]
    total.value = Number(data.total)
    allBatches.value = records.value.filter(b => b.status === 'AVAILABLE' || b.status === 'LOCKED')
  } catch { /* 请求拦截器已统一提示错误，这里只负责复位状态 */ 
  } finally {
    loading.value = false
  }
}

async function act(row: Batch, action: string) {
  await ElMessageBox.confirm(`确认${action === 'lock' ? '锁定' : action === 'unlock' ? '解锁' : '过期'}批次 ${row.batchNo}？`, '提示', { type: 'warning' })
  await (batchApi as any)[action](row.id)
  ElMessage.success('操作成功')
  await load(pageNum.value)
}

async function createBatch() {
  if (!createForm.materialCode || !createForm.qty) {
    ElMessage.warning('物料编码和数量必填')
    return
  }
  await batchApi.create({ ...createForm })
  ElMessage.success('批次已创建')
  createVisible.value = false
  await load(pageNum.value)
}

async function produceBatch() {
  if (!produceForm.materialCode || !produceForm.qty) {
    ElMessage.warning('物料编码和数量必填')
    return
  }
  await batchApi.produce({ ...produceForm })
  ElMessage.success('成品批次已产出')
  produceVisible.value = false
  await load(pageNum.value)
}

async function consumeBatch() {
  if (!consumeForm.batchId || !consumeForm.qty) {
    ElMessage.warning('批次和数量必填')
    return
  }
  await batchApi.consume({ ...consumeForm })
  ElMessage.success('投料消耗成功')
  consumeVisible.value = false
  await load(pageNum.value)
}

async function openTrace(row: Batch) {
  currentBatch.value = row
  traceVisible.value = true
  traceTab.value = 'forward'
  await Promise.all([loadForward(), loadBackward(), loadGraph()])
}

async function loadForward() {
  if (!currentBatch.value) return
  forward.value = await traceApi.forward(currentBatch.value.id) as unknown as any[]
}
async function loadBackward() {
  if (!currentBatch.value) return
  backward.value = await traceApi.backward(currentBatch.value.id) as unknown as any[]
}
async function loadGraph() {
  if (!currentBatch.value) return
  const g: any = await traceApi.graph(currentBatch.value.id)
  graphNodes.value = (g.nodes || []) as any[]
}

onMounted(() => load())
</script>

<style scoped>
.toolbar { display: flex; gap: 8px; margin-bottom: 12px; }
.pager { margin-top: 12px; justify-content: flex-end; }
.trace-chain { background: #fafafa; border-radius: 6px; padding: 16px; }
.trace-root { font-weight: 600; padding: 8px 12px; background: #409eff; color: #fff; border-radius: 4px; display: inline-block; }
.trace-item { margin: 8px 0 0 12px; display: flex; align-items: center; gap: 10px; }
.arrow { color: #409eff; font-weight: bold; }
.graph { display: flex; flex-wrap: wrap; gap: 12px; padding: 12px; }
.graph-node { border: 1px solid #dcdfe6; border-radius: 6px; padding: 12px; min-width: 160px; background: #fff; }
.graph-node.product { border-color: #67c23a; background: #f0f9eb; }
.graph-node.incoming { border-color: #409eff; background: #ecf5ff; }
.node-title { font-weight: 600; margin-bottom: 6px; }
.node-sub { font-size: 12px; color: #606266; }
.graph-empty { color: #909399; }
.void-tip { font-size: 13px; line-height: 1.7; }
.void-batch { font-weight: 600; }
</style>
