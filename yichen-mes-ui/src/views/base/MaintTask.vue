<template>
  <el-card>
    <div class="toolbar">
      <span class="tip">
        <b>开工</b>会把设备置为「维修（MAINTENANCE）」并落一段计划停机区间（原因码 PM）——这段时长在 OEE 里从可用时间扣除，
        <b>不计入停机损失</b>；<b>完成为必填说明</b>，若设备仍是保养态会还原成开工前的状态，并把计划的「最近完成日」推到今天。
        进行中的任务不能取消（要中止请点「完成」并写明原因），避免设备状态卡在保养态。
      </span>
      <div class="actions">
        <el-button type="primary" @click="openCreate">新增临时维修</el-button>
        <el-button @click="load(1)">刷新</el-button>
      </div>
    </div>

    <div class="filters">
      <el-select v-model="query.status" clearable placeholder="全部状态" style="width: 140px" @change="load(1)">
        <el-option label="待执行" value="OPEN" />
        <el-option label="进行中" value="IN_PROGRESS" />
        <el-option label="已完成" value="DONE" />
        <el-option label="已取消" value="CANCELED" />
      </el-select>
      <el-select v-model="query.equipmentId" clearable filterable placeholder="全部设备" style="width: 210px" @change="load(1)">
        <el-option v-for="e in equipments" :key="e.id" :label="e.code + ' ' + e.name" :value="e.id" />
      </el-select>
      <el-select v-model="query.taskType" clearable placeholder="全部类型" style="width: 150px" @change="load(1)">
        <el-option label="预防性保养" value="PREVENTIVE" />
        <el-option label="临时维修" value="CORRECTIVE" />
      </el-select>
      <el-button @click="load(1)">查询</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="任务单号" width="160" show-overflow-tooltip />
      <el-table-column label="设备" min-width="180" show-overflow-tooltip>
        <template #default="{ row }">{{ row.equipmentCode }} {{ row.equipmentName }}</template>
      </el-table-column>
      <el-table-column prop="title" label="任务" min-width="150" show-overflow-tooltip />
      <el-table-column label="类型" width="110" align="center">
        <template #default="{ row }">
          <el-tag size="small" :type="row.taskType === 'PREVENTIVE' ? 'primary' : 'warning'">
            {{ row.taskType === 'PREVENTIVE' ? '预防性保养' : '临时维修' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="来源计划" min-width="140" show-overflow-tooltip>
        <template #default="{ row }">{{ row.planName || '—' }}</template>
      </el-table-column>
      <el-table-column prop="dueDate" label="到期日" width="115">
        <template #default="{ row }">{{ row.dueDate || '—' }}</template>
      </el-table-column>
      <el-table-column prop="planDate" label="计划执行" width="115">
        <template #default="{ row }">{{ row.planDate || '—' }}</template>
      </el-table-column>
      <el-table-column label="状态" width="100" align="center">
        <template #default="{ row }">
          <el-tag :type="statusType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="开工 / 完成" width="150" align="center">
        <template #default="{ row }">
          <div class="time">{{ shortTime(row.startedAt) }}</div>
          <div class="time">{{ shortTime(row.finishedAt) }}</div>
        </template>
      </el-table-column>
      <el-table-column label="备件成本" width="110" align="right">
        <template #default="{ row }">{{ row.spareCost == null ? '—' : '¥' + Number(row.spareCost).toFixed(2) }}</template>
      </el-table-column>
      <el-table-column prop="result" label="完成说明" min-width="160" show-overflow-tooltip>
        <template #default="{ row }">{{ row.result || '—' }}</template>
      </el-table-column>
      <el-table-column label="操作" width="150" fixed="right">
        <template #default="{ row }">
          <template v-if="row.status === 'OPEN'">
            <el-button link type="primary" @click="start(row)">开工</el-button>
            <el-button link type="danger" @click="cancel(row)">取消</el-button>
          </template>
          <el-button v-else-if="row.status === 'IN_PROGRESS'" link type="primary" @click="openFinish(row)">完成</el-button>
          <span v-else class="none">—</span>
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

    <!-- 新增临时维修 -->
    <el-dialog v-model="createVisible" title="新增临时维修" width="480px">
      <el-form :model="createForm" label-width="100px">
        <el-form-item label="设备" required>
          <el-select v-model="createForm.equipmentId" filterable style="width: 100%" placeholder="选择设备">
            <el-option v-for="e in equipments" :key="e.id" :label="e.code + ' ' + e.name" :value="e.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="任务" required>
          <el-input v-model="createForm.title" placeholder="如：处理主轴异响" maxlength="128" />
        </el-form-item>
        <el-form-item label="计划执行">
          <el-date-picker v-model="createForm.planDate" type="date" value-format="YYYY-MM-DD" style="width: 180px" placeholder="空=今天" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="createForm.remark" type="textarea" :rows="2" maxlength="500" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="create">保存</el-button>
      </template>
    </el-dialog>

    <!-- 完成 -->
    <el-dialog v-model="finishVisible" title="完成保养任务" width="480px">
      <el-form label-width="100px">
        <el-form-item label="任务">
          <span>{{ finishRow?.docNo }} · {{ finishRow?.title }}</span>
        </el-form-item>
        <el-form-item label="完成说明" required>
          <el-input v-model="finishResult" type="textarea" :rows="3" maxlength="500" placeholder="做了什么（或为什么中止）" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="finishVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="doFinish">确认完成</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { equipmentApi, maintTaskApi } from '@/api/base'

const pageSize = 20
const equipments = ref<any[]>([])
const records = ref<any[]>([])
const total = ref(0)
const pageNum = ref(1)
const loading = ref(false)
const query = ref<Record<string, any>>({ status: null, equipmentId: null, taskType: null })

const createVisible = ref(false)
const createForm = ref<Record<string, any>>({})
const finishVisible = ref(false)
const finishRow = ref<any>(null)
const finishResult = ref('')
const saving = ref(false)

function statusLabel(status?: string) {
  const map: Record<string, string> = { OPEN: '待执行', IN_PROGRESS: '进行中', DONE: '已完成', CANCELED: '已取消' }
  return status ? map[status] || status : '—'
}

function statusType(status?: string) {
  if (status === 'OPEN') return 'warning'
  if (status === 'IN_PROGRESS') return 'primary'
  if (status === 'DONE') return 'success'
  return 'info'
}

function shortTime(v?: string) {
  if (!v) return '—'
  return String(v).replace('T', ' ').slice(5, 16)
}

async function loadEquipments() {
  try {
    const data = (await equipmentApi.list({ pageNum: 1, pageSize: 500 })) as any
    equipments.value = data.records || []
  } catch {
    /* 下拉取不到不阻塞列表 */
  }
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = (await maintTaskApi.list({
      pageNum: pageNum.value,
      pageSize,
      status: query.value.status || undefined,
      equipmentId: query.value.equipmentId || undefined,
      taskType: query.value.taskType || undefined
    })) as any
    records.value = data.records || []
    total.value = Number(data.total || 0)
  } catch {
    /* 拦截器已提示 */
  } finally {
    loading.value = false
  }
}

function openCreate() {
  createForm.value = { equipmentId: null, title: '', planDate: null, remark: '' }
  createVisible.value = true
}

async function create() {
  if (!createForm.value.equipmentId) {
    ElMessage.warning('请选择设备')
    return
  }
  if (!createForm.value.title) {
    ElMessage.warning('任务不能为空')
    return
  }
  saving.value = true
  try {
    await maintTaskApi.create({
      equipmentId: createForm.value.equipmentId,
      title: createForm.value.title,
      planDate: createForm.value.planDate || null,
      remark: createForm.value.remark || null
    })
    ElMessage.success('已创建（临时维修不推进任何保养计划）')
    createVisible.value = false
    await load(1)
  } catch {
    /* 拦截器已提示 */
  } finally {
    saving.value = false
  }
}

async function start(row: any) {
  try {
    await ElMessageBox.confirm(`开工「${row.title}」？设备将被置为维修态，这段时长算计划停机。`, '开工', { type: 'warning' })
  } catch {
    return
  }
  try {
    await maintTaskApi.start(row.id)
    ElMessage.success('已开工，设备进入保养态')
    await load(pageNum.value)
  } catch {
    /* 拦截器已提示 */
  }
}

async function cancel(row: any) {
  try {
    await ElMessageBox.confirm(`取消「${row.title}」？取消后同一次到期可以再生成任务。`, '取消任务', { type: 'warning' })
  } catch {
    return
  }
  try {
    await maintTaskApi.cancel(row.id)
    ElMessage.success('已取消')
    await load(pageNum.value)
  } catch {
    /* 拦截器已提示 */
  }
}

function openFinish(row: any) {
  finishRow.value = row
  finishResult.value = ''
  finishVisible.value = true
}

async function doFinish() {
  if (!finishResult.value.trim()) {
    ElMessage.warning('请填写完成说明')
    return
  }
  saving.value = true
  try {
    await maintTaskApi.finish(finishRow.value.id, finishResult.value.trim())
    ElMessage.success('已完成，设备状态与计划完成日已更新')
    finishVisible.value = false
    await load(pageNum.value)
  } catch {
    /* 拦截器已提示 */
  } finally {
    saving.value = false
  }
}

onMounted(async () => {
  await loadEquipments()
  await load(1)
})
</script>

<style scoped>
.toolbar {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 16px;
  margin-bottom: 12px;
}
.tip {
  color: #909399;
  font-size: 12px;
  line-height: 1.7;
  max-width: 760px;
}
.actions {
  display: flex;
  gap: 8px;
  flex-shrink: 0;
}
.filters {
  display: flex;
  gap: 8px;
  margin-bottom: 12px;
}
.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
.time {
  font-size: 12px;
  color: #909399;
  line-height: 1.6;
}
.none {
  color: #c0c4cc;
}
</style>
