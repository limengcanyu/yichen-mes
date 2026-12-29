<template>
  <el-card>
    <div class="toolbar">
      <span class="tip">
        点检单<b>草稿可改可删</b>，提交后不能再改（点检的价值是「当时看到了什么」）。提交要求：<b>必检项必须都有结果</b>（不适用也算填了），
        选「异常」的项必须写现场情况。异常项可一键<b>转维修任务</b>——生成 M38 的「临时维修」单（不回填设备状态，开工后才置维修态）。
        点检本身<b>不中断生产</b>，不写设备状态、不算停机损失。
      </span>
      <div class="actions">
        <el-button @click="load(1)">刷新</el-button>
      </div>
    </div>

    <div class="filters">
      <el-select v-model="query.status" clearable placeholder="全部状态" style="width: 130px" @change="load(1)">
        <el-option label="草稿" value="DRAFT" />
        <el-option label="已提交" value="SUBMITTED" />
      </el-select>
      <el-select v-model="query.equipmentId" clearable filterable placeholder="全部设备" style="width: 210px" @change="load(1)">
        <el-option v-for="e in equipments" :key="e.id" :label="e.code + ' ' + e.name" :value="e.id" />
      </el-select>
      <el-checkbox v-model="onlyNg" @change="load(1)">只看异常未处理</el-checkbox>
      <el-button @click="load(1)">查询</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="点检单号" width="160" show-overflow-tooltip />
      <el-table-column label="设备" min-width="180" show-overflow-tooltip>
        <template #default="{ row }">{{ row.equipmentCode }} {{ row.equipmentName }}</template>
      </el-table-column>
      <el-table-column prop="templateName" label="模板" min-width="130" show-overflow-tooltip>
        <template #default="{ row }">{{ row.templateName || '—' }}</template>
      </el-table-column>
      <el-table-column prop="checkDate" label="点检日期" width="112" />
      <el-table-column label="班次" width="92" align="center">
        <template #default="{ row }">{{ row.shiftCode || '不排班' }}</template>
      </el-table-column>
      <el-table-column label="状态" width="96" align="center">
        <template #default="{ row }">
          <el-tag size="small" :type="row.status === 'SUBMITTED' ? 'success' : 'info'">
            {{ row.status === 'SUBMITTED' ? '已提交' : '草稿' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="异常项" width="110" align="center">
        <template #default="{ row }">
          <template v-if="row.ngCount">
            <el-tag type="danger" size="small">{{ row.ngCount }} 项</el-tag>
            <el-tag v-if="row.ngUnhandled" type="warning" size="small" class="ml4">待处理</el-tag>
            <el-tag v-else type="success" size="small" class="ml4">已转维修</el-tag>
          </template>
          <span v-else class="none">—</span>
        </template>
      </el-table-column>
      <el-table-column label="提交时间" width="130" align="center">
        <template #default="{ row }">{{ shortTime(row.submittedAt) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="120" fixed="right" class-name="col-actions">
        <template #default="{ row }">
          <el-button v-if="row.status === 'DRAFT'" link type="primary" @click="open(row, true)">填写</el-button>
          <el-button v-else link type="primary" @click="open(row, false)">查看</el-button>
          <el-button v-if="row.status === 'DRAFT'" link type="danger" @click="remove(row)">删除</el-button>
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

    <!-- 填写 / 查看 -->
    <el-dialog v-model="detailVisible" :title="editable ? '填写点检单' : '点检单详情'" width="900px" top="6vh">
      <div v-if="detail" class="head">
        <span><b>{{ detail.docNo }}</b></span>
        <span>{{ detail.equipmentCode }} {{ detail.equipmentName }}</span>
        <span>模板：{{ detail.templateName || '—' }}</span>
        <span>日期：{{ detail.checkDate }}</span>
        <span>班次：{{ detail.shiftCode || '不排班' }}</span>
        <el-tag size="small" :type="detail.status === 'SUBMITTED' ? 'success' : 'info'">
          {{ detail.status === 'SUBMITTED' ? '已提交' : '草稿' }}
        </el-tag>
      </div>

      <el-table :data="detail ? detail.results : []" border size="small" max-height="440">
        <el-table-column prop="seq" label="#" width="48" align="center" />
        <el-table-column prop="itemName" label="点检项目" width="150" show-overflow-tooltip />
        <el-table-column prop="standard" label="判据" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">{{ row.standard || '—' }}</template>
        </el-table-column>
        <el-table-column label="必检" width="66" align="center">
          <template #default="{ row }">{{ row.required ? '是' : '否' }}</template>
        </el-table-column>
        <el-table-column label="结果" width="200" align="center">
          <template #default="{ row }">
            <el-select v-if="editable" v-model="row.result" size="small" placeholder="未填" clearable style="width: 130px">
              <el-option label="正常" value="OK" />
              <el-option label="异常" value="NG" />
              <el-option label="不适用" value="NA" />
            </el-select>
            <el-tag v-else size="small" :type="resultType(row.result)">{{ resultLabel(row.result) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="现场情况 / 备注" min-width="220">
          <template #default="{ row }">
            <el-input v-if="editable" v-model="row.remark" size="small" maxlength="500"
              :placeholder="row.result === 'NG' ? '异常必填：看到什么' : '可空'" />
            <span v-else>{{ row.remark || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="维修任务" width="150" align="center">
          <template #default="{ row }">
            <span v-if="row.handledTaskNo">{{ row.handledTaskNo }}</span>
            <el-button v-else-if="!editable && row.result === 'NG'" link type="warning" @click="convert(row)">转维修</el-button>
            <span v-else class="none">—</span>
          </template>
        </el-table-column>
      </el-table>

      <template #footer>
        <el-button @click="detailVisible = false">关闭</el-button>
        <template v-if="editable">
          <el-button :loading="saving" @click="saveResults">保存草稿</el-button>
          <el-button type="primary" :loading="saving" @click="submit">提交</el-button>
        </template>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { checkSheetApi, equipmentApi } from '@/api/base'

const pageSize = 20
const equipments = ref<any[]>([])
const records = ref<any[]>([])
const total = ref(0)
const pageNum = ref(1)
const loading = ref(false)
const saving = ref(false)
const onlyNg = ref(false)
const query = ref<Record<string, any>>({ status: null, equipmentId: null })

const detailVisible = ref(false)
const detail = ref<any>(null)
const editable = ref(false)

function resultLabel(v?: string) {
  if (v === 'OK') return '正常'
  if (v === 'NG') return '异常'
  if (v === 'NA') return '不适用'
  return '未填'
}

function resultType(v?: string) {
  if (v === 'OK') return 'success'
  if (v === 'NG') return 'danger'
  if (v === 'NA') return 'info'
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
    const data = (await checkSheetApi.list({
      pageNum: pageNum.value,
      pageSize,
      status: query.value.status || undefined,
      equipmentId: query.value.equipmentId || undefined,
      only: onlyNg.value ? 'NG_UNHANDLED' : undefined
    })) as any
    records.value = data.records || []
    total.value = Number(data.total || 0)
  } catch {
    /* 拦截器已提示 */
  } finally {
    loading.value = false
  }
}

async function open(row: any, edit: boolean) {
  try {
    const data = (await checkSheetApi.get(row.id)) as any
    detail.value = data
    editable.value = edit && data.status === 'DRAFT'
    detailVisible.value = true
  } catch {
    /* 拦截器已提示 */
  }
}

function payload() {
  return (detail.value.results || []).map((r: any) => ({
    id: r.id,
    result: r.result || null,
    remark: r.remark || null
  }))
}

async function saveResults() {
  saving.value = true
  try {
    await checkSheetApi.saveResults(detail.value.id, payload())
    ElMessage.success('已保存草稿')
    await open(detail.value, true)
    await load(pageNum.value)
  } catch {
    /* 拦截器已提示 */
  } finally {
    saving.value = false
  }
}

async function submit() {
  const rows = (detail.value.results || []).filter((r: any) => r.result)
  const missing = (detail.value.results || []).filter((r: any) => r.required && !r.result)
  if (missing.length) {
    ElMessage.warning(`还有必检项没填：${missing.map((r: any) => r.itemName).join('、')}`)
    return
  }
  const ngNoRemark = (detail.value.results || []).filter((r: any) => r.result === 'NG' && !String(r.remark || '').trim())
  if (ngNoRemark.length) {
    ElMessage.warning(`异常项要写现场情况：${ngNoRemark.map((r: any) => r.itemName).join('、')}`)
    return
  }
  if (!rows.length) {
    ElMessage.warning('至少填一项结果')
    return
  }
  try {
    await ElMessageBox.confirm('提交后不能再修改（异常项仍可转维修任务）。确认提交？', '提交点检单', { type: 'warning' })
  } catch {
    return
  }
  saving.value = true
  try {
    await checkSheetApi.saveResults(detail.value.id, payload())
    await checkSheetApi.submit(detail.value.id)
    ElMessage.success('已提交')
    detailVisible.value = false
    await load(pageNum.value)
  } catch {
    /* 拦截器已提示 */
  } finally {
    saving.value = false
  }
}

async function convert(row: any) {
  try {
    await ElMessageBox.confirm(`把「${row.itemName}」的异常转成维修任务？转出后可在「设备保养任务」里开工与完成。`, '转维修任务', {
      type: 'warning'
    })
  } catch {
    return
  }
  try {
    const taskId = (await checkSheetApi.convertToTask(detail.value.id, row.id)) as any
    ElMessage.success(`已生成维修任务（id ${taskId}）`)
    await open(detail.value, false)
    await load(pageNum.value)
  } catch {
    /* 拦截器已提示 */
  }
}

async function remove(row: any) {
  try {
    await ElMessageBox.confirm(`删除草稿 ${row.docNo}？删除后同日期同班次可以重新生成。`, '删除点检单', { type: 'warning' })
  } catch {
    return
  }
  try {
    await checkSheetApi.delete(row.id)
    ElMessage.success('已删除')
    await load(pageNum.value)
  } catch {
    /* 拦截器已提示 */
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
  max-width: 820px;
}
.actions {
  display: flex;
  gap: 8px;
  flex-shrink: 0;
}
.filters {
  display: flex;
  gap: 8px;
  align-items: center;
  margin-bottom: 12px;
}
.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
.head {
  display: flex;
  gap: 16px;
  align-items: center;
  font-size: 13px;
  color: #606266;
  margin-bottom: 10px;
}
.ml4 {
  margin-left: 4px;
}
.none {
  color: #c0c4cc;
}
</style>
