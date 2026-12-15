<template>
  <el-card>
    <div class="toolbar">
      <el-select v-model="status" placeholder="投递状态" clearable style="width: 140px" @change="load(1)">
        <el-option v-for="s in statusOptions" :key="s.value" :label="s.label" :value="s.value" />
      </el-select>
      <el-select v-model="topic" placeholder="事件主题" clearable style="width: 200px; margin-left: 12px" @change="load(1)">
        <el-option v-for="t in topicOptions" :key="t" :label="t" :value="t" />
      </el-select>
      <el-input v-model="keyword" placeholder="单号 / 工单号" clearable style="width: 220px; margin-left: 12px" @keyup.enter="load(1)" />
      <el-button type="primary" style="margin-left: 12px" @click="load(1)">查询</el-button>
      <el-button @click="reset">重置</el-button>
      <el-button type="warning" :disabled="selected.length === 0" :loading="retrying" @click="handleBatchRetry">
        批量重投{{ selected.length ? `（${selected.length}）` : '' }}
      </el-button>
    </div>

    <el-table :data="records" v-loading="loading" border @selection-change="onSelectionChange">
      <el-table-column type="selection" width="46" :selectable="canRetry" />
      <el-table-column prop="topic" label="主题" min-width="190" />
      <el-table-column prop="sendStatus" label="投递状态" width="120">
        <template #default="{ row }">
          <el-tag :type="statusType(row.sendStatus)" size="small">{{ statusLabel(row.sendStatus) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="retryCount" label="重试次数" width="100" />
      <el-table-column prop="lastError" label="最近结果" min-width="260" show-overflow-tooltip />
      <el-table-column prop="nextRetryAt" label="下次重试" min-width="170">
        <template #default="{ row }">{{ row.nextRetryAt || '-' }}</template>
      </el-table-column>
      <el-table-column prop="createdTime" label="创建时间" min-width="170" />
      <el-table-column label="操作" width="150" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button v-if="canRetry(row)" link type="warning" @click="handleRetry(row)">重投</el-button>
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
        <el-descriptions-item label="主题">{{ detail.topic }}</el-descriptions-item>
        <el-descriptions-item label="投递状态">
          <el-tag :type="statusType(detail.sendStatus)" size="small">{{ statusLabel(detail.sendStatus) }}</el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="重试次数">{{ detail.retryCount }}</el-descriptions-item>
        <el-descriptions-item label="创建时间">{{ detail.createdTime }}</el-descriptions-item>
        <el-descriptions-item label="投递时间">{{ detail.sentAt || '-' }}</el-descriptions-item>
        <el-descriptions-item label="下次重试">{{ detail.nextRetryAt || '-' }}</el-descriptions-item>
        <el-descriptions-item label="最近结果">{{ detail.lastError || '-' }}</el-descriptions-item>
      </el-descriptions>
      <div class="payload-title">事件载荷</div>
      <pre class="payload">{{ prettyPayload }}</pre>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { outboxApi } from '@/api/outbox'

const statusOptions = [
  { value: 'NEW', label: '待投递' },
  { value: 'SENT', label: '已投递' },
  { value: 'FAILED', label: '投递失败' },
  { value: 'DEAD', label: '已终止' }
]
const topicOptions = ['WO_COMPLETED', 'MATERIAL_ISSUED', 'MATERIAL_RETURNED']

const status = ref('')
const topic = ref('')
const keyword = ref('')
const records = ref<any[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = ref(20)
const loading = ref(false)
const retrying = ref(false)
const selected = ref<any[]>([])
const detailVisible = ref(false)
const detail = ref<any>(null)

const prettyPayload = computed(() => {
  if (!detail.value?.payload) return '-'
  try {
    return JSON.stringify(JSON.parse(detail.value.payload), null, 2)
  } catch {
    return detail.value.payload
  }
})

function canRetry(row: any) {
  return row.sendStatus === 'FAILED' || row.sendStatus === 'DEAD'
}

function statusType(value: string) {
  return ({ SENT: 'success', FAILED: 'warning', DEAD: 'danger', NEW: 'info' } as any)[value] || 'info'
}

function statusLabel(value: string) {
  return statusOptions.find((s) => s.value === value)?.label || value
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
  load()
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
    load()
  } finally {
    retrying.value = false
  }
}

onMounted(() => load(1))
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  margin-bottom: 12px;
  flex-wrap: wrap;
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
