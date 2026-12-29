<template>
  <el-tabs v-model="activeTab" class="collector-tabs">
    <el-tab-pane label="设备推送（HMAC）" name="push">
  <el-card>
    <div class="toolbar">
      <el-button type="primary" @click="openCreate">接入新设备</el-button>
      <el-button @click="load">刷新</el-button>
      <span class="hint">
        设备用 HMAC 签名推送信号（COUNT/SCRAP/STATE），攒够批量或超时自动生成报工单；密钥只在新建/重置时显示一次。
      </span>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="名称" min-width="150" show-overflow-tooltip />
      <el-table-column label="绑定设备 / 工位" min-width="176">
        <template #default="{ row }">
          <div class="cell-stack">
            <div class="stack-row">
              <span class="stack-k">设备</span>
              <span class="stack-v" :title="row.equipmentId">{{ row.equipmentId || '—' }}</span>
            </div>
            <div class="stack-row">
              <span class="stack-k">工位</span>
              <span class="stack-v" :title="row.stationId">{{ row.stationId || '—' }}</span>
            </div>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="批量/超时" width="104">
        <template #default="{ row }">{{ row.batchSize }} 件 / {{ row.flushSeconds }} 秒</template>
      </el-table-column>
      <el-table-column prop="appKey" label="AppKey" min-width="170" show-overflow-tooltip />
      <el-table-column label="状态" width="80">
        <template #default="{ row }">
          <el-tag :type="row.status === 'ENABLED' ? 'success' : 'info'">
            {{ row.status === 'ENABLED' ? '启用' : '停用' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="lastSignalTime" label="最近信号" width="166" show-overflow-tooltip>
        <template #default="{ row }">{{ formatDateTime(row.lastSignalTime) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="280" fixed="right" class-name="col-actions">
        <template #default="{ row }">
          <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button link type="warning" @click="handleReset(row)">重置密钥</el-button>
          <el-button link type="primary" @click="openSignals(row)">信号流水</el-button>
          <el-button link :type="row.status === 'ENABLED' ? 'danger' : 'success'" @click="toggle(row)">
            {{ row.status === 'ENABLED' ? '停用' : '启用' }}
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="formVisible" :title="form.id ? '编辑接入配置' : '接入新设备'" width="560px">
      <el-form :model="form" label-width="120px">
        <el-form-item label="名称" required>
          <el-input v-model="form.name" placeholder="如 一号线 CNC-01" />
        </el-form-item>
        <el-form-item label="绑定设备" required>
          <el-select v-model="form.equipmentId" filterable style="width: 100%" placeholder="选择设备">
            <el-option v-for="e in equipments" :key="e.id" :label="`${e.code} ${e.name}`" :value="e.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="绑定工位">
          <el-select v-model="form.stationId" filterable clearable style="width: 100%" placeholder="设备匹配不到时按工位兜底">
            <el-option v-for="s in stations" :key="s.id" :label="`${s.code} ${s.name}`" :value="s.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="批量阈值">
          <el-input-number v-model="form.batchSize" :min="1" :max="1000" style="width: 160px" />
          <span class="unit">件累计到这个数立即报工</span>
        </el-form-item>
        <el-form-item label="超时秒数">
          <el-input-number v-model="form.flushSeconds" :min="5" :max="3600" style="width: 160px" />
          <span class="unit">首件超时后下一条信号触发冲账</span>
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.remark" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="secretVisible" title="设备密钥（只显示这一次）" width="620px">
      <el-alert
        type="warning"
        :closable="false"
        title="关闭后无法再次查看，请立即复制到设备/网关配置里"
        show-icon
      />
      <el-descriptions :column="1" border class="secret-box">
        <el-descriptions-item label="AppKey">{{ secretData.appKey }}</el-descriptions-item>
        <el-descriptions-item label="Secret">{{ secretData.secret }}</el-descriptions-item>
        <el-descriptions-item label="签名串">
          timestamp + "\n" + nonce + "\n" + body，HMAC-SHA256 后小写十六进制
        </el-descriptions-item>
        <el-descriptions-item label="请求头">
          X-Collector-Key / X-Collector-Timestamp（毫秒）/ X-Collector-Nonce / X-Collector-Sign
        </el-descriptions-item>
      </el-descriptions>
    </el-dialog>

    <el-drawer v-model="signalVisible" :title="`信号流水 · ${current?.docNo || ''}`" size="70%">
      <el-radio-group v-model="signalFilter" class="signal-filter" @change="loadSignals">
        <el-radio-button label="">全部</el-radio-button>
        <el-radio-button label="APPLIED">已报工</el-radio-button>
        <el-radio-button label="QUEUED">待报</el-radio-button>
        <el-radio-button label="UNMATCHED">未匹配任务</el-radio-button>
        <el-radio-button label="REJECTED">已拒绝</el-radio-button>
      </el-radio-group>
      <el-table :data="signals" v-loading="signalLoading" border size="small">
        <el-table-column prop="signalId" label="信号号" min-width="180" />
        <el-table-column prop="signalType" label="类型" width="90" />
        <el-table-column prop="qty" label="数量" width="80" align="right" />
        <el-table-column prop="state" label="设备状态" width="100" />
        <el-table-column prop="occurredAt" label="发生时间" min-width="170">
          <template #default="{ row }">{{ formatDateTime(row.occurredAt) }}</template>
        </el-table-column>
        <el-table-column prop="processStatus" label="处理结果" width="110" />
        <el-table-column prop="processMsg" label="说明" min-width="240" />
      </el-table>
    </el-drawer>
  </el-card>
    </el-tab-pane>
    <el-tab-pane label="采集通道（PLC 直采）" name="channel">
      <ChannelPanel />
    </el-tab-pane>
  </el-tabs>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { formatDateTime } from '@/utils/datetime'
import { ElMessage, ElMessageBox } from 'element-plus'
import { collectorApi } from '@/api/collector'
import { equipmentApi, stationApi } from '@/api/base'
import ChannelPanel from './ChannelPanel.vue'

const activeTab = ref('push')
const records = ref<any[]>([])
const equipments = ref<any[]>([])
const stations = ref<any[]>([])
const signals = ref<any[]>([])
const loading = ref(false)
const signalLoading = ref(false)
const saving = ref(false)
const formVisible = ref(false)
const secretVisible = ref(false)
const signalVisible = ref(false)
const signalFilter = ref('')
const current = ref<any>(null)
const secretData = ref<any>({ appKey: '', secret: '' })

const emptyForm = () => ({
  id: null as number | null,
  name: '',
  equipmentId: null as number | null,
  stationId: null as number | null,
  batchSize: 10,
  flushSeconds: 60,
  remark: ''
})
const form = ref<any>(emptyForm())

async function load() {
  loading.value = true
  try {
    records.value = (await collectorApi.devices()) as any
  } finally {
    loading.value = false
  }
}

async function loadOptions() {
  const [eq, st] = await Promise.all([
    equipmentApi.list({ pageNum: 1, pageSize: 500 }) as any,
    stationApi.list({ pageNum: 1, pageSize: 500 }) as any
  ])
  equipments.value = eq?.records || eq || []
  stations.value = st?.records || st || []
}

function openCreate() {
  form.value = emptyForm()
  formVisible.value = true
}

function openEdit(row: any) {
  form.value = {
    id: row.id,
    name: row.docNo,
    equipmentId: row.equipmentId,
    stationId: row.stationId,
    batchSize: row.batchSize,
    flushSeconds: row.flushSeconds,
    remark: row.remark
  }
  formVisible.value = true
}

async function save() {
  if (!form.value.name || !form.value.equipmentId) {
    ElMessage.warning('名称和绑定设备必填')
    return
  }
  saving.value = true
  try {
    const payload = {
      name: form.value.name,
      equipmentId: form.value.equipmentId,
      stationId: form.value.stationId,
      batchSize: form.value.batchSize,
      flushSeconds: form.value.flushSeconds,
      remark: form.value.remark
    }
    if (form.value.id) {
      await collectorApi.update(form.value.id, payload)
      ElMessage.success('已保存')
    } else {
      const created: any = await collectorApi.create(payload)
      secretData.value = { appKey: created.appKey, secret: created.secret }
      secretVisible.value = true
    }
    formVisible.value = false
    await load()
  } finally {
    saving.value = false
  }
}

async function handleReset(row: any) {
  try {
    await ElMessageBox.confirm('重置后旧密钥立即失效，设备要同步改配置，确认重置？', '重置密钥', { type: 'warning' })
  } catch {
    return
  }
  const data: any = await collectorApi.resetSecret(row.id)
  secretData.value = { appKey: data.appKey, secret: data.secret }
  secretVisible.value = true
  await load()
}

async function toggle(row: any) {
  await collectorApi.changeStatus(row.id, row.status === 'ENABLED' ? 'DISABLED' : 'ENABLED')
  ElMessage.success('已更新状态')
  await load()
}

async function openSignals(row: any) {
  current.value = row
  signalFilter.value = ''
  signalVisible.value = true
  await loadSignals()
}

async function loadSignals() {
  signalLoading.value = true
  try {
    signals.value = (await collectorApi.signals({
      deviceId: current.value?.id,
      processStatus: signalFilter.value || undefined,
      limit: 200
    })) as any
  } finally {
    signalLoading.value = false
  }
}

onMounted(async () => {
  await Promise.all([load(), loadOptions()])
})
</script>

<style scoped>
.collector-tabs :deep(.el-tabs__header) {
  margin-bottom: 12px;
}
.toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 14px;
}
.hint {
  color: #909399;
  font-size: 12px;
}
.unit {
  margin-left: 10px;
  color: #909399;
  font-size: 12px;
}
.secret-box {
  margin-top: 14px;
}
.signal-filter {
  margin-bottom: 12px;
}
</style>
