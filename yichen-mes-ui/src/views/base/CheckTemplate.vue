<template>
  <el-card>
    <div class="toolbar">
      <span class="tip">
        点检模板 = 「每班该看哪几眼」：项目只写<b>文字判据</b>（如「油位在上下刻线之间」），不做数值上下限（数值判异是质量模块 SPC 的事）。
        一台设备可以有多套（班前 / 周末），<b>停用</b>后不能再生成点检单，历史单仍可查。改模板不影响已生成的单——
        项目名与判据在生成时已经快照进单据。
      </span>
      <div class="actions">
        <el-button type="primary" @click="openCreate">新增模板</el-button>
        <el-button @click="load(1)">刷新</el-button>
      </div>
    </div>

    <div class="filters">
      <el-select v-model="query.equipmentId" clearable filterable placeholder="全部设备" style="width: 210px" @change="load(1)">
        <el-option v-for="e in equipments" :key="e.id" :label="e.code + ' ' + e.name" :value="e.id" />
      </el-select>
      <el-select v-model="query.status" clearable placeholder="全部状态" style="width: 140px" @change="load(1)">
        <el-option label="启用" value="ENABLED" />
        <el-option label="停用" value="DISABLED" />
      </el-select>
      <el-input v-model="query.keyword" clearable placeholder="模板名称" style="width: 180px" @keyup.enter="load(1)" />
      <el-button @click="load(1)">查询</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column label="设备" min-width="190" show-overflow-tooltip>
        <template #default="{ row }">{{ row.equipmentCode }} {{ row.equipmentName }}</template>
      </el-table-column>
      <el-table-column prop="name" label="模板名称" min-width="150" show-overflow-tooltip />
      <el-table-column label="默认班次" width="110" align="center">
        <template #default="{ row }">{{ row.shiftCode || '不排班' }}</template>
      </el-table-column>
      <el-table-column label="项目数" width="90" align="center">
        <template #default="{ row }">{{ row.itemCount ?? 0 }}</template>
      </el-table-column>
      <el-table-column label="状态" width="90" align="center">
        <template #default="{ row }">
          <el-tag size="small" :type="row.status === 'ENABLED' ? 'success' : 'info'">
            {{ row.status === 'ENABLED' ? '启用' : '停用' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" min-width="140" show-overflow-tooltip>
        <template #default="{ row }">{{ row.remark || '—' }}</template>
      </el-table-column>
      <el-table-column label="操作" width="210" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button link type="primary" @click="openGenerate(row)">生成点检单</el-button>
          <el-button link type="danger" @click="remove(row)">删除</el-button>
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

    <!-- 新增 / 编辑模板（项目整单提交，顺序即 seq） -->
    <el-dialog v-model="formVisible" :title="form.id ? '编辑点检模板' : '新增点检模板'" width="840px">
      <el-form :model="form" label-width="96px">
        <el-form-item label="设备" required>
          <el-select v-model="form.equipmentId" filterable style="width: 100%" placeholder="选择设备" :disabled="!!form.id">
            <el-option v-for="e in equipments" :key="e.id" :label="e.code + ' ' + e.name" :value="e.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="模板名称" required>
          <el-input v-model="form.name" placeholder="如：班前点检 / 周末点检" maxlength="64" style="width: 260px" />
          <el-select v-model="form.shiftCode" clearable placeholder="默认班次（可空）" style="width: 180px; margin-left: 8px">
            <el-option v-for="s in shifts" :key="s" :label="s" :value="s" />
          </el-select>
          <el-select v-model="form.status" style="width: 120px; margin-left: 8px">
            <el-option label="启用" value="ENABLED" />
            <el-option label="停用" value="DISABLED" />
          </el-select>
        </el-form-item>
        <el-form-item label="点检项目" required>
          <div class="items">
            <div class="item-head">
              <span class="c-seq">序号</span>
              <span class="c-name">项目</span>
              <span class="c-std">判据（看到什么算正常）</span>
              <span class="c-method">方法</span>
              <span class="c-req">必检</span>
              <span class="c-op"></span>
            </div>
            <div v-for="(it, idx) in form.items" :key="idx" class="item-row">
              <span class="c-seq">{{ idx + 1 }}</span>
              <el-input v-model="it.name" class="c-name" maxlength="64" placeholder="如：油位" />
              <el-input v-model="it.standard" class="c-std" maxlength="200" placeholder="如：上下刻线之间" />
              <el-select v-model="it.method" class="c-method" placeholder="方法">
                <el-option label="目视" value="目视" />
                <el-option label="手感" value="手感" />
                <el-option label="听音" value="听音" />
                <el-option label="量具" value="量具" />
              </el-select>
              <el-switch v-model="it.required" class="c-req" />
              <span class="c-op">
                <el-button link type="primary" :disabled="idx === 0" @click="moveItem(idx, -1)">上移</el-button>
                <el-button link type="danger" @click="removeItem(idx)">删</el-button>
              </span>
            </div>
            <el-button link type="primary" @click="addItem">+ 添加项目</el-button>
          </div>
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

    <!-- 生成点检单 -->
    <el-dialog v-model="genVisible" title="生成点检单" width="460px">
      <el-form label-width="90px">
        <el-form-item label="模板">
          <span>{{ genRow?.equipmentCode }} · {{ genRow?.name }}</span>
        </el-form-item>
        <el-form-item label="点检日期" required>
          <el-date-picker v-model="genForm.checkDate" type="date" value-format="YYYY-MM-DD" style="width: 180px" />
        </el-form-item>
        <el-form-item label="班次">
          <el-select v-model="genForm.shiftCode" clearable placeholder="不排班" style="width: 180px">
            <el-option v-for="s in shifts" :key="s" :label="s" :value="s" />
          </el-select>
        </el-form-item>
        <el-alert type="info" :closable="false" show-icon
          title="同设备同日期同班次只能有一张点检单；要重开请先删掉草稿（已提交的不能删）。" />
      </el-form>
      <template #footer>
        <el-button @click="genVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="doGenerate">生成并去填写</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useRouter } from 'vue-router'
import { checkTemplateApi, equipmentApi } from '@/api/base'

const router = useRouter()
const pageSize = 20
const equipments = ref<any[]>([])
const records = ref<any[]>([])
const total = ref(0)
const pageNum = ref(1)
const loading = ref(false)
const saving = ref(false)
const query = ref<Record<string, any>>({ equipmentId: null, status: null, keyword: '' })
const shifts = ['08:00', '13:00', '16:00', '20:00', '23:00']

const formVisible = ref(false)
const form = ref<Record<string, any>>({ items: [] })
const genVisible = ref(false)
const genRow = ref<any>(null)
const genForm = ref<Record<string, any>>({ checkDate: '', shiftCode: null })

function today() {
  const d = new Date()
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`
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
    const data = (await checkTemplateApi.list({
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
  form.value = { id: null, equipmentId: null, name: '', shiftCode: null, status: 'ENABLED', remark: '', items: [blankItem()] }
  formVisible.value = true
}

async function openEdit(row: any) {
  try {
    const detail = (await checkTemplateApi.get(row.id)) as any
    form.value = {
      id: detail.id,
      equipmentId: detail.equipmentId,
      name: detail.name,
      shiftCode: detail.shiftCode || null,
      status: detail.status,
      remark: detail.remark || '',
      items: (detail.items || []).map((i: any) => ({ name: i.name, standard: i.standard, method: i.method, required: i.required !== false }))
    }
    formVisible.value = true
  } catch {
    /* 拦截器已提示 */
  }
}

function blankItem() {
  return { name: '', standard: '', method: '目视', required: true }
}

function addItem() {
  form.value.items.push(blankItem())
}

function removeItem(idx: number) {
  form.value.items.splice(idx, 1)
}

function moveItem(idx: number, delta: number) {
  const items = form.value.items
  const target = idx + delta
  if (target < 0 || target >= items.length) return
  const [row] = items.splice(idx, 1)
  items.splice(target, 0, row)
}

async function save() {
  if (!form.value.equipmentId) {
    ElMessage.warning('请选择设备')
    return
  }
  if (!form.value.name?.trim()) {
    ElMessage.warning('请填写模板名称')
    return
  }
  const items = (form.value.items || []).filter((i: any) => i.name?.trim())
  if (!items.length) {
    ElMessage.warning('至少填一个点检项目')
    return
  }
  saving.value = true
  const payload = {
    equipmentId: form.value.equipmentId,
    name: form.value.name.trim(),
    shiftCode: form.value.shiftCode || null,
    status: form.value.status,
    remark: form.value.remark || null,
    items: items.map((i: any) => ({ name: i.name.trim(), standard: i.standard || null, method: i.method || null, required: i.required !== false }))
  }
  try {
    if (form.value.id) {
      await checkTemplateApi.update(form.value.id, payload)
    } else {
      await checkTemplateApi.create(payload)
    }
    ElMessage.success('已保存（项目按当前顺序重排）')
    formVisible.value = false
    await load(form.value.id ? pageNum.value : 1)
  } catch {
    /* 拦截器已提示 */
  } finally {
    saving.value = false
  }
}

async function remove(row: any) {
  try {
    await ElMessageBox.confirm(`删除模板「${row.name}」？已生成的 ${row.itemCount ?? 0} 个项目一并删除，历史点检单不受影响。`, '删除模板', {
      type: 'warning'
    })
  } catch {
    return
  }
  try {
    await checkTemplateApi.remove(row.id)
    ElMessage.success('已删除')
    await load(pageNum.value)
  } catch {
    /* 拦截器已提示 */
  }
}

function openGenerate(row: any) {
  genRow.value = row
  genForm.value = { checkDate: today(), shiftCode: row.shiftCode || null }
  genVisible.value = true
}

async function doGenerate() {
  if (!genForm.value.checkDate) {
    ElMessage.warning('请选择点检日期')
    return
  }
  saving.value = true
  try {
    const sheet = (await checkTemplateApi.generate(genRow.value.id, {
      checkDate: genForm.value.checkDate,
      shiftCode: genForm.value.shiftCode || null
    })) as any
    ElMessage.success(`已生成 ${sheet.docNo}`)
    genVisible.value = false
    await router.push({ path: '/base/check-sheets' })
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
.items {
  width: 100%;
}
.item-head,
.item-row {
  display: flex;
  align-items: center;
  gap: 8px;
}
.item-head {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin-bottom: 4px;
}
.item-row {
  margin-bottom: 6px;
}
.c-seq {
  flex: none;
  width: 36px;
  text-align: center;
  color: var(--el-text-color-placeholder);
  font-size: 12px;
}
.c-name {
  flex: 1 1 130px;
  min-width: 120px;
}
.c-std {
  flex: 1.5 1 200px;
  min-width: 170px;
}
.c-method {
  flex: none;
  width: 96px;
}
.c-req {
  flex: none;
  width: 52px;
  text-align: center;
}
.c-op {
  flex: none;
  display: flex;
  align-items: center;
  justify-content: flex-end;
  white-space: nowrap;
}
.c-op .el-button + .el-button {
  margin-left: 4px;
}
.c-op .el-button {
  padding-left: 4px;
  padding-right: 4px;
}
</style>
