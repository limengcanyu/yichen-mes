<template>
  <div class="pda">
    <header class="pda-head">
      <div class="brand">易宸 MES · 工位端</div>
      <div class="who">{{ userStore.realName || '作业员' }}</div>
    </header>

    <nav class="pda-tabs">
      <button v-for="t in tabs" :key="t.key" :class="['tab', { active: active === t.key }]" @click="active = t.key">
        {{ t.label }}
      </button>
    </nav>

    <!-- 扫码追溯 -->
    <section v-show="active === 'trace'" class="pda-body">
      <div class="scan-row">
        <input v-model="batchNo" class="scan-input" placeholder="扫描或输入批次号，如 RM-STEEL-40CR-..." @keyup.enter="doTrace" />
        <button class="primary" :disabled="tracing" @click="doTrace">{{ tracing ? '查询中' : '追溯' }}</button>
      </div>
      <div v-if="tracedBatch" class="card">
        <div class="card-title">
          <span>{{ tracedBatch.batchNo }}</span>
          <span :class="['badge', badgeClass(tracedBatch.status)]">{{ statusText(tracedBatch.status) }}</span>
        </div>
        <div class="kv"><span>物料</span><b>{{ tracedBatch.materialCode }}</b></div>
        <div class="kv"><span>类型</span><b>{{ batchTypeText(tracedBatch.batchType) }}</b></div>
        <div class="kv"><span>数量 / 剩余</span><b>{{ tracedBatch.qty }} / {{ tracedBatch.remainingQty }}</b></div>
        <div class="kv"><span>来源单号</span><b>{{ tracedBatch.sourceOrderNo || '—' }}</b></div>
      </div>
      <div v-if="traceNodes.length" class="card">
        <div class="card-title"><span>谱系链路</span><span class="hint">{{ traceDirection === 'forward' ? '正向·流向' : '反向·来源' }}</span></div>
        <div class="chain">
          <div v-for="(n, i) in traceNodes" :key="i" class="chain-node">
            <span class="dot"></span>
            <span class="chain-no">{{ n.batchNo || n.materialCode || ('批次 ' + n.batchId) }}</span>
            <span class="chain-qty">{{ n.qty || '' }}</span>
          </div>
        </div>
      </div>
      <div class="dir-row">
        <button :class="['ghost', { on: traceDirection === 'backward' }]" @click="switchDir('backward')">查来源</button>
        <button :class="['ghost', { on: traceDirection === 'forward' }]" @click="switchDir('forward')">查流向</button>
      </div>
      <p v-if="traceMsg" class="msg">{{ traceMsg }}</p>
    </section>

    <!-- 待办任务 -->
    <section v-show="active === 'tasks'" class="pda-body">
      <div class="section-head">
        <span>待办工序（已派工 / 执行中）</span>
        <button class="ghost sm" @click="loadTasks">刷新</button>
      </div>
      <div v-if="!tasks.length" class="empty">暂无待办任务</div>
      <div v-for="t in tasks" :key="t.id" class="card task-card" @click="openTask(t)">
        <div class="card-title">
          <span>#{{ t.seq }} {{ opName(t) }}</span>
          <span :class="['badge', taskBadge(t.status)]">{{ taskStatusText(t.status) }}</span>
        </div>
        <div class="kv"><span>工单</span><b>{{ orderNo(t.workOrderId) }}</b></div>
        <div class="kv"><span>计划 / 合格 / 报废</span><b>{{ t.planQty }} / {{ t.qualifiedQty }} / {{ t.scrapQty }}</b></div>
        <div class="task-actions" @click.stop>
          <button v-if="t.status === 'DISPATCHED'" class="primary sm" @click="act(t, 'start')">开工</button>
          <button v-if="t.status === 'IN_PROGRESS'" class="primary sm" @click="openReport(t)">报工</button>
          <button v-if="t.status === 'IN_PROGRESS'" class="ghost sm" @click="act(t, 'complete')">完工</button>
        </div>
      </div>
    </section>

    <!-- 报工弹层 -->
    <div v-if="reportTask" class="sheet-mask" @click.self="reportTask = null">
      <div class="sheet">
        <div class="sheet-title">报工 · {{ opName(reportTask) }}</div>
        <label>合格数量</label>
        <input v-model.number="reportForm.qualifiedQty" type="number" min="0" step="0.0001" class="form-input" />
        <label>报废数量</label>
        <input v-model.number="reportForm.scrapQty" type="number" min="0" step="0.0001" class="form-input" />
        <label>工时（分钟）</label>
        <input v-model.number="reportForm.workMinutes" type="number" min="0" class="form-input" />
        <div class="sheet-actions">
          <button class="ghost" @click="reportTask = null">取消</button>
          <button class="primary" :disabled="reporting" @click="submitReport">{{ reporting ? '提交中' : '确认报工' }}</button>
        </div>
      </div>
    </div>

    <footer class="pda-foot">易宸 MES · 让每一张工单都有迹可循</footer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { taskApi, workOrderApi } from '@/api/execution'
import { batchApi, traceApi } from '@/api/trace'
import { operationApi } from '@/api/base'
import { useUserStore } from '@/store/user'

const userStore = useUserStore()
const tabs = [
  { key: 'trace', label: '扫码追溯' },
  { key: 'tasks', label: '待办任务' }
]
const active = ref('trace')

// —— 追溯 ——
const batchNo = ref('')
const tracing = ref(false)
const tracedBatch = ref<any>(null)
const traceNodes = ref<any[]>([])
const traceMsg = ref('')
const traceDirection = ref<'forward' | 'backward'>('backward')

async function doTrace() {
  if (!batchNo.value.trim()) { ElMessage.warning('请输入批次号'); return }
  tracing.value = true
  traceMsg.value = ''
  try {
    const b: any = await batchApi.getByNo(batchNo.value.trim())
    tracedBatch.value = b
    await loadTrace()
  } catch {
    tracedBatch.value = null
    traceNodes.value = []
    traceMsg.value = '未找到该批次'
  } finally {
    tracing.value = false
  }
}

async function loadTrace() {
  if (!tracedBatch.value) return
  const data: any = await (traceDirection.value === 'forward'
    ? traceApi.forward(tracedBatch.value.id)
    : traceApi.backward(tracedBatch.value.id))
  traceNodes.value = Array.isArray(data) ? data : []
  if (!traceNodes.value.length) traceMsg.value = '该批次暂无上下游谱系记录'
}

function switchDir(dir: 'forward' | 'backward') {
  traceDirection.value = dir
  if (tracedBatch.value) loadTrace()
}

const badgeClass = (s: string) => ({ AVAILABLE: 'ok', LOCKED: 'warn', CONSUMED: 'info', EXPIRED: 'off' }[s] || 'info')
const statusText = (s: string) => ({ AVAILABLE: '可用', LOCKED: '已锁定', CONSUMED: '已消耗', EXPIRED: '已过期' }[s] || s)
const batchTypeText = (t: string) => ({ INCOMING: '来料', PRODUCTION: '在制', PRODUCT: '成品' }[t] || t)

// —— 待办任务 ——
const tasks = ref<any[]>([])
const orders = ref<Record<number, any>>({})
const opNames = ref<Record<number, string>>({})

async function loadTasks() {
  const page: any = await workOrderApi.list({ pageNum: 1, pageSize: 100 })
  const list = page.records || []
  orders.value = Object.fromEntries(list.map((o: any) => [o.id, o]))
  const all: any[] = []
  for (const o of list) {
    if (!['RELEASED', 'IN_PROGRESS', 'ON_HOLD'].includes(o.status)) continue
    const ts: any[] = (await workOrderApi.tasks(o.id)) as any
    all.push(...ts.filter(t => ['DISPATCHED', 'IN_PROGRESS'].includes(t.status)))
  }
  tasks.value = all
  // 工序名称
  for (const t of all) {
    if (!opNames.value[t.operationId]) {
      const op: any = await operationApi.get(t.operationId).catch(() => null)
      if (op) opNames.value[t.operationId] = op.name
    }
  }
}

const opName = (t: any) => opNames.value[t.operationId] || `工序 ${t.seq}`
const orderNo = (oid: number) => orders.value[oid]?.docNo || `#${oid}`
const taskBadge = (s: string) => (s === 'IN_PROGRESS' ? 'warn' : 'ok')
const taskStatusText = (s: string) => (s === 'IN_PROGRESS' ? '执行中' : '已派工')

function openTask(t: any) { if (t.status === 'IN_PROGRESS') openReport(t) }
async function act(t: any, action: 'start' | 'complete') {
  try {
    if (action === 'start') await taskApi.start(t.id)
    else await taskApi.complete(t.id)
    ElMessage.success(action === 'start' ? '已开工' : '已完工')
    await loadTasks()
  } catch { /* 拦截器已提示 */ }
}

const reportTask = ref<any>(null)
const reporting = ref(false)
const reportForm = reactive({ qualifiedQty: 0, scrapQty: 0, workMinutes: 0 })
function openReport(t: any) {
  reportTask.value = t
  const remain = Number(t.planQty) - Number(t.qualifiedQty) - Number(t.scrapQty)
  reportForm.qualifiedQty = remain > 0 ? remain : 0
  reportForm.scrapQty = 0
  reportForm.workMinutes = 0
}
async function submitReport() {
  if (!reportTask.value) return
  reporting.value = true
  try {
    await taskApi.report(reportTask.value.id, {
      qualifiedQty: reportForm.qualifiedQty,
      scrapQty: reportForm.scrapQty,
      workMinutes: reportForm.workMinutes,
      clientRef: 'pda-' + reportTask.value.id + '-' + Date.now()
    })
    ElMessage.success('报工成功')
    reportTask.value = null
    await loadTasks()
  } catch { /* 拦截器已提示 */ } finally {
    reporting.value = false
  }
}

onMounted(() => { loadTasks() })
</script>

<style scoped>
.pda { max-width: 480px; margin: 0 auto; min-height: 100vh; background: #f5f6f8; display: flex; flex-direction: column; font-family: -apple-system, "PingFang SC", "Microsoft YaHei", sans-serif; }
.pda-head { background: #1b2a4a; color: #fff; padding: 14px 16px; display: flex; justify-content: space-between; align-items: center; }
.brand { font-size: 17px; font-weight: 600; }
.who { font-size: 13px; opacity: .85; }
.pda-tabs { display: flex; background: #fff; border-bottom: 1px solid #e8e8e8; position: sticky; top: 0; z-index: 5; }
.tab { flex: 1; padding: 13px 0; border: none; background: transparent; font-size: 15px; color: #666; border-bottom: 2px solid transparent; }
.tab.active { color: #1b2a4a; font-weight: 600; border-bottom-color: #409eff; }
.pda-body { flex: 1; padding: 14px; }
.scan-row { display: flex; gap: 8px; }
.scan-input { flex: 1; min-width: 0; padding: 10px 12px; border: 1px solid #dcdfe6; border-radius: 6px; font-size: 14px; }
.card { background: #fff; border-radius: 8px; padding: 14px; margin-top: 12px; box-shadow: 0 1px 4px rgba(0,0,0,.04); }
.card-title { display: flex; justify-content: space-between; align-items: center; font-weight: 600; font-size: 15px; margin-bottom: 8px; }
.kv { display: flex; justify-content: space-between; font-size: 13px; padding: 5px 0; color: #606266; }
.kv b { color: #303133; font-weight: 500; }
.badge { font-size: 12px; padding: 2px 8px; border-radius: 10px; font-weight: 500; }
.badge.ok { background: #e8f7ee; color: #18a058; }
.badge.warn { background: #fff4e0; color: #e8833a; }
.badge.info { background: #eaf1ff; color: #409eff; }
.badge.off { background: #f0f0f0; color: #999; }
.chain { margin-top: 6px; }
.chain-node { display: flex; align-items: center; gap: 8px; padding: 6px 0; font-size: 13px; }
.chain-node .dot { width: 8px; height: 8px; border-radius: 50%; background: #409eff; flex: none; }
.chain-no { flex: 1; color: #303133; }
.chain-qty { color: #909399; }
.hint { font-size: 12px; color: #909399; font-weight: 400; }
.dir-row { display: flex; gap: 8px; margin-top: 12px; }
.msg { font-size: 13px; color: #909399; text-align: center; margin-top: 14px; }
.section-head { display: flex; justify-content: space-between; align-items: center; font-size: 14px; font-weight: 600; color: #303133; margin-bottom: 4px; }
.empty { text-align: center; color: #909399; padding: 40px 0; font-size: 14px; }
.task-card { cursor: pointer; }
.task-actions { display: flex; gap: 8px; margin-top: 10px; }
button { border-radius: 6px; cursor: pointer; font-size: 14px; }
button:disabled { opacity: .5; cursor: not-allowed; }
.primary { background: #409eff; color: #fff; border: 1px solid #409eff; padding: 10px 16px; }
.ghost { background: #fff; color: #409eff; border: 1px solid #d0dfff; padding: 10px 16px; }
.ghost.on { background: #eaf1ff; }
.sm { padding: 6px 12px; font-size: 13px; }
.sheet-mask { position: fixed; inset: 0; background: rgba(0,0,0,.4); display: flex; align-items: flex-end; z-index: 20; }
.sheet { width: 100%; max-width: 480px; margin: 0 auto; background: #fff; border-radius: 14px 14px 0 0; padding: 20px 16px 28px; }
.sheet-title { font-size: 16px; font-weight: 600; margin-bottom: 14px; }
.sheet label { display: block; font-size: 13px; color: #606266; margin: 12px 0 6px; }
.form-input { width: 100%; box-sizing: border-box; padding: 10px 12px; border: 1px solid #dcdfe6; border-radius: 6px; font-size: 15px; }
.sheet-actions { display: flex; gap: 10px; margin-top: 20px; }
.sheet-actions button { flex: 1; }
.pda-foot { text-align: center; font-size: 12px; color: #b0b4bd; padding: 18px 0 24px; }
</style>
