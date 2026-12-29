<template>
  <el-card>
    <div class="toolbar">
      <el-select v-model="status" placeholder="状态" clearable style="width: 140px" @change="load(1)">
        <el-option label="草稿" value="DRAFT" />
        <el-option label="生效" value="ACTIVE" />
        <el-option label="归档" value="ARCHIVED" />
      </el-select>
      <el-input
        v-model="keyword"
        placeholder="BOM 编号 / 名称 / 产品"
        clearable
        style="width: 220px; margin-left: 12px"
        @keyup.enter="load(1)"
      />
      <el-button type="primary" style="margin-left: 12px" @click="load(1)">查询</el-button>
      <el-button @click="reset">重置</el-button>
      <el-button type="primary" plain style="margin-left: auto" @click="openCreate">新建 BOM</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="code" label="BOM 编号" min-width="150" />
      <el-table-column prop="productCode" label="产品编码" min-width="120">
        <template #default="{ row }">{{ row.productCode || '-' }}</template>
      </el-table-column>
      <el-table-column prop="productName" label="产品名称" min-width="160">
        <template #default="{ row }">{{ row.productName || '-' }}</template>
      </el-table-column>
      <el-table-column prop="bomVersion" label="版本" width="90" />
      <el-table-column prop="baseQty" label="基准量" width="100" align="right" />
      <el-table-column prop="lineCount" label="行数" width="80" align="right" />
      <el-table-column prop="status" label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="statusType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="updatedTime" label="更新时间" min-width="170">
        <template #default="{ row }">{{ formatDateTime(row.updatedTime) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="300" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button link type="primary" @click="openExplode(row)">多级展开</el-button>
          <el-button v-if="row.status === 'DRAFT'" link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button v-if="row.status === 'DRAFT'" link type="success" @click="handlePublish(row)">发布</el-button>
          <el-button v-if="row.status === 'ACTIVE'" link type="warning" @click="handleArchive(row)">归档</el-button>
          <el-button v-if="row.status !== 'DRAFT'" link type="primary" @click="handleCopy(row)">复制</el-button>
          <el-button v-if="row.status === 'DRAFT'" link type="danger" @click="handleDelete(row)">删除</el-button>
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
      @size-change="onSizeChange"
    />

    <el-dialog
      v-model="formVisible"
      :title="form.id ? '编辑 BOM' : '新建 BOM'"
      width="1020px"
      :close-on-click-modal="false"
    >
      <el-form :model="form" label-width="100px">
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="产出物料" required>
              <el-select
                v-model="form.productMaterialId"
                filterable
                remote
                clearable
                :disabled="!!form.id"
                :remote-method="searchMaterial"
                :loading="materialLoading"
                placeholder="输入编码/名称搜索"
                style="width: 100%"
                @change="onProductChange"
              >
                <el-option
                  v-for="m in materialOptions"
                  :key="m.erpMaterialId"
                  :label="`${m.code} ${m.name}`"
                  :value="m.erpMaterialId"
                />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="工艺路线">
              <el-select
                v-model="form.routingId"
                clearable
                placeholder="可空"
                style="width: 100%"
                @change="onRoutingChange"
              >
                <el-option
                  v-for="r in routingOptions"
                  :key="r.id"
                  :label="`${r.code} ${r.name} ${r.routeVersion || ''}`"
                  :value="r.id"
                />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="BOM 编号" required>
              <el-input v-model="form.code" :disabled="!!form.id" placeholder="如 BOM-P100" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="版本" required>
              <el-input v-model="form.bomVersion" :disabled="!!form.id" placeholder="如 1.0" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="基准量" required>
              <el-input-number v-model="form.baseQty" :min="0.0001" :precision="4" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="24">
            <el-form-item label="名称">
              <el-input v-model="form.name" placeholder="留空自动取「产品名 + 版本」" />
            </el-form-item>
          </el-col>
        </el-row>

        <div class="line-title">
          组件明细
          <el-button link type="primary" @click="addLine">+ 添加组件</el-button>
        </div>
        <el-table :data="form.items" border size="small">
          <el-table-column label="行号" width="56" align="center">
            <template #default="{ $index }">{{ ($index + 1) * 10 }}</template>
          </el-table-column>
          <el-table-column label="组件物料" min-width="220">
            <template #default="{ row }">
              <el-select
                v-model="row.componentMaterialId"
                filterable
                remote
                clearable
                :remote-method="searchMaterial"
                :loading="materialLoading"
                placeholder="输入编码/名称搜索"
                style="width: 100%"
                @change="(val: any) => onComponentChange(row, val)"
              >
                <el-option
                  v-for="m in materialOptions"
                  :key="m.erpMaterialId"
                  :label="`${m.code} ${m.name}`"
                  :value="m.erpMaterialId"
                />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="单位" width="60" align="center">
            <template #default="{ row }">{{ row.unit || '-' }}</template>
          </el-table-column>
          <el-table-column label="单位用量" width="130">
            <template #default="{ row }">
              <el-input-number v-model="row.qtyPer" :min="0.0001" :precision="4" :controls="false" style="width: 100%" />
            </template>
          </el-table-column>
          <el-table-column label="损耗率" width="130">
            <template #default="{ row }">
              <el-input-number v-model="row.lossRate" :min="0" :max="0.99" :step="0.01" :precision="4" :controls="false" style="width: 100%" />
            </template>
          </el-table-column>
          <el-table-column label="关键件" width="72" align="center">
            <template #default="{ row }">
              <el-switch v-model="row.isKey" />
            </template>
          </el-table-column>
          <el-table-column label="倒冲" width="72" align="center">
            <template #default="{ row }">
              <el-switch v-model="row.backflush" />
            </template>
          </el-table-column>
          <el-table-column label="投入工序" width="140">
            <template #default="{ row }">
              <el-select
                v-model="row.operationSeq"
                clearable
                :disabled="!form.routingId"
                :placeholder="form.routingId ? '末工序' : '先选路线'"
                style="width: 100%"
              >
                <el-option
                  v-for="op in operationOptions"
                  :key="op.seq"
                  :label="`${op.seq} ${op.name}`"
                  :value="op.seq"
                />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="56" align="center">
            <template #default="{ $index }">
              <el-button link type="danger" @click="form.items.splice($index, 1)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
        <div class="hint">
          用量口径：每个基准产出的组件用量；发布后不可修改，需复制新版本。
          「投入工序」留空表示末工序投入（旧口径）；指定工序后，倒冲在该工序报工时按产出自动扣料，
          不需要人工领料。先选工艺路线才能指定工序。
        </div>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="explodeVisible" title="多级 BOM 展开" size="880px">
      <div class="explode-bar">
        <span class="explode-title">
          {{ explodeRow?.code }} / {{ explodeRow?.bomVersion }}
          {{ explodeResult?.rootMaterialCode || '' }} {{ explodeResult?.rootMaterialName || '' }}
        </span>
        <span class="explode-qty">
          产出数量
          <el-input-number v-model="explodeQty" :min="0.0001" :precision="4" size="small" style="width: 140px" />
          <el-button size="small" type="primary" :loading="explodeLoading" @click="runExplode">重新展开</el-button>
        </span>
      </div>
      <el-alert
        v-if="explodeResult && explodeResult.notes.length"
        type="info"
        :closable="false"
        show-icon
        style="margin-bottom: 12px"
      >
        <div v-for="(n, i) in explodeResult.notes" :key="i">{{ n }}</div>
      </el-alert>
      <div class="hint" v-if="explodeResult">
        共 {{ explodeResult.lines.length }} 行，最深 {{ explodeResult.maxLevel }} 层。
        自制件（有生效 BOM）会继续向下展开，采购件到此为止。
      </div>
      <el-table :data="explodeResult?.lines || []" v-loading="explodeLoading" border size="small" max-height="620">
        <el-table-column label="层级" width="90">
          <template #default="{ row }">
            <span :style="{ paddingLeft: (row.level - 1) * 16 + 'px' }">L{{ row.level }}</span>
          </template>
        </el-table-column>
        <el-table-column label="物料" min-width="220">
          <template #default="{ row }">
            <span :style="{ paddingLeft: (row.level - 1) * 16 + 'px' }">
              {{ row.materialCode }} {{ row.materialName || '' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column prop="unit" label="单位" width="70" align="center" />
        <el-table-column label="单位用量" width="110" align="right">
          <template #default="{ row }">{{ row.qtyPer }}</template>
        </el-table-column>
        <el-table-column label="损耗率" width="90" align="right">
          <template #default="{ row }">{{ row.lossRate }}</template>
        </el-table-column>
        <el-table-column label="需求数量" width="130" align="right">
          <template #default="{ row }">
            <b>{{ row.demandQty }}</b>
          </template>
        </el-table-column>
        <el-table-column label="类型" width="90">
          <template #default="{ row }">
            <el-tag v-if="row.makeOrBuy === 'MAKE'" type="warning" size="small">自制</el-tag>
            <el-tag v-else type="info" size="small">采购</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="投入工序" width="110">
          <template #default="{ row }">
            <span v-if="row.operationSeq">{{ row.operationSeq }}</span>
            <el-tag v-else type="info" size="small">末工序</el-tag>
          </template>
        </el-table-column>
      </el-table>
    </el-drawer>

    <el-drawer v-model="detailVisible" title="BOM 详情" size="720px">
      <template v-if="detail">
        <el-descriptions :column="2" border>
          <el-descriptions-item label="BOM 编号">{{ detail.header.code }}</el-descriptions-item>
          <el-descriptions-item label="版本">{{ detail.header.bomVersion }}</el-descriptions-item>
          <el-descriptions-item label="产品">
            {{ detail.productCode || '-' }} {{ detail.productName || '' }}
          </el-descriptions-item>
          <el-descriptions-item label="状态">
            <el-tag :type="statusType(detail.header.status)" size="small">
              {{ statusLabel(detail.header.status) }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="基准量">{{ detail.header.baseQty }}</el-descriptions-item>
          <el-descriptions-item label="单号">{{ detail.header.docNo }}</el-descriptions-item>
          <el-descriptions-item label="备注" :span="2">{{ detail.header.remark || '-' }}</el-descriptions-item>
        </el-descriptions>
        <div class="line-title">组件明细（{{ detail.lines.length }} 行）</div>
        <el-table :data="detail.lines" border size="small">
          <el-table-column prop="lineNo" label="行号" width="70" align="center" />
          <el-table-column prop="materialCode" label="组件编码" min-width="120" />
          <el-table-column prop="materialName" label="组件名称" min-width="150" />
          <el-table-column prop="unit" label="单位" width="80" align="center" />
          <el-table-column prop="qtyPer" label="单位用量" width="110" align="right" />
          <el-table-column prop="lossRate" label="损耗率" width="90" align="right" />
          <el-table-column label="关键件" width="80">
            <template #default="{ row }">{{ row.isKey ? '是' : '否' }}</template>
          </el-table-column>
          <el-table-column label="倒冲" width="80">
            <template #default="{ row }">
              <el-tag v-if="row.backflush" type="warning" size="small">倒冲</el-tag>
              <span v-else>-</span>
            </template>
          </el-table-column>
          <el-table-column label="投入工序" width="120">
            <template #default="{ row }">
              <span v-if="row.operationSeq">{{ row.operationSeq }} {{ row.operationName || '' }}</span>
              <el-tag v-else type="info" size="small">末工序</el-tag>
            </template>
          </el-table-column>
        </el-table>
      </template>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { formatDateTime } from '@/utils/datetime'
import { ElMessage, ElMessageBox } from 'element-plus'
import { bomApi } from '@/api/bom'
import { materialApi } from '@/api/material'
import { operationApi, routingApi } from '@/api/base'

const status = ref('')
const keyword = ref('')
const records = ref<any[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = ref(20)
const loading = ref(false)
const saving = ref(false)
const formVisible = ref(false)
const detailVisible = ref(false)
const detail = ref<any>(null)
const explodeVisible = ref(false)
const explodeLoading = ref(false)
const explodeQty = ref<number>(1)
const explodeRow = ref<any>(null)
const explodeResult = ref<any>(null)
const materialOptions = ref<any[]>([])
const materialLoading = ref(false)
const routingOptions = ref<any[]>([])
const operationOptions = ref<any[]>([])

const emptyForm = () => ({
  id: null,
  code: '',
  name: '',
  bomVersion: '1.0',
  productMaterialId: null,
  baseQty: 1,
  routingId: null,
  items: [] as any[]
})
const form = ref<any>(emptyForm())

function statusType(value: string) {
  return ({ DRAFT: 'info', ACTIVE: 'success', ARCHIVED: 'warning' } as any)[value] || 'info'
}

function statusLabel(value: string) {
  return ({ DRAFT: '草稿', ACTIVE: '生效', ARCHIVED: '归档' } as any)[value] || value
}

async function load(page = pageNum.value) {
  loading.value = true
  try {
    const data = (await bomApi.list({
      pageNum: page,
      pageSize: pageSize.value,
      status: status.value || undefined,
      keyword: keyword.value || undefined
    })) as any
    records.value = data.records
    total.value = Number(data.total)
    pageNum.value = page
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    loading.value = false
  }
}

function reset() {
  status.value = ''
  keyword.value = ''
  load(1)
}

function onSizeChange(size: number) {
  pageSize.value = size
  load(1)
}

async function searchMaterial(kw: string) {
  materialLoading.value = true
  try {
    const data = (await materialApi.list({ keyword: kw, pageNum: 1, pageSize: 20 })) as any
    materialOptions.value = data.records
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    materialLoading.value = false
  }
}

function onProductChange(val: any) {
  if (form.value.id) return
  if (!form.value.name) {
    const m = materialOptions.value.find((x) => x.erpMaterialId === val)
    if (m) form.value.name = `${m.name} ${form.value.bomVersion}`
  }
}

function onComponentChange(row: any, val: any) {
  const m = materialOptions.value.find((x) => x.erpMaterialId === val)
  row.unit = m ? m.unit : ''
  if (!row.qtyPer) row.qtyPer = 1
  if (row.lossRate == null) row.lossRate = 0
}

function addLine() {
  form.value.items.push({ componentMaterialId: null, qtyPer: 1, lossRate: 0, isKey: false, backflush: false, unit: '' })
}

function openCreate() {
  form.value = emptyForm()
  materialOptions.value = []
  formVisible.value = true
}

async function openEdit(row: any) {
  const data = (await bomApi.detail(row.id)) as any
  form.value = {
    id: data.header.id,
    code: data.header.code,
    name: data.header.name,
    bomVersion: data.header.bomVersion,
    productMaterialId: data.header.productMaterialId,
    baseQty: Number(data.header.baseQty),
    routingId: data.header.routingId,
    remark: data.header.remark,
    items: data.lines.map((l: any) => ({
      componentMaterialId: l.componentMaterialId,
      qtyPer: Number(l.qtyPer),
      lossRate: Number(l.lossRate ?? 0),
      isKey: !!l.isKey,
      backflush: !!l.backflush,
      operationSeq: l.operationSeq ?? null,
      unit: l.unit
    }))
  }
  // 回填下拉显示
  materialOptions.value = [
    { erpMaterialId: data.header.productMaterialId, code: data.productCode, name: data.productName }
  ].concat(data.lines.map((l: any) => ({
    erpMaterialId: l.componentMaterialId, code: l.materialCode, name: l.materialName, unit: l.unit
  })))
  // 回填投入工序下拉：工序名来自行数据，选项按当前路线拉
  await loadOperations(data.header.routingId)
  formVisible.value = true
}

/** 换路线：工序选项重载，已选的工序序号可能不属于新路线，统一清空 */
async function onRoutingChange(val: any) {
  form.value.items.forEach((i: any) => { i.operationSeq = null })
  await loadOperations(val)
}

async function openDetail(row: any) {
  detail.value = (await bomApi.detail(row.id)) as any
  detailVisible.value = true
}

async function save() {
  if (!form.value.productMaterialId) {
    ElMessage.warning('请选择产出物料')
    return
  }
  if (!form.value.code || !form.value.bomVersion) {
    ElMessage.warning('BOM 编号与版本不能为空')
    return
  }
  if (form.value.items.some((i: any) => !i.componentMaterialId)) {
    ElMessage.warning('组件明细存在未选择物料的空行')
    return
  }
  const payload = {
    code: form.value.code,
    name: form.value.name,
    bomVersion: form.value.bomVersion,
    productMaterialId: form.value.productMaterialId,
    baseQty: form.value.baseQty,
    routingId: form.value.routingId,
    items: form.value.items.map((i: any) => ({
      componentMaterialId: i.componentMaterialId,
      qtyPer: i.qtyPer,
      lossRate: i.lossRate,
      isKey: i.isKey,
      backflush: i.backflush,
      operationSeq: i.operationSeq ?? null
    }))
  }
  saving.value = true
  try {
    if (form.value.id) {
      await bomApi.update(form.value.id, payload)
    } else {
      await bomApi.create(payload)
    }
    ElMessage.success('保存成功')
    formVisible.value = false
    load()
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    saving.value = false
  }
}

async function handlePublish(row: any) {
  try {
    await ElMessageBox.confirm(
      `发布后 BOM ${row.code} / ${row.bomVersion} 生效且不可修改，确认发布？`,
      '发布确认',
      { type: 'warning' }
    )
  } catch {
    return
  }
  try {
    await bomApi.publish(row.id)
    ElMessage.success('已发布')
    load()
  } catch {
    /* 请求拦截器已统一提示（如已有生效 BOM） */
  }
}

async function handleArchive(row: any) {
  try {
    await ElMessageBox.confirm(`归档后不可再发布，确认归档 ${row.code} / ${row.bomVersion}？`, '归档确认', {
      type: 'warning'
    })
  } catch {
    return
  }
  try {
    await bomApi.archive(row.id)
    ElMessage.success('已归档')
    load()
  } catch {
    /* 请求拦截器已统一提示 */
  }
}

async function handleCopy(row: any) {
  let version = ''
  try {
    const result = await ElMessageBox.prompt('新版本号（留空自动末位 +1）', '复制新版本', {
      inputPlaceholder: '如 1.1',
      inputValue: ''
    })
    version = (result as any).value || ''
  } catch {
    return
  }
  try {
    await bomApi.copy(row.id, version || undefined)
    ElMessage.success('已复制为草稿')
    load()
  } catch {
    /* 请求拦截器已统一提示（版本重复等） */
  }
}

async function openExplode(row: any) {
  explodeRow.value = row
  explodeQty.value = Number(row.baseQty) > 0 ? Number(row.baseQty) : 1
  explodeResult.value = null
  explodeVisible.value = true
  await runExplode()
}

async function runExplode() {
  if (!explodeRow.value) return
  explodeLoading.value = true
  try {
    explodeResult.value = await bomApi.explode(explodeRow.value.id, explodeQty.value)
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    explodeLoading.value = false
  }
}

async function handleDelete(row: any) {
  try {
    await ElMessageBox.confirm(`删除草稿 ${row.code} / ${row.bomVersion}？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await bomApi.remove(row.id)
    ElMessage.success('已删除')
    load()
  } catch {
    /* 请求拦截器已统一提示 */
  }
}

async function loadOperations(routingId: any) {
  if (!routingId) {
    operationOptions.value = []
    return
  }
  try {
    const data = (await operationApi.list({ pageNum: 1, pageSize: 200, routingId })) as any
    operationOptions.value = (data.records || []).filter((o: any) => o.seq != null)
  } catch {
    operationOptions.value = []
  }
}

async function loadRoutings() {
  try {
    const data = (await routingApi.list({ pageNum: 1, pageSize: 200 })) as any
    routingOptions.value = data.records
  } catch {
    /* 请求拦截器已统一提示 */
  }
}

onMounted(() => {
  load(1)
  loadRoutings()
})
</script>

<style scoped>
.explode-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 10px;
}
.explode-title {
  font-weight: 600;
}
.explode-qty {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  color: var(--el-text-color-secondary);
}
</style>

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
.line-title {
  margin: 16px 0 8px;
  font-weight: 500;
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.hint {
  margin-top: 8px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
</style>
