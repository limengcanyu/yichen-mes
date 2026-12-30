<template>
  <el-card>
    <!-- 四态总览（M110）：这一屏先回答「哪儿炸了、挂了多久」 -->
    <div class="cards">
      <div class="card card-dead">
        <div class="card-label">死信（已终止）</div>
        <div class="card-value">{{ summary.total.dead }}</div>
        <div class="card-hint">{{ earliestHint }}</div>
      </div>
      <div class="card card-failed">
        <div class="card-label">投递失败（待重试）</div>
        <div class="card-value">{{ summary.total.failed }}</div>
        <div class="card-hint">仍在自动退避重试</div>
      </div>
      <div class="card card-pending">
        <div class="card-label">待投递</div>
        <div class="card-value">{{ summary.total.pending }}</div>
        <div class="card-hint">等调度器下一轮（5 秒）</div>
      </div>
      <div class="card card-sent">
        <div class="card-label">已投递</div>
        <div class="card-value">{{ summary.total.sent }}</div>
        <div class="card-hint">历史累计</div>
      </div>
      <!-- M122 第五态：撤销本地单据后归档在这里，不是「待处理」，不该混进上面三个数 -->
      <div class="card card-ignored">
        <div class="card-label">已撤销（本地作废）</div>
        <div class="card-value">{{ summary.total.ignored }}</div>
        <div class="card-hint">错单已红冲，不再重推</div>
      </div>
    </div>

    <!-- 主题透视：点一行即按该主题筛选下面的明细 -->
    <div v-if="summary.topics.length" class="topic-panel">
      <div class="section-title">按主题汇总（点行筛选明细）</div>
      <el-table :data="summary.topics" size="small" border @row-click="pickTopic">
        <el-table-column prop="topic" label="主题" min-width="200" />
        <el-table-column prop="dead" label="死信" width="80">
          <template #default="{ row }">
            <span :class="{ danger: row.dead > 0 }">{{ row.dead }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="failed" label="失败" width="80" />
        <el-table-column prop="pending" label="待投" width="80" />
        <el-table-column prop="sent" label="已投" width="80" />
        <el-table-column prop="ignored" label="已撤销" width="86" />
        <el-table-column prop="earliestDeadTime" label="最早死信" min-width="180">
          <template #default="{ row }">{{ row.earliestDeadTime ? formatDateTime(row.earliestDeadTime) + '（' + ageOf(row.earliestDeadTime) + '）' : '-' }}</template>
        </el-table-column>
      </el-table>
    </div>

    <div class="toolbar">
      <el-select v-model="status" placeholder="投递状态" clearable style="width: 140px" @change="load(1)">
        <el-option v-for="s in statusOptions" :key="s.value" :label="s.label" :value="s.value" />
      </el-select>
      <el-select v-model="topic" placeholder="事件主题" clearable style="width: 200px; margin-left: 12px" @change="load(1)">
        <el-option v-for="t in topicOptions" :key="t" :label="t" :value="t" />
      </el-select>
      <el-input v-model="keyword" placeholder="单号 / 工单号" clearable style="width: 200px; margin-left: 12px" @keyup.enter="load(1)" />
      <el-button type="primary" style="margin-left: 12px" @click="load(1)">查询</el-button>
      <el-button @click="reset">重置</el-button>
      <el-button type="danger" :loading="repushing" @click="handleRepush">
        一键重推死信{{ scopedDead ? `（${scopedDead}）` : '' }}
      </el-button>
      <el-button type="warning" :disabled="selected.length === 0" :loading="retrying" @click="handleBatchRetry">
        批量重投{{ selected.length ? `（${selected.length}）` : '' }}
      </el-button>
    </div>

    <!-- 重推回执：必须把「重置了几条」和「实际投出去几条、还卡在哪」分开说 -->
    <el-alert v-if="repushResult" class="repush-result" type="info" :closable="true" @close="repushResult = null">
      <template #title>
        已重置 {{ repushResult.reset }} 条，投递成功 {{ repushResult.dispatched < 0 ? '未触发' : repushResult.dispatched }} 条，仍失败 {{ repushResult.stillDead + repushResult.stillFailed }} 条
      </template>
      <div class="repush-lines">
        <div v-if="repushResult.skipped > 0" class="repush-line warn">
          跳过 {{ repushResult.skipped }} 条：主题没有消费者，重置了也推不走
        </div>
        <div v-if="repushResult.truncated" class="repush-line warn">
          死信超过 {{ REPUSH_LIMIT }} 条，本次只处理前 {{ REPUSH_LIMIT }} 条，可再点一次
        </div>
        <div v-for="s in repushResult.samples" :key="s.id" class="repush-line">
          {{ s.docNo || s.id }} · {{ s.topic }} · {{ s.lastError || '无错误信息' }}
        </div>
      </div>
    </el-alert>

    <el-table :data="records" v-loading="loading" border @selection-change="onSelectionChange">
      <el-table-column type="selection" width="46" :selectable="canRetry" />
      <el-table-column prop="docNo" label="单号" width="150" show-overflow-tooltip>
        <template #default="{ row }">{{ row.docNo || '-' }}</template>
      </el-table-column>
      <el-table-column prop="topic" label="主题" min-width="150" show-overflow-tooltip />
      <el-table-column prop="sendStatus" label="投递状态" width="96">
        <template #default="{ row }">
          <el-tag :type="statusType(row.sendStatus)" size="small">{{ statusLabel(row.sendStatus) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="retryCount" label="重试" width="64" align="right" />
      <el-table-column prop="lastError" label="最近结果" min-width="170" show-overflow-tooltip />
      <el-table-column prop="nextRetryAt" label="下次重试" width="166" show-overflow-tooltip>
        <template #default="{ row }">{{ formatDateTime(row.nextRetryAt) }}</template>
      </el-table-column>
      <el-table-column prop="createdTime" label="创建时间" width="166" show-overflow-tooltip>
        <template #default="{ row }">{{ formatDateTime(row.createdTime) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="200" fixed="right" class-name="col-actions">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button v-if="canRetry(row)" link type="warning" @click="handleRetry(row)">重投</el-button>
          <el-button v-if="canRevoke(row)" link type="danger" @click="handleRevoke(row)">撤销本地单据</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-pagination
      class="pager"
      layout="total, sizes, prev, pager, next"
      :total="total"
      :page-size="pageSize"
      :page-sizes="[10, 20, 50]"
      :current-page="pageNum"
      @current-change="load"
      @size-change="onSizeChange" />

    <el-drawer v-model="detailVisible" title="事件详情" size="620px">
      <el-descriptions v-if="detail" :column="1" border>
        <el-descriptions-item label="事件 ID">{{ detail.id }}</el-descriptions-item>
        <el-descriptions-item label="单号">{{ detail.docNo || '-' }}</el-descriptions-item>
        <el-descriptions-item label="主题">{{ detail.topic }}</el-descriptions-item>
        <el-descriptions-item label="投递状态">
          <el-tag :type="statusType(detail.sendStatus)" size="small">{{ statusLabel(detail.sendStatus) }}</el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="重试次数">{{ detail.retryCount }}</el-descriptions-item>
        <el-descriptions-item label="创建时间">{{ formatDateTime(detail.createdTime) }}</el-descriptions-item>
        <el-descriptions-item label="投递时间">{{ formatDateTime(detail.sentAt) }}</el-descriptions-item>
        <el-descriptions-item label="下次重试">{{ formatDateTime(detail.nextRetryAt) }}</el-descriptions-item>
        <el-descriptions-item label="最近结果">{{ detail.lastError || '-' }}</el-descriptions-item>
      </el-descriptions>
      <div class="payload-title">事件载荷</div>
      <pre class="payload">{{ prettyPayload }}</pre>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { formatDateTime } from '@/utils/datetime'
import { ElMessage, ElMessageBox } from 'element-plus'
import { outboxApi, type OutboxRepushResult, type OutboxSummary } from '@/api/outbox'

const REPUSH_LIMIT = 50

const statusOptions = [
  { value: 'NEW', label: '待投递' },
  { value: 'SENT', label: '已投递' },
  { value: 'FAILED', label: '投递失败' },
  { value: 'DEAD', label: '已终止' },
  // M122 第五态：撤销本地单据后的事件归档态（不可重投，也不再进待处理计数）
  { value: 'IGNORED', label: '已撤销' }
]

/**
 * 主题下拉的初始清单只是「已知四个主题」，真实可选值以 /summary 返回为准（M110）：
 * 写死常量会让新增主题（例如 INSPECTION_DECIDED）在下拉里根本选不出来。
 */
const KNOWN_TOPICS = ['WO_COMPLETED', 'MATERIAL_ISSUED', 'MATERIAL_RETURNED', 'INSPECTION_DECIDED']

const status = ref('')
const topic = ref('')
const keyword = ref('')
const records = ref<any[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = ref(20)
const loading = ref(false)
const retrying = ref(false)
const repushing = ref(false)
const selected = ref<any[]>([])
const detailVisible = ref(false)
const detail = ref<any>(null)
const topicOptions = ref<string[]>([...KNOWN_TOPICS])
const summary = ref<OutboxSummary>({
  total: { dead: 0, failed: 0, pending: 0, sent: 0, ignored: 0 },
  topics: []
})
const repushResult = ref<OutboxRepushResult | null>(null)

/** 当前筛选范围内的死信数：选了主题就按主题算，否则全量 */
const scopedDead = computed(() => {
  if (!topic.value) return summary.value.total.dead
  return summary.value.topics.find((t) => t.topic === topic.value)?.dead || 0
})

const earliestHint = computed(() => {
  const times = summary.value.topics.map((t) => t.earliestDeadTime).filter(Boolean) as string[]
  if (!times.length) return '没有死信'
  const earliest = times.sort()[0]
  return `最早 ${ageOf(earliest)}未推成功`
})

const prettyPayload = computed(() => {
  if (!detail.value?.payload) return '-'
  try {
    return JSON.stringify(JSON.parse(detail.value.payload), null, 2)
  } catch {
    return detail.value.payload
  }
})

/** 「3 小时前」这种相对时间：死信看的是「挂了多久」，绝对时间放在标题里 */
function ageOf(time: string) {
  const ms = Date.now() - new Date(time.replace(' ', 'T')).getTime()
  if (Number.isNaN(ms) || ms < 0) return '刚刚'
  const hours = Math.floor(ms / 3_600_000)
  if (hours < 1) return `${Math.max(1, Math.floor(ms / 60_000))} 分钟前`
  if (hours < 24) return `${hours} 小时前`
  return `${Math.floor(hours / 24)} 天前`
}

function canRetry(row: any) {
  return row.sendStatus === 'FAILED' || row.sendStatus === 'DEAD'
}

/**
 * 「撤销本地单据」只对「ERP 从未记账的发料事件」开放（M122）。
 * 已 SENT 说明 ERP 已记账——要撤必须走退货链路，这里不能给入口；
 * 主题限定 MATERIAL_ISSUED：WO_COMPLETED / MATERIAL_RETURNED 撤销需要另一套补偿链。
 */
function canRevoke(row: any) {
  return row.topic === 'MATERIAL_ISSUED' && ['NEW', 'FAILED', 'DEAD'].includes(row.sendStatus)
}

function statusType(value: string) {
  return ({ SENT: 'success', FAILED: 'warning', DEAD: 'danger', IGNORED: 'info', NEW: 'info' } as any)[value] || 'info'
}

function statusLabel(value: string) {
  return statusOptions.find((s) => s.value === value)?.label || value
}

async function loadSummary() {
  const raw = (await outboxApi.summary()) as unknown as OutboxSummary
  // 防御性归一化：后端计数是 int（数字），但项目全局把 Long 序列化成字符串，
  // 万一将来有人把计数改回 long，"0" 会变成 truthy 让「没有死信」判断失效。
  const num = (v: any) => Number(v ?? 0)
  const data: OutboxSummary = {
    total: {
      dead: num(raw.total?.dead),
      failed: num(raw.total?.failed),
      pending: num(raw.total?.pending),
      sent: num(raw.total?.sent),
      ignored: num(raw.total?.ignored)
    },
    topics: (raw.topics || []).map((t) => ({
      ...t,
      dead: num(t.dead),
      failed: num(t.failed),
      pending: num(t.pending),
      sent: num(t.sent),
      ignored: num(t.ignored)
    }))
  }
  summary.value = data
  const extra = data.topics.map((t) => t.topic).filter((t) => !topicOptions.value.includes(t))
  if (extra.length) topicOptions.value = [...topicOptions.value, ...extra]
}

async function load(page = pageNum.value) {
  loading.value = true
  try {
    const data = (await outboxApi.list({
      pageNum: page,
      pageSize: pageSize.value,
      status: status.value || undefined,
      topic: topic.value || undefined,
      keyword: keyword.value || undefined
    })) as any
    records.value = data.records
    total.value = Number(data.total)
    pageNum.value = page
  } finally {
    loading.value = false
  }
}

function pickTopic(row: any) {
  topic.value = row.topic
  status.value = row.dead > 0 ? 'DEAD' : ''
  load(1)
}

function reset() {
  status.value = ''
  topic.value = ''
  keyword.value = ''
  load(1)
}

function onSizeChange(size: number) {
  pageSize.value = size
  load(1)
}

function onSelectionChange(rows: any[]) {
  selected.value = rows
}

async function openDetail(row: any) {
  detail.value = (await outboxApi.detail(row.id)) as any
  detailVisible.value = true
}

async function handleRetry(row: any) {
  try {
    await ElMessageBox.confirm(
      `确认重投事件 ${row.topic}（${row.id}）？将重置为待投递，由投递器下一轮重新推送。`,
      '重投确认',
      { type: 'warning' }
    )
  } catch {
    return
  }
  await outboxApi.retry(row.id)
  ElMessage.success('已重置为待投递')
  await Promise.all([loadSummary(), load()])
}

/**
 * 撤销本地单据（M122）：本质是「承认这张单是错的」，所以必须先让运维确认一遍后果——
 * 本地红冲、事件归档、ERP 一分不动，也不可回退（要补只能重开单）。
 */
async function handleRevoke(row: any) {
  let reason = ''
  try {
    const input = await ElMessageBox.prompt(
      `确认撤销 ${row.docNo || row.id} 的本地单据？\n` +
        '将：① 领料单红冲为 REVERSED（撤单据与已发口径）② 事件归档为「已撤销」③ 不向 ERP 推送任何单据。\n' +
        '适用于「这张单本身就是错单」（如超发被 ERP 拒）；ERP 已记账的单不在此列。',
      '撤销本地单据',
      {
        type: 'warning',
        inputPlaceholder: '撤销原因（必填，会记入事件与领料单备注）',
        inputValidator: (v: string) => (v && v.trim() ? true : '撤销原因必填')
      }
    )
    reason = (input as any).value
  } catch {
    return
  }
  const data = (await outboxApi.revokeLocal(row.id, reason.trim())) as any
  ElMessage.success(`已撤销本地单据：${data.issueDocNo}`)
  await Promise.all([loadSummary(), load()])
}

async function handleBatchRetry() {
  const ids = selected.value.map((r) => r.id)
  try {
    await ElMessageBox.confirm(`确认批量重投 ${ids.length} 条事件？状态非 FAILED/DEAD 的会被跳过。`, '批量重投', { type: 'warning' })
  } catch {
    return
  }
  retrying.value = true
  try {
    // request.ts 已解包 body.data，但 axios 类型还标着 AxiosResponse，这里显式断言
    const data = (await outboxApi.retryBatch(ids)) as any
    ElMessage.success(`已重投 ${data.retried} 条${data.skipped ? `，跳过 ${data.skipped} 条` : ''}`)
    await Promise.all([loadSummary(), load()])
  } finally {
    retrying.value = false
  }
}

async function handleRepush() {
  const dead = scopedDead.value
  if (!dead) {
    ElMessage.info(topic.value ? `主题 ${topic.value} 没有死信` : '当前没有死信')
    return
  }
  try {
    await ElMessageBox.confirm(
      `确认重推 ${dead} 条死信${topic.value ? `（仅主题 ${topic.value}）` : ''}？` +
        '会重置为待投递并立即同步投递一轮，失败原因会原样回显。',
      '一键重推死信',
      { type: 'warning' }
    )
  } catch {
    return
  }
  repushing.value = true
  try {
    const data = (await outboxApi.repush({ topic: topic.value || undefined })) as unknown as OutboxRepushResult
    repushResult.value = data
    if (data.reset === 0) {
      ElMessage.warning(data.skipped > 0 ? `没有可重推的死信（跳过 ${data.skipped} 条无消费者主题）` : '没有可重推的死信')
    } else {
      ElMessage.success(`已重置 ${data.reset} 条，本次投递成功 ${Math.max(data.dispatched, 0)} 条`)
    }
    // 重推后这批事件已不是 DEAD：还按 DEAD 筛就只剩空表，用户会以为「点了没反应」。
    // 清掉状态筛选、保留主题筛选，让用户直接看到它们现在停在哪一步。
    status.value = ''
    await Promise.all([loadSummary(), load(1)])
  } finally {
    repushing.value = false
  }
}

onMounted(async () => {
  await Promise.all([loadSummary(), load(1)])
})
</script>

<style scoped>
.cards {
  display: flex;
  gap: 12px;
  margin-bottom: 16px;
}
.card {
  flex: 1;
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  padding: 12px 16px;
  background: #fafafa;
}
.card-dead {
  border-color: #f56c6c;
  background: #fef0f0;
}
.card-failed {
  border-color: #e6a23c;
  background: #fdf6ec;
}
.card-pending {
  border-color: #dcdfe6;
}
.card-sent {
  border-color: #67c23a;
  background: #f0f9eb;
}
.card-ignored {
  border-color: #909399;
  background: #f4f4f5;
}
.card-label {
  font-size: 13px;
  color: #606266;
}
.card-value {
  font-size: 26px;
  font-weight: 600;
  line-height: 1.5;
}
.card-hint {
  font-size: 12px;
  color: #909399;
}
.topic-panel {
  margin-bottom: 16px;
}
.section-title {
  font-size: 13px;
  color: #606266;
  margin-bottom: 8px;
}
.topic-panel :deep(.el-table__row) {
  cursor: pointer;
}
.danger {
  color: #f56c6c;
  font-weight: 600;
}
.toolbar {
  display: flex;
  align-items: center;
  margin-bottom: 12px;
  flex-wrap: wrap;
}
.repush-result {
  margin-bottom: 12px;
}
.repush-lines {
  font-size: 12px;
  line-height: 1.7;
}
.repush-line {
  word-break: break-all;
}
.repush-line.warn {
  color: #e6a23c;
}
.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
.payload-title {
  margin: 16px 0 8px;
  font-weight: 500;
}
.payload {
  background: #f5f7fa;
  border: 1px solid #e4e7ed;
  border-radius: 4px;
  padding: 12px;
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 380px;
  overflow: auto;
  font-size: 12px;
  line-height: 1.6;
}
</style>
