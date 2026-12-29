<template>
  <el-card>
    <div class="toolbar">
      <el-radio-group v-model="type" @change="reload">
        <el-radio-button label="">全部</el-radio-button>
        <el-radio-button label="FORECAST">预测</el-radio-button>
        <el-radio-button label="INDEPENDENT">独立需求</el-radio-button>
      </el-radio-group>
      <el-select v-model="status" style="width: 130px; margin-left: 12px" @change="reload">
        <el-option label="全部状态" value="" />
        <el-option label="草稿" value="DRAFT" />
        <el-option label="生效" value="ACTIVE" />
        <el-option label="已作废" value="CANCELLED" />
      </el-select>
      <el-input v-model="keyword" placeholder="单号 / 物料编码 / 名称" clearable style="width: 230px; margin-left: 12px"
        @keyup.enter="reload" @clear="reload" />
      <el-date-picker v-model="range" type="daterange" unlink-panels value-format="YYYY-MM-DD"
        start-placeholder="需求日起" end-placeholder="需求日止" style="width: 260px; margin-left: 12px"
        @change="reload" />
      <el-button type="primary" style="margin-left: 12px" :loading="loading" @click="reload">查询</el-button>
      <el-button style="margin-left: 8px" @click="openCreate">新建</el-button>
    </div>

    <el-alert type="info" :closable="false" show-icon class="tip"
      title="需求池：销售订单优先冲销预测，独立需求不被冲销">
      <div class="tip-line">
        只有<b>生效</b>的单据进 MRP。预测在「需求日 ± 冲销窗口（默认 7 天）」内被同物料的销售订单冲销，
        冲销<b>每次计算实时做、不落库</b>——销售退单或改交期后刷新就恢复。
        同一物料同日既销售又预测时，销售单全额进需求，预测只进「冲销后剩余」的部分。
        每张预测的冲销来源可点「冲销明细」逐单核对。
      </div>
    </el-alert>

    <el-table :data="rows" v-loading="loading" border size="small" empty-text="没有需求单">
      <el-table-column prop="docNo" label="单号" min-width="150" />
      <el-table-column label="类型" width="92">
        <template #default="{ row }">
          <el-tag :type="row.demandType === 'FORECAST' ? 'warning' : 'success'" size="small" effect="plain">
            {{ row.demandType === 'FORECAST' ? '预测' : '独立需求' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="materialCode" label="物料编码" min-width="105" show-overflow-tooltip />
      <el-table-column prop="materialName" label="物料名称" min-width="120" show-overflow-tooltip />
      <el-table-column prop="demandDate" label="需求日" width="112" />
      <el-table-column label="数量" width="84" align="right">
        <template #default="{ row }"><span class="qty">{{ fmtQty(row.quantity) }}</span></template>
      </el-table-column>
      <el-table-column prop="unit" label="单位" width="56" align="center" />
      <el-table-column label="状态" width="84">
        <template #default="{ row }">
          <el-tag :type="statusTag(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" min-width="90" show-overflow-tooltip />
      <el-table-column label="操作" width="224" fixed="right" class-name="op-col col-actions">
        <template #default="{ row }">
          <el-button v-if="row.status === 'DRAFT'" link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button v-if="row.status === 'DRAFT'" link type="success" @click="activate(row)">生效</el-button>
          <el-button v-if="row.demandType === 'FORECAST' && row.status === 'ACTIVE'" link type="primary"
            @click="openConsumption(row)">冲销明细</el-button>
          <el-button v-if="row.status !== 'CANCELLED'" link type="warning" @click="cancel(row)">作废</el-button>
          <el-button v-if="row.status === 'DRAFT'" link type="danger" @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-pagination class="pager" layout="total, prev, pager, next" :total="total" :page-size="pageSize"
      :current-page="pageNum" @current-change="onPageChange" />

    <el-dialog v-model="formVisible" :title="form.id ? '编辑需求单' : '新建需求单'" width="540px">
      <el-form :model="form" label-width="90px">
        <el-form-item label="类型" required>
          <el-radio-group v-model="form.demandType" :disabled="!!form.id">
            <el-radio-button label="FORECAST">预测</el-radio-button>
            <el-radio-button label="INDEPENDENT">独立需求</el-radio-button>
          </el-radio-group>
          <div class="field-hint">{{ form.id ? '类型与单号前缀绑定，不可修改' : '预测会被销售订单冲销；独立需求不会被冲销' }}</div>
        </el-form-item>
        <el-form-item label="物料" required>
          <el-select v-model="form.materialId" filterable remote clearable :remote-method="searchMaterials"
            :loading="matLoading" placeholder="输入编码或名称搜索" style="width: 100%">
            <el-option v-for="m in materialOptions" :key="m.erpMaterialId"
              :label="`${m.code} / ${m.name}`" :value="m.erpMaterialId" />
          </el-select>
        </el-form-item>
        <el-form-item label="需求日" required>
          <el-date-picker v-model="form.demandDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="数量" required>
          <el-input-number v-model="form.quantity" :min="0.0001" :precision="4" :controls="false"
            style="width: 100%" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.remark" type="textarea" :rows="2" maxlength="200" show-word-limit />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="consumeVisible" title="预测冲销明细" size="560px">
      <div v-if="consume">
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="单号">{{ consume.docNo }}</el-descriptions-item>
          <el-descriptions-item label="物料">
            {{ consume.materialCode }} / {{ consume.materialName }}
          </el-descriptions-item>
          <el-descriptions-item label="需求日">{{ consume.demandDate }}</el-descriptions-item>
          <el-descriptions-item label="预测数量">{{ fmtQty(consume.quantity) }}</el-descriptions-item>
          <el-descriptions-item label="冲销窗口">{{ consume.consumeDays }} 天</el-descriptions-item>
          <el-descriptions-item label="已冲销">
            <span class="qty used">{{ consume.consumedQty == null ? '—' : fmtQty(consume.consumedQty) }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="剩余进入 MRP">
            <span class="qty left">{{ consume.remainingQty == null ? '—' : fmtQty(consume.remainingQty) }}</span>
          </el-descriptions-item>
        </el-descriptions>

        <el-alert v-if="consume.erpMissing" type="error" :closable="false" show-icon class="tip"
          title="销售数据未知：不能显示成「未被冲销」">
          <div class="tip-line">ERP 未配置或暂时不可用。请先确认开放平台连通性与 sales:read 权限。</div>
        </el-alert>

        <template v-else>
          <el-divider content-position="left">冲销来源（销售订单）</el-divider>
          <el-table :data="consume.hits" border size="small" empty-text="窗口内没有被销售订单冲销">
            <el-table-column prop="orderNo" label="销售订单" min-width="160" />
            <el-table-column prop="demandDate" label="需求日" width="115" />
            <el-table-column label="冲销量" width="110" align="right">
              <template #default="{ row }">{{ fmtQty(row.qty) }}</template>
            </el-table-column>
          </el-table>
          <div class="tip-line drawer-tip">
            冲销按「同一物料、需求日在窗口内」贪婪匹配：先冲日期最近的，同距离时更早的预测先冲。
            MRP 页的数字是本次查询区间内的结果，区间更小时可能与本页不同。
          </div>
        </template>
      </div>
    </el-drawer>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { mrpDemandApi } from '@/api/execution'
import { materialApi } from '@/api/material'

const type = ref('')
const status = ref('ACTIVE')
const keyword = ref('')
const range = ref<[string, string] | null>(null)
const rows = ref<any[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = ref(20)
const loading = ref(false)

const formVisible = ref(false)
const saving = ref(false)
const form = reactive<any>({ id: null, demandType: 'FORECAST', materialId: null, demandDate: '', quantity: 1, remark: '' })
const materialOptions = ref<any[]>([])
const matLoading = ref(false)

const consumeVisible = ref(false)
const consume = ref<any>(null)

onMounted(() => {
  reload()
  searchMaterials('')
})

function fmtQty(v: any) {
  if (v == null || v === '') return '—'
  const n = Number(v)
  if (Number.isNaN(n)) return String(v)
  return n.toLocaleString('zh-CN', { maximumFractionDigits: 4 })
}

function statusLabel(s: string) {
  return s === 'DRAFT' ? '草稿' : s === 'ACTIVE' ? '生效' : s === 'CANCELLED' ? '已作废' : s
}

function statusTag(s: string) {
  return s === 'ACTIVE' ? 'success' : s === 'CANCELLED' ? 'info' : 'warning'
}

async function reload() {
  loading.value = true
  try {
    const data: any = await mrpDemandApi.list({
      pageNum: pageNum.value,
      pageSize: pageSize.value,
      demandType: type.value || undefined,
      status: status.value || undefined,
      keyword: keyword.value || undefined,
      from: range.value?.[0] || undefined,
      to: range.value?.[1] || undefined
    })
    rows.value = data.records || []
    total.value = Number(data.total || 0)
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    loading.value = false
  }
}

function onPageChange(p: number) {
  pageNum.value = p
  reload()
}

async function searchMaterials(kw: string) {
  matLoading.value = true
  try {
    const data: any = await materialApi.list({ keyword: kw || undefined, pageNum: 1, pageSize: 50 })
    materialOptions.value = data.records || []
  } catch {
    /* 拦截器已提示 */
  } finally {
    matLoading.value = false
  }
}

function openCreate() {
  Object.assign(form, { id: null, demandType: 'FORECAST', materialId: null, demandDate: '', quantity: 1, remark: '' })
  formVisible.value = true
}

function openEdit(row: any) {
  Object.assign(form, {
    id: row.id,
    demandType: row.demandType,
    materialId: row.materialId,
    demandDate: row.demandDate,
    quantity: Number(row.quantity),
    remark: row.remark || ''
  })
  // 编辑的物料可能不在当前下拉里，补一条避免显示成 id
  if (!materialOptions.value.some((m: any) => String(m.erpMaterialId) === String(row.materialId))) {
    materialOptions.value = [
      { erpMaterialId: row.materialId, code: row.materialCode, name: row.materialName },
      ...materialOptions.value
    ]
  }
  formVisible.value = true
}

async function save() {
  if (!form.materialId) return ElMessage.warning('请选择物料')
  if (!form.demandDate) return ElMessage.warning('请选择需求日')
  if (!form.quantity || Number(form.quantity) <= 0) return ElMessage.warning('数量必须大于 0')
  saving.value = true
  try {
    const payload = {
      demandType: form.id ? undefined : form.demandType,
      materialId: form.materialId,
      demandDate: form.demandDate,
      quantity: form.quantity,
      remark: form.remark || undefined
    }
    if (form.id) {
      await mrpDemandApi.update(form.id, payload)
    } else {
      await mrpDemandApi.create(payload)
    }
    ElMessage.success('已保存（草稿，需生效后才进 MRP）')
    formVisible.value = false
    reload()
  } finally {
    saving.value = false
  }
}

async function activate(row: any) {
  await ElMessageBox.confirm(
    `生效后「${row.docNo}」（${fmtQty(row.quantity)}）会进入 MRP 需求计算，确定生效？`,
    '生效确认', { type: 'warning' }
  )
  await mrpDemandApi.activate(row.id)
  ElMessage.success('已生效')
  reload()
}

async function cancel(row: any) {
  await ElMessageBox.confirm(
    `作废后「${row.docNo}」不再进 MRP，单据保留留痕不可恢复。确定作废？`,
    '作废确认', { type: 'warning' }
  )
  await mrpDemandApi.cancel(row.id)
  ElMessage.success('已作废')
  reload()
}

async function remove(row: any) {
  await ElMessageBox.confirm(`删除草稿「${row.docNo}」？`, '删除确认', { type: 'warning' })
  await mrpDemandApi.remove(row.id)
  ElMessage.success('已删除')
  reload()
}

async function openConsumption(row: any) {
  consume.value = null
  consumeVisible.value = true
  try {
    consume.value = await mrpDemandApi.consumption(row.id)
  } catch {
    /* 拦截器已提示 */
  }
}
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  row-gap: 8px;
}

.tip {
  margin-top: 12px;
}

.tip-line {
  line-height: 1.7;
}

.qty {
  font-weight: 600;
}

.qty.used {
  color: var(--el-color-warning);
}

.qty.left {
  color: var(--el-color-primary);
}

.field-hint {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.5;
  margin-top: 4px;
}

.pager {
  margin-top: 12px;
  justify-content: flex-end;
}

.drawer-tip {
  margin-top: 12px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

:deep(.op-col .el-button + .el-button) {
  margin-left: 8px;
}
</style>
