<template>
  <el-card>
    <div class="toolbar">
      <span class="tip">
        设备绑定的工作日历决定 OEE / 损失分析的时间分母：空 = 默认日历，默认日历也停用时退到内置单班（周一至五 08:00 起 480 分钟）。
        目标值用于 OEE 趋势页的达标率（空 = 不判达标，也不画目标线）。
        改完日历或目标立即影响新查询的报表，历史报表不重算。
      </span>
      <div class="actions">
        <el-button type="primary" @click="openCreate">新增设备</el-button>
        <el-button @click="load(1)">刷新</el-button>
      </div>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="code" label="设备编码" min-width="130" show-overflow-tooltip />
      <el-table-column prop="name" label="设备名称" min-width="150" show-overflow-tooltip />
      <el-table-column prop="model" label="型号" min-width="100" show-overflow-tooltip />
      <el-table-column prop="vendor" label="厂商" min-width="110" show-overflow-tooltip />
      <el-table-column label="所属工位" min-width="120" show-overflow-tooltip>
        <template #default="{ row }">{{ stationLabel(row.stationId) }}</template>
      </el-table-column>
      <el-table-column label="状态" width="110">
        <template #default="{ row }">
          <el-tag :type="statusType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="工作日历" min-width="120" show-overflow-tooltip>
        <template #default="{ row }">{{ calendarLabel(row.calendarId) }}</template>
      </el-table-column>
      <el-table-column label="目标 OEE / 可用性" width="130" align="center" show-overflow-tooltip>
        <template #default="{ row }">{{ targetLabel(row.oeeTarget, row.availabilityTarget) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="100" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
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

    <el-dialog v-model="formVisible" :title="form.id ? '编辑设备' : '新增设备'" width="560px">
      <el-form :model="form" label-width="110px">
        <el-form-item label="设备编码" required>
          <el-input v-model="form.code" :disabled="!!form.id" placeholder="创建后不可修改" />
        </el-form-item>
        <el-form-item label="设备名称" required>
          <el-input v-model="form.name" />
        </el-form-item>
        <el-form-item label="型号">
          <el-input v-model="form.model" />
        </el-form-item>
        <el-form-item label="厂商">
          <el-input v-model="form.vendor" />
        </el-form-item>
        <el-form-item label="所属工位">
          <el-select v-model="form.stationId" filterable clearable style="width: 100%" placeholder="可不填">
            <el-option v-for="s in stations" :key="s.id" :label="s.code + ' ' + s.name" :value="s.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="状态">
          <el-select v-model="form.status" style="width: 100%">
            <el-option v-for="s in statuses" :key="s.value" :label="s.label" :value="s.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="OEE 目标">
          <el-input-number
            v-model="form.oeeTarget"
            :min="0"
            :max="100"
            :precision="2"
            :step="1"
            controls-position="right"
            placeholder="空 = 未设目标"
            style="width: 160px"
          />
          <span class="unit">%</span>
        </el-form-item>
        <el-form-item label="可用性目标">
          <el-input-number
            v-model="form.availabilityTarget"
            :min="0"
            :max="100"
            :precision="2"
            :step="1"
            controls-position="right"
            placeholder="空 = 未设目标"
            style="width: 160px"
          />
          <span class="unit">%</span>
        </el-form-item>
        <el-form-item label="工作日历">
          <el-select v-model="form.calendarId" clearable style="width: 100%" placeholder="空 = 默认日历">
            <el-option v-for="c in calendars" :key="c.id" :label="c.code + ' ' + c.name" :value="c.id" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { calendarApi, equipmentApi, stationApi } from '@/api/base'

const statuses = [
  { label: '空闲（IDLE）', value: 'IDLE' },
  { label: '运行（RUNNING）', value: 'RUNNING' },
  { label: '故障（DOWN）', value: 'DOWN' },
  { label: '维修（MAINTENANCE）', value: 'MAINTENANCE' },
  { label: '停用（DISABLED）', value: 'DISABLED' }
]

const records = ref<any[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const loading = ref(false)
const formVisible = ref(false)
const saving = ref(false)
const form = ref<Record<string, any>>({})
const calendars = ref<any[]>([])
const stations = ref<any[]>([])

function statusLabel(value?: string) {
  if (!value) return '—'
  const hit = statuses.find((s) => s.value === value)
  return hit ? hit.label : value
}

function statusType(value?: string) {
  if (value === 'RUNNING' || value === 'IDLE') return 'success'
  if (value === 'DOWN') return 'danger'
  return 'info'
}

function calendarLabel(id?: string) {
  if (!id) return '默认日历'
  const hit = calendars.value.find((c) => c.id === id)
  return hit ? hit.code + ' ' + hit.name : '默认日历'
}

function targetLabel(oee?: number | string | null, availability?: number | string | null) {
  const one = (v?: number | string | null) => (v == null || v === '' ? '—' : `${Number(v)}%`)
  return `${one(oee)} / ${one(availability)}`
}

function stationLabel(id?: string) {
  if (!id) return '—'
  const hit = stations.value.find((s) => s.id === id)
  return hit ? hit.code + ' ' + hit.name : String(id)
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = (await equipmentApi.list({ pageNum: pageNum.value, pageSize })) as any
    records.value = data.records
    total.value = Number(data.total)
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    loading.value = false
  }
}

async function loadOptions() {
  try {
    const [cal, st] = await Promise.all([
      calendarApi.list({ pageNum: 1, pageSize: 200 }) as any,
      stationApi.list({ pageNum: 1, pageSize: 500 }) as any
    ])
    calendars.value = cal?.records || []
    stations.value = st?.records || []
  } catch {
    /* 下拉取不到只影响选择，不阻塞列表 */
  }
}

function openCreate() {
  form.value = {
    id: null,
    code: '',
    name: '',
    model: '',
    vendor: '',
    stationId: null,
    calendarId: null,
    status: 'IDLE',
    oeeTarget: null,
    availabilityTarget: null
  }
  formVisible.value = true
}

function openEdit(row: any) {
  form.value = { ...row }
  formVisible.value = true
}

async function save() {
  if (!form.value.code) {
    ElMessage.warning('设备编码不能为空')
    return
  }
  if (!form.value.name) {
    ElMessage.warning('设备名称不能为空')
    return
  }
  saving.value = true
  try {
    const payload = {
      code: form.value.code,
      name: form.value.name,
      model: form.value.model,
      vendor: form.value.vendor,
      stationId: form.value.stationId,
      calendarId: form.value.calendarId,
      status: form.value.status,
      // 后端全量更新：这两个字段传 null 就是「清空目标」，页面必须原样带上
      oeeTarget: form.value.oeeTarget ?? null,
      availabilityTarget: form.value.availabilityTarget ?? null
    }
    if (form.value.id) {
      await equipmentApi.update(form.value.id, payload)
      ElMessage.success('已保存（日历变更立即影响新报表查询）')
    } else {
      await equipmentApi.create(payload)
      ElMessage.success('已新增设备')
    }
    formVisible.value = false
    await load(pageNum.value)
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    saving.value = false
  }
}

onMounted(() => {
  loadOptions()
  load()
})
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 12px;
}
.tip {
  color: var(--el-text-color-secondary);
  font-size: 13px;
  line-height: 1.6;
}
.unit {
  margin-left: 6px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.actions {
  display: flex;
  gap: 8px;
  flex-shrink: 0;
}
.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
</style>
