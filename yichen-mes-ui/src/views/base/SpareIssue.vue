<template>
  <el-card>
    <div class="toolbar">
      <span class="tip">
        设备备件领用 = 「修这台设备用掉了什么件、花了多少钱」。<b>库存权威在 ERP</b>：点「出库」才真正扣 ERP 库存，
        金额一律取 ERP 返回的成本。可以挂一张保养/维修任务把成本归到它头上（任务必须同设备）；
        不挂任务就是日常备件消耗。<b>部分成功是正常结局</b>——成功的行已经出库不会重发，补齐库存后再点一次「出库」即可。
      </span>
      <div class="actions">
        <el-button type="primary" @click="openCreate">新增领用单</el-button>
        <el-button @click="load(pageNum)">刷新</el-button>
      </div>
    </div>

    <div class="filters">
      <el-select v-model="query.equipmentId" clearable filterable placeholder="全部设备" style="width: 210px" @change="load(1)">
        <el-option v-for="e in equipments" :key="e.id" :label="e.code + ' ' + e.name" :value="e.id" />
      </el-select>
      <el-select v-model="query.status" clearable placeholder="全部状态" style="width: 140px" @change="load(1)">
        <el-option label="草稿" value="DRAFT" />
        <el-option label="已出库" value="ISSUED" />
      </el-select>
      <el-input v-model="query.keyword" clearable placeholder="单号 / 任务单号" style="width: 190px" @keyup.enter="load(1)" />
      <el-button @click="load(1)">查询</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="单号" width="150" show-overflow-tooltip />
      <el-table-column label="设备" min-width="130" show-overflow-tooltip>
        <template #default="{ row }">{{ row.equipmentCode }} {{ row.equipmentName }}</template>
      </el-table-column>
      <el-table-column label="关联任务" width="140" show-overflow-tooltip>
        <template #default="{ row }">{{ row.maintTaskNo || '—' }}</template>
      </el-table-column>
      <el-table-column label="行数" width="64" align="center">
        <template #default="{ row }">{{ row.lineCount ?? 0 }}</template>
      </el-table-column>
      <el-table-column label="已出库" width="84" align="center">
        <template #default="{ row }">{{ row.issuedCount ?? 0 }}/{{ row.lineCount ?? 0 }}</template>
      </el-table-column>
      <el-table-column label="成本" width="104" align="right">
        <template #default="{ row }">{{ row.totalAmount == null ? '—' : money(row.totalAmount) }}</template>
      </el-table-column>
      <el-table-column label="状态" width="84" align="center">
        <template #default="{ row }">
          <el-tag size="small" :type="row.status === 'ISSUED' ? 'success' : 'info'">
            {{ row.status === 'ISSUED' ? '已出库' : '草稿' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="创建时间" width="150" show-overflow-tooltip>
        <template #default="{ row }">{{ (row.createdTime || '').replace('T', ' ').slice(0, 16) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="224" fixed="right" class-name="col-actions">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">明细</el-button>
          <el-button v-if="row.status === 'DRAFT'" link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button v-if="row.status === 'DRAFT'" link type="warning" @click="doIssue(row)">出库</el-button>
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

    <!-- 新增 / 编辑 -->
    <el-dialog v-model="formVisible" :title="form.id ? '编辑备件领用单' : '新增备件领用单'" width="820px">
      <el-form :model="form" label-width="96px">
        <el-form-item label="设备" required>
          <el-select v-model="form.equipmentId" filterable style="width: 100%" placeholder="选择设备"
            :disabled="!!form.id" @change="onEquipmentChange">
            <el-option v-for="e in equipments" :key="e.id" :label="e.code + ' ' + e.name" :value="e.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="关联任务">
          <el-select v-model="form.maintTaskId" clearable filterable style="width: 320px"
            placeholder="不挂任务（日常消耗）" :disabled="!form.equipmentId">
            <el-option v-for="t in tasks" :key="t.id" :label="t.docNo + ' ' + (t.title || '')" :value="t.id" />
          </el-select>
          <span class="hint">只列同设备未取消的任务；已完成的任务可以补记备件成本</span>
        </el-form-item>
        <el-form-item label="备件明细" required>
          <div class="items">
            <div class="item-head">
              <span class="c-no">序号</span>
              <span class="c-mat">物料</span>
              <span class="c-qty">数量</span>
              <span class="c-unit">单位</span>
              <span class="c-op"></span>
            </div>
            <div v-for="(it, idx) in form.lines" :key="idx" class="item-row">
              <span class="c-no">{{ idx + 1 }}</span>
              <el-select v-model="it.materialId" class="c-mat" filterable remote :remote-method="searchMaterials"
                placeholder="搜索物料编码/名称" @change="(v: any) => onMaterialChange(idx, v)">
                <el-option v-for="m in materialOptions" :key="m.erpMaterialId"
                  :label="m.code + ' ' + m.name" :value="m.erpMaterialId" />
              </el-select>
              <el-input-number v-model="it.quantity" class="c-qty" :min="0.0001" :precision="4" :step="1" />
              <span class="c-unit">{{ it.unit || '—' }}</span>
              <span class="c-op">
                <el-button link type="danger" @click="form.lines.splice(idx, 1)">删</el-button>
              </span>
            </div>
            <el-button link type="primary" @click="addLine">+ 添加备件行</el-button>
          </div>
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.remark" type="textarea" :rows="2" maxlength="500" />
        </el-form-item>
        <el-alert type="info" :closable="false" show-icon
          title="保存只是草稿，不扣库存。点「出库」才真正调 ERP 出库并回写成本；出库成功后单据不可改不可删。" />
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <!-- 明细 -->
    <el-dialog v-model="detailVisible" :title="'备件领用单 ' + (detail.docNo || '')" width="860px">
      <el-descriptions :column="3" border size="small">
        <el-descriptions-item label="设备">{{ detail.equipmentCode }} {{ detail.equipmentName }}</el-descriptions-item>
        <el-descriptions-item label="关联任务">{{ detail.maintTaskNo || '—' }}</el-descriptions-item>
        <el-descriptions-item label="状态">{{ detail.status === 'ISSUED' ? '已出库' : '草稿' }}</el-descriptions-item>
        <el-descriptions-item label="合计成本">{{ detail.totalAmount == null ? '—' : money(detail.totalAmount) }}</el-descriptions-item>
        <el-descriptions-item label="出库时间">
          {{ detail.issuedAt ? detail.issuedAt.replace('T', ' ').slice(0, 16) : '—' }}
        </el-descriptions-item>
        <el-descriptions-item label="备注">{{ detail.remark || '—' }}</el-descriptions-item>
      </el-descriptions>
      <el-table :data="detail.lines || []" border size="small" style="margin-top: 12px">
        <el-table-column prop="lineNo" label="#" width="56" align="center" />
        <el-table-column label="物料" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">{{ row.materialCode }} {{ row.materialName }}</template>
        </el-table-column>
        <el-table-column prop="quantity" label="数量" width="100" align="right" />
        <el-table-column prop="unit" label="单位" width="80" align="center" />
        <el-table-column label="单价" width="110" align="right">
          <template #default="{ row }">{{ row.unitCost == null ? '—' : money(row.unitCost) }}</template>
        </el-table-column>
        <el-table-column label="成本" width="120" align="right">
          <template #default="{ row }">{{ row.costAmount == null ? '—' : money(row.costAmount) }}</template>
        </el-table-column>
        <el-table-column label="出库" width="90" align="center">
          <template #default="{ row }">
            <el-tag size="small" :type="row.issued ? 'success' : 'info'">{{ row.issued ? '已出库' : '未出库' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="erpBizNo" label="ERP 流水" width="150" show-overflow-tooltip />
      </el-table>
      <template #footer>
        <el-button @click="detailVisible = false">关闭</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { equipmentApi, maintTaskApi, spareIssueApi } from '@/api/base'
import { materialApi } from '@/api/material'

const pageSize = 20
const equipments = ref<any[]>([])
const tasks = ref<any[]>([])
const materialOptions = ref<any[]>([])
const records = ref<any[]>([])
const total = ref(0)
const pageNum = ref(1)
const loading = ref(false)
const saving = ref(false)
const query = ref<Record<string, any>>({ equipmentId: null, status: null, keyword: '' })

const formVisible = ref(false)
const form = ref<Record<string, any>>({ lines: [] })
const detailVisible = ref(false)
const detail = ref<any>({})

function money(v: any) {
  return '¥' + Number(v || 0).toFixed(2)
}

async function loadEquipments() {
  try {
    const data = (await equipmentApi.list({ pageNum: 1, pageSize: 500 })) as any
    equipments.value = data.records || []
  } catch {
    /* 下拉取不到不阻塞列表 */
  }
}

async function loadTasks(equipmentId: string) {
  tasks.value = []
  if (!equipmentId) return
  try {
    const data = (await maintTaskApi.list({ pageNum: 1, pageSize: 200, equipmentId })) as any
    tasks.value = (data.records || []).filter((t: any) => t.status !== 'CANCELED')
  } catch {
    /* 同上 */
  }
}

async function searchMaterials(keyword: string) {
  try {
    const data = (await materialApi.list({ pageNum: 1, pageSize: 50, keyword })) as any
    materialOptions.value = data.records || []
  } catch {
    /* 同上 */
  }
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = (await spareIssueApi.list({
      pageNum: pageNum.value,
      pageSize,
      equipmentId: query.value.equipmentId || undefined,
      status: query.value.status || undefined,
      keyword: query.value.keyword || undefined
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
  form.value = { id: null, equipmentId: null, maintTaskId: null, remark: '', lines: [blankLine()] }
  tasks.value = []
  formVisible.value = true
}

async function openEdit(row: any) {
  try {
    const d = (await spareIssueApi.get(row.id)) as any
    form.value = {
      id: d.id,
      equipmentId: d.equipmentId,
      maintTaskId: d.maintTaskId || null,
      remark: d.remark || '',
      lines: (d.lines || []).map((l: any) => ({
        materialId: l.materialId, materialCode: l.materialCode, materialName: l.materialName,
        unit: l.unit, quantity: Number(l.quantity)
      }))
    }
    materialOptions.value = form.value.lines.map((l: any) => ({
      erpMaterialId: l.materialId, code: l.materialCode, name: l.materialName
    }))
    await loadTasks(d.equipmentId)
    formVisible.value = true
  } catch {
    /* 拦截器已提示 */
  }
}

function blankLine() {
  return { materialId: null, materialCode: '', materialName: '', unit: '', quantity: 1 }
}

function addLine() {
  form.value.lines.push(blankLine())
}

async function onEquipmentChange(id: string) {
  form.value.maintTaskId = null
  await loadTasks(id)
}

function onMaterialChange(idx: number, erpMaterialId: number) {
  const m = materialOptions.value.find((x: any) => x.erpMaterialId === erpMaterialId)
  if (m) {
    form.value.lines[idx].materialCode = m.code
    form.value.lines[idx].materialName = m.name
    form.value.lines[idx].unit = m.unit
  }
}

async function save() {
  if (!form.value.equipmentId) {
    ElMessage.warning('请选择设备')
    return
  }
  const lines = (form.value.lines || []).filter((l: any) => l.materialId)
  if (!lines.length) {
    ElMessage.warning('至少填一行备件')
    return
  }
  saving.value = true
  try {
    const body = {
      equipmentId: form.value.equipmentId,
      maintTaskId: form.value.maintTaskId || null,
      remark: form.value.remark || null,
      lines: lines.map((l: any) => ({ materialId: l.materialId, quantity: l.quantity }))
    }
    if (form.value.id) {
      await spareIssueApi.update(form.value.id, body)
      ElMessage.success('已保存')
    } else {
      const created = (await spareIssueApi.create(body)) as any
      ElMessage.success('已建草稿 ' + created.docNo)
    }
    formVisible.value = false
    load(form.value.id ? pageNum.value : 1)
  } catch {
    /* 拦截器已提示 */
  } finally {
    saving.value = false
  }
}

async function doIssue(row: any) {
  try {
    await ElMessageBox.confirm(
      `确认对 ${row.docNo} 执行 ERP 出库？出库后库存立即变动，成功行不可撤销。`, '出库确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    const outcome = (await spareIssueApi.issue(row.id)) as any
    if (outcome.allIssued) {
      ElMessage.success(outcome.message)
    } else {
      // 部分成功用长消息展示失败明细，别让用户以为整单失败
      ElMessageBox.alert(outcome.message, '部分行出库失败', { type: 'warning' })
    }
    load(pageNum.value)
  } catch {
    /* 拦截器已提示 */
  }
}

async function remove(row: any) {
  try {
    await ElMessageBox.confirm(`确认删除草稿 ${row.docNo}？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await spareIssueApi.remove(row.id)
    ElMessage.success('已删除')
    load(pageNum.value)
  } catch {
    /* 拦截器已提示（已有行出库会报 30003） */
  }
}

async function openDetail(row: any) {
  try {
    detail.value = (await spareIssueApi.get(row.id)) as any
    detailVisible.value = true
  } catch {
    /* 拦截器已提示 */
  }
}

onMounted(async () => {
  await loadEquipments()
  await searchMaterials('')
  load(1)
})
</script>

<style scoped>
.toolbar {
  display: flex;
  gap: 16px;
  align-items: flex-start;
  justify-content: space-between;
  margin-bottom: 12px;
}
.tip {
  font-size: 12px;
  line-height: 1.7;
  color: var(--el-text-color-secondary);
  max-width: 900px;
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
  flex-wrap: wrap;
}
.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
.hint {
  margin-left: 8px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.items {
  width: 100%;
}
.item-head,
.item-row {
  display: flex;
  gap: 8px;
  align-items: center;
  margin-bottom: 6px;
}
.item-head {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.c-no {
  width: 44px;
  text-align: center;
  flex-shrink: 0;
}
.c-mat {
  flex: 1;
}
.c-qty {
  width: 140px;
  flex-shrink: 0;
}
.c-unit {
  width: 60px;
  text-align: center;
  flex-shrink: 0;
}
.c-op {
  width: 60px;
  text-align: right;
  flex-shrink: 0;
}
</style>
