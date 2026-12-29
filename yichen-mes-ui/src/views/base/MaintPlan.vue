<template>
  <el-card>
    <el-tabs v-model="tab">
      <!-- ------------------------------------------------ 计划列表 -->
      <el-tab-pane label="保养计划" name="plans">
        <div class="toolbar">
          <span class="tip">
            计划只登记「哪台设备、多少天做一次、提前几天提醒」；<b>下次到期日是实时算的</b>
            （最近完成日 + 周期天数，没完成过就用生效日），改周期立即生效，不用重算任何东西。
            <br />
            <b>「提前(天)」只影响页面标色</b>（什么时候显示成橙色）；真正<b>什么时候自动开单</b>看「自动生成 + 提前生成天数」——
            系统每天凌晨扫一遍，进入窗口的自动开一张任务，重复跑不会多开。
          </span>
          <div class="actions">
            <el-button @click="generateDue" :loading="generating">立即按计划生成</el-button>
            <el-button type="primary" @click="openCreate">新增计划</el-button>
            <el-button @click="loadPlans(1)">刷新</el-button>
          </div>
        </div>

        <div class="filters">
          <el-select v-model="planQuery.equipmentId" clearable filterable placeholder="全部设备" style="width: 210px" @change="loadPlans(1)">
            <el-option v-for="e in equipments" :key="e.id" :label="e.code + ' ' + e.name" :value="e.id" />
          </el-select>
          <el-select v-model="planQuery.status" clearable placeholder="全部状态" style="width: 140px" @change="loadPlans(1)">
            <el-option label="启用" value="ENABLED" />
            <el-option label="停用" value="DISABLED" />
          </el-select>
          <el-input v-model="planQuery.keyword" clearable placeholder="计划名称" style="width: 200px" @keyup.enter="loadPlans(1)" />
          <el-button @click="loadPlans(1)">查询</el-button>
        </div>

        <el-table :data="plans" v-loading="planLoading" border>
          <el-table-column label="设备" min-width="180" show-overflow-tooltip>
            <template #default="{ row }">{{ row.equipmentCode }} {{ row.equipmentName }}</template>
          </el-table-column>
          <el-table-column prop="name" label="计划名称" min-width="160" show-overflow-tooltip />
          <el-table-column prop="cycleDays" label="周期(天)" width="90" align="center" />
          <el-table-column prop="advanceDays" label="提前(天)" width="90" align="center" />
          <el-table-column prop="startDate" label="生效日" width="115" />
          <el-table-column prop="lastDoneDate" label="最近完成" width="115">
            <template #default="{ row }">{{ row.lastDoneDate || '从未完成' }}</template>
          </el-table-column>
          <el-table-column prop="nextDueDate" label="下次到期" width="115" />
          <el-table-column label="剩余" width="110" align="center">
            <template #default="{ row }">
              <span :class="remainClass(row)">{{ remainText(row) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="自动生成" width="130" align="center">
            <template #default="{ row }">
              <el-tag v-if="row.autoGenerate" type="success" size="small">提前 {{ row.generateAheadDays || 0 }} 天</el-tag>
              <span v-else class="manual">手动</span>
            </template>
          </el-table-column>
          <el-table-column label="到期状态" width="110" align="center">
            <template #default="{ row }">
              <el-tag :type="stateType(row.dueState)" size="small">{{ stateLabel(row.dueState) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="计划状态" width="100" align="center">
            <template #default="{ row }">
              <el-tag :type="row.status === 'ENABLED' ? 'success' : 'info'" size="small">
                {{ row.status === 'ENABLED' ? '启用' : '停用' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="200" fixed="right" class-name="col-actions">
            <template #default="{ row }">
              <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
              <el-button link type="primary" :disabled="row.status !== 'ENABLED'" @click="generate(row)">生成任务</el-button>
              <el-button link type="danger" @click="removePlan(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>

        <el-pagination
          class="pager"
          layout="total, prev, pager, next"
          :total="planTotal"
          :page-size="pageSize"
          :current-page="planPage"
          @current-change="loadPlans"
        />
      </el-tab-pane>

      <!-- ------------------------------------------------ 到期看板 -->
      <el-tab-pane label="到期看板" name="due">
        <div class="toolbar">
          <span class="tip">
            只列<b>启用中</b>的计划，按剩余天数升序：<b>红色=已超期</b>、<b>橙色=进入提前预警窗</b>。
            设备已删除的计划不进这里（计划本身仍可在上一个页签查到）。
            <b>看板标色与自动开单是两套口径</b>：橙色只是提醒，开了「自动生成」的才会自动出任务。
          </span>
          <div class="actions">
            <el-radio-group v-model="only" size="small" @change="loadDue">
              <el-radio-button label="">全部</el-radio-button>
              <el-radio-button label="OVERDUE">只看超期</el-radio-button>
              <el-radio-button label="DUE_SOON">只看即将到期</el-radio-button>
            </el-radio-group>
            <el-button @click="loadDue">刷新</el-button>
          </div>
        </div>

        <el-table :data="dueRows" v-loading="dueLoading" border empty-text="没有该做的保养">
          <el-table-column label="设备" min-width="200" show-overflow-tooltip>
            <template #default="{ row }">{{ row.equipmentCode }} {{ row.equipmentName }}</template>
          </el-table-column>
          <el-table-column prop="name" label="计划名称" min-width="160" show-overflow-tooltip />
          <el-table-column prop="cycleDays" label="周期(天)" width="90" align="center" />
          <el-table-column prop="advanceDays" label="提前(天)" width="90" align="center" />
          <el-table-column prop="lastDoneDate" label="最近完成" width="115">
            <template #default="{ row }">{{ row.lastDoneDate || '从未完成' }}</template>
          </el-table-column>
          <el-table-column prop="nextDueDate" label="下次到期" width="115" />
          <el-table-column label="剩余" width="120" align="center">
            <template #default="{ row }">
              <span :class="remainClass(row)">{{ remainText(row) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="110" align="center">
            <template #default="{ row }">
              <el-tag :type="stateType(row.dueState)" size="small">{{ stateLabel(row.dueState) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="120" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" @click="generate(row)">生成任务</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>
    </el-tabs>

    <el-dialog v-model="formVisible" :title="form.id ? '编辑保养计划' : '新增保养计划'" width="520px">
      <el-form :model="form" label-width="100px">
        <el-form-item label="设备" required>
          <el-select v-model="form.equipmentId" filterable style="width: 100%" placeholder="选择设备" :disabled="!!form.id">
            <el-option v-for="e in equipments" :key="e.id" :label="e.code + ' ' + e.name" :value="e.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="计划名称" required>
          <el-input v-model="form.name" placeholder="如：空压机-换油" maxlength="64" />
        </el-form-item>
        <el-form-item label="周期(天)" required>
          <el-input-number v-model="form.cycleDays" :min="1" :max="3650" :step="1" controls-position="right" style="width: 160px" />
        </el-form-item>
        <el-form-item label="提前(天)">
          <el-input-number v-model="form.advanceDays" :min="0" :max="3650" :step="1" controls-position="right" style="width: 160px" />
          <span class="unit">只控制页面标色：进入「即将到期」的天数，不能大于周期</span>
        </el-form-item>
        <el-form-item label="自动生成">
          <el-switch v-model="form.autoGenerate" />
          <span class="unit">开启后系统每天自动开任务（不用人点）</span>
        </el-form-item>
        <el-form-item label="提前生成(天)" v-if="form.autoGenerate">
          <el-input-number v-model="form.generateAheadDays" :min="0" :max="form.cycleDays || 1" :step="1" controls-position="right" style="width: 160px" />
          <span class="unit">0 = 到期当天开单；不能大于周期</span>
        </el-form-item>
        <el-form-item label="生效日">
          <el-date-picker v-model="form.startDate" type="date" value-format="YYYY-MM-DD" style="width: 180px" placeholder="空=今天" />
          <span class="unit">从未完成过时用它推算首次到期</span>
        </el-form-item>
        <el-form-item label="状态">
          <el-select v-model="form.status" style="width: 160px">
            <el-option label="启用" value="ENABLED" />
            <el-option label="停用" value="DISABLED" />
          </el-select>
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.remark" type="textarea" :rows="2" maxlength="500" />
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
import { ElMessage, ElMessageBox } from 'element-plus'
import { equipmentApi, maintPlanApi } from '@/api/base'

const tab = ref('plans')
const pageSize = 20

const equipments = ref<any[]>([])
const plans = ref<any[]>([])
const planTotal = ref(0)
const planPage = ref(1)
const planLoading = ref(false)
const planQuery = ref<Record<string, any>>({ equipmentId: null, status: null, keyword: '' })

const dueRows = ref<any[]>([])
const dueLoading = ref(false)
const only = ref('')

const generating = ref(false)

const formVisible = ref(false)
const saving = ref(false)
const form = ref<Record<string, any>>({})

function remainText(row: any) {
  const raw = row.remainDays
  if (raw === null || raw === undefined) return '—'
  const d = Number(raw)
  if (Number.isNaN(d)) return '—'
  return d < 0 ? `超期 ${-d} 天` : d === 0 ? '今天到期' : `${d} 天`
}

function remainClass(row: any) {
  const d = Number(row.remainDays ?? 0)
  if (d < 0) return 'remain overdue'
  if (d <= Number(row.advanceDays ?? 0)) return 'remain soon'
  return 'remain ok'
}

function stateLabel(state?: string) {
  if (state === 'OVERDUE') return '已超期'
  if (state === 'DUE_SOON') return '即将到期'
  if (state === 'OK') return '正常'
  return '—'
}

function stateType(state?: string) {
  if (state === 'OVERDUE') return 'danger'
  if (state === 'DUE_SOON') return 'warning'
  return 'info'
}

async function loadEquipments() {
  try {
    const data = (await equipmentApi.list({ pageNum: 1, pageSize: 500 })) as any
    equipments.value = data.records || []
  } catch {
    /* 下拉取不到不阻塞列表 */
  }
}

async function loadPlans(page = 1) {
  planPage.value = page
  planLoading.value = true
  try {
    const data = (await maintPlanApi.list({
      pageNum: planPage.value,
      pageSize,
      equipmentId: planQuery.value.equipmentId || undefined,
      status: planQuery.value.status || undefined,
      keyword: planQuery.value.keyword || undefined
    })) as any
    plans.value = data.records || []
    planTotal.value = Number(data.total || 0)
  } catch {
    /* 拦截器已提示 */
  } finally {
    planLoading.value = false
  }
}

async function loadDue() {
  dueLoading.value = true
  try {
    dueRows.value = (await maintPlanApi.due(only.value ? { only: only.value } : {})) as any
  } catch {
    /* 拦截器已提示 */
  } finally {
    dueLoading.value = false
  }
}

function openCreate() {
  form.value = {
    id: null,
    equipmentId: null,
    name: '',
    cycleDays: 30,
    advanceDays: 7,
    autoGenerate: false,
    generateAheadDays: 0,
    startDate: null,
    status: 'ENABLED',
    remark: ''
  }
  formVisible.value = true
}

function openEdit(row: any) {
  form.value = {
    id: row.id,
    equipmentId: row.equipmentId,
    name: row.name,
    cycleDays: row.cycleDays,
    advanceDays: row.advanceDays,
    autoGenerate: !!row.autoGenerate,
    generateAheadDays: row.generateAheadDays ?? 0,
    startDate: row.startDate,
    status: row.status,
    remark: row.remark
  }
  formVisible.value = true
}

async function save() {
  if (!form.value.equipmentId) {
    ElMessage.warning('请选择设备')
    return
  }
  if (!form.value.name) {
    ElMessage.warning('计划名称不能为空')
    return
  }
  if (!form.value.cycleDays || form.value.cycleDays < 1) {
    ElMessage.warning('周期必须大于 0 天')
    return
  }
  if ((form.value.advanceDays ?? 0) > form.value.cycleDays) {
    ElMessage.warning('提前天数不能大于周期')
    return
  }
  if (form.value.autoGenerate && (form.value.generateAheadDays ?? 0) > form.value.cycleDays) {
    ElMessage.warning('提前生成天数不能大于周期')
    return
  }
  saving.value = true
  try {
    const payload = {
      equipmentId: form.value.equipmentId,
      name: form.value.name,
      cycleDays: form.value.cycleDays,
      advanceDays: form.value.advanceDays ?? 0,
      autoGenerate: !!form.value.autoGenerate,
      // 没开自动生成时归 0：避免「关掉开关但留着一个旧天数，下次打开就意外提前」
      generateAheadDays: form.value.autoGenerate ? (form.value.generateAheadDays ?? 0) : 0,
      startDate: form.value.startDate || null,
      status: form.value.status,
      // 后端全量更新：备注传 null 即清空，页面必须原样带上
      remark: form.value.remark || null
    }
    if (form.value.id) {
      await maintPlanApi.update(form.value.id, payload)
      ElMessage.success('已保存（下次到期按新周期重算）')
    } else {
      await maintPlanApi.create(payload)
      ElMessage.success('已新增保养计划')
    }
    formVisible.value = false
    await Promise.all([loadPlans(planPage.value), loadDue()])
  } catch {
    /* 拦截器已提示 */
  } finally {
    saving.value = false
  }
}

async function generateDue() {
  generating.value = true
  try {
    const r = (await maintPlanApi.generateDue()) as any
    const parts = [`新开 ${r.generated} 张`, `复用 ${r.reused} 张`]
    if (r.notDue) parts.push(`未到期 ${r.notDue}`)
    if (r.disabled) parts.push(`已停用 ${r.disabled}`)
    if (r.noAuto) parts.push(`未开启自动 ${r.noAuto}`)
    if (r.failures?.length) parts.push(`失败 ${r.failures.length}`)
    ElMessage.success(`按计划生成完成：${parts.join('，')}（共扫 ${r.scanned} 条）`)
    if (r.failures?.length) {
      const text = r.failures.map((f: any) => `· ${f.planName}（${f.planId}）：${f.reason}`).join('\n')
      ElMessageBox.alert(text, `有 ${r.failures.length} 条计划没能生成`, { type: 'warning' })
    }
    await Promise.all([loadPlans(planPage.value), loadDue()])
  } catch {
    /* 拦截器已提示 */
  } finally {
    generating.value = false
  }
}

async function removePlan(row: any) {
  try {
    await ElMessageBox.confirm(`删除计划「${row.name}」？已生成的保养任务会保留。`, '确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await maintPlanApi.remove(row.id)
    ElMessage.success('已删除')
    await Promise.all([loadPlans(planPage.value), loadDue()])
  } catch {
    /* 直接删有在途任务时后端会给出提示 */
  }
}

async function generate(row: any) {
  const planId = row.planId ?? row.id
  try {
    const task = (await maintPlanApi.generate(planId)) as any
    ElMessage.success(
      task?.reused
        ? `该到期日已有在途任务 ${task.docNo}，未重复生成`
        : `已生成保养任务 ${task.docNo}（去「保养任务」页开工）`
    )
    await loadDue()
  } catch {
    /* 拦截器已提示 */
  }
}

onMounted(async () => {
  await loadEquipments()
  await Promise.all([loadPlans(1), loadDue()])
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
  max-width: 780px;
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
.unit {
  margin-left: 8px;
  color: #909399;
  font-size: 12px;
}
.remain {
  font-weight: 600;
}
.remain.overdue {
  color: #f56c6c;
}
.remain.soon {
  color: #e6a23c;
}
.remain.ok {
  color: #606266;
}
.manual {
  color: #909399;
  font-size: 12px;
}
</style>
