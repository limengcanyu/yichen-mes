<template>
  <el-card>
    <div class="toolbar">
      <span class="tip">
        并行产能 = 这台工位同时能加工几件（多工装/多工位/一炉多件）。1 = 串行。
        排程占用 = ⌈工作分钟 / 并行度⌉，只缩短单道工序时长，改完重新排程生效
      </span>
      <el-button @click="load(1)">刷新</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="code" label="工位编码" min-width="140" />
      <el-table-column prop="name" label="工位名称" min-width="180" />
      <el-table-column label="类型" min-width="110">
        <template #default="{ row }">{{ stationTypeLabel(row.stationType) }}</template>
      </el-table-column>
      <el-table-column label="状态" min-width="100">
        <template #default="{ row }">
          <el-tag :type="row.status === 'ENABLED' || row.status === 'IDLE' ? 'success' : 'info'" size="small">
            {{ row.status || '—' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="日历" min-width="130">
        <template #default="{ row }">{{ calendarLabel(row.calendarId) }}</template>
      </el-table-column>
      <el-table-column label="并行产能" min-width="120">
        <template #default="{ row }">
          <span :class="['cap', { 'is-parallel': capacityOf(row) > 1 }]">
            {{ capacityOf(row) > 1 ? '×' + capacityOf(row) : '串行' }}
          </span>
        </template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" min-width="160" />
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

    <el-dialog v-model="formVisible" title="编辑工位" width="520px">
      <el-form :model="form" label-width="110px">
        <el-form-item label="工位编码">{{ form.code }}</el-form-item>
        <el-form-item label="工位名称" required>
          <el-input v-model="form.name" />
        </el-form-item>
        <el-form-item label="工位类型">
          <el-select v-model="form.stationType" clearable style="width: 100%" placeholder="排程按工序类型挑工位">
            <el-option v-for="t in stationTypes" :key="t.value" :label="t.label" :value="t.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="状态">
          <el-select v-model="form.status" style="width: 100%">
            <el-option label="空闲（可排）" value="IDLE" />
            <el-option label="忙" value="BUSY" />
            <el-option label="故障（不参与排程）" value="DOWN" />
            <el-option label="维修（不参与排程）" value="MAINTENANCE" />
            <el-option label="停用（不参与排程）" value="DISABLED" />
          </el-select>
        </el-form-item>
        <el-form-item label="工作日历">
          <el-select v-model="form.calendarId" clearable style="width: 100%" placeholder="空 = 默认日历">
            <el-option v-for="c in calendars" :key="c.id" :label="c.code + ' ' + c.name" :value="c.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="并行产能">
          <div class="num-field">
            <el-input-number v-model="form.capacity" :min="1" :max="99" :precision="0" style="flex: 1" />
            <span class="num-suffix">件 / 同时</span>
          </div>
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
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { calendarApi, stationApi } from '@/api/base'

const stationTypes = [
  { label: '加工（PROCESS）', value: 'PROCESS' },
  { label: '检验（INSPECT）', value: 'INSPECT' },
  { label: '装配（ASSEMBLE）', value: 'ASSEMBLE' },
  { label: '仓储（WAREHOUSE）', value: 'WAREHOUSE' }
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

/** 并行度缺省/非法一律按 1（串行），与后端 capacityOf 同口径 */
function capacityOf(row: any) {
  const n = Number(row?.capacity)
  return Number.isFinite(n) && n >= 1 ? n : 1
}

function stationTypeLabel(value?: string) {
  if (!value) return '—'
  const hit = stationTypes.find((t) => t.value === value)
  return hit ? hit.label : value
}

function calendarLabel(id?: number) {
  if (!id) return '默认日历'
  const hit = calendars.value.find((c) => c.id === id)
  return hit ? hit.code : '默认日历'
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = (await stationApi.list({ pageNum: pageNum.value, pageSize })) as any
    records.value = data.records
    total.value = Number(data.total)
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    loading.value = false
  }
}

async function loadCalendars() {
  try {
    const data = (await calendarApi.list({ pageNum: 1, pageSize: 200 })) as any
    calendars.value = data.records
  } catch {
    /* 日历取不到只影响下拉展示，不阻塞工位页 */
  }
}

function openEdit(row: any) {
  form.value = { ...row, capacity: capacityOf(row) }
  formVisible.value = true
}

async function save() {
  if (!form.value.name) {
    ElMessage.warning('工位名称不能为空')
    return
  }
  if (!(capacityOf(form.value) >= 1)) {
    ElMessage.warning('并行产能至少为 1（1 = 串行）')
    return
  }
  saving.value = true
  try {
    await stationApi.update(form.value.id, form.value)
    ElMessage.success('保存成功，重新排程后生效')
    formVisible.value = false
    await load(pageNum.value)
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    saving.value = false
  }
}

onMounted(() => {
  loadCalendars()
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
.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
.num-field {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
}
.num-suffix {
  color: var(--el-text-color-secondary);
  font-size: 13px;
}
.cap {
  color: var(--el-text-color-secondary);
}
.cap.is-parallel {
  color: var(--el-color-warning);
  font-weight: 600;
}
</style>
