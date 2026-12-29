<template>
  <div>
    <el-card class="filter-card" shadow="never">
      <div class="filter-bar">
        <span class="filter-label">工艺路线</span>
        <el-select
          v-model="routingId"
          clearable
          filterable
          placeholder="全部路线"
          style="width: 260px"
          @change="onRoutingChange"
        >
          <el-option
            v-for="r in routings"
            :key="r.id"
            :label="`${r.code} / ${r.name}`"
            :value="r.id"
          />
        </el-select>
        <span class="filter-tip">
          归属车间留空 = 不限，排程全厂按类型挑工位；指定车间的工序只在该车间内挑，车间里没有可用工位就不排<br />
          人工费率按「元/小时」维护在本工序上；留空 = 取全局默认
          <code>yichen.mes.cost.default-labor-rate</code>，两处都为 0 则该工序不计人工
        </span>
      </div>
    </el-card>

    <CrudList
      ref="listRef"
      :api="operationApi"
      :columns="columns"
      :form-fields="formFields"
      :empty-form="emptyForm"
      :extra-query="extraQuery"
      :before-save="beforeSave"
    >
      <template #toolbar>
        <span v-if="currentRoutingLabel" class="current-routing">{{ currentRoutingLabel }}</span>
      </template>
    </CrudList>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import CrudList from './CrudList.vue'
import { operationApi, routingApi, supplierOptionApi, workshopApi } from '@/api/base'

const route = useRoute()
const router = useRouter()

const listRef = ref<any>(null)
const routings = ref<any[]>([])
const workshops = ref<any[]>([])
/** 外协供应商候选（M118）：来自 ERP 实时查询，首屏拉前 50 个，输入时按关键词远程筛 */
const suppliers = ref<any[]>([])
const supplierLoading = ref(false)
/** 当前筛选的路线（null = 全部）；初始值来自 URL 的 routingId，便于从工艺路线页带参跳进来 */
const routingId = ref<any>(route.query.routingId ? String(route.query.routingId) : null)

const currentRoutingLabel = computed(() => {
  const hit = routings.value.find((r) => String(r.id) === String(routingId.value))
  return hit ? `当前路线：${hit.code} / ${hit.name}` : ''
})

/** 附加筛选：只有选了路线才按路线过滤（后端 routingId 可选） */
const extraQuery = computed(() => (routingId.value ? { routingId: routingId.value } : {}))

const columns: any[] = [
  { prop: 'seq', label: '序号', minWidth: 56 },
  {
    prop: 'workshopId',
    label: '车间',
    minWidth: 110,
    format: (row: any) => workshopLabel(row.workshopId)
  },
  { prop: 'code', label: '工序编码', minWidth: 110 },
  { prop: 'name', label: '工序名称', minWidth: 120 },
  {
    prop: 'stdMinutes',
    label: '标准工时(分)',
    minWidth: 104,
    format: (row: any) => (row.stdMinutes == null ? '—' : String(row.stdMinutes))
  },
  {
    prop: 'laborRate',
    label: '人工费率(元/时)',
    minWidth: 124,
    format: (row: any) => (row.laborRate == null ? '默认' : String(row.laborRate))
  },
  {
    prop: 'isKeyOperation',
    label: '关键工序',
    minWidth: 84,
    format: (row: any) => (row.isKeyOperation ? '是' : '否')
  },
  {
    prop: 'inspectionRequired',
    label: '必检',
    minWidth: 64,
    format: (row: any) => (row.inspectionRequired ? '是' : '否')
  },
  {
    prop: 'isOutsourced',
    label: '委外',
    minWidth: 150,
    format: (row: any) => outsourceText(row)
  },
  { prop: 'status', label: '状态', minWidth: 84 }
]

const formFields = computed<any[]>(() => [
  {
    prop: 'routingId',
    label: '工艺路线',
    required: true,
    type: 'select',
    options: routings.value.map((r) => ({ label: `${r.code} / ${r.name}`, value: r.id }))
  },
  { prop: 'seq', label: '工序序号', required: true, type: 'number', placeholder: '10 / 20 / 30…' },
  { prop: 'code', label: '工序编码', required: true, placeholder: '如 OP-10' },
  { prop: 'name', label: '工序名称', required: true, placeholder: '如 下料' },
  {
    prop: 'workshopId',
    label: '归属车间',
    type: 'select',
    clearable: true,
    placeholder: '空 = 不限，全厂按类型挑工位',
    options: workshops.value.map((w) => ({ label: `${w.code} / ${w.name}`, value: w.id }))
  },
  { prop: 'stdMinutes', label: '标准工时', type: 'number', precision: 4, suffix: '分钟' },
  { prop: 'laborRate', label: '人工费率', type: 'number', precision: 4, suffix: '元/小时' },
  { prop: 'isKeyOperation', label: '关键工序', type: 'switch' },
  { prop: 'inspectionRequired', label: '必检', type: 'switch' },
  // M118 委外：勾了才出供应商/单价/提前期；供应商下拉实时拉 ERP（MES 不落镜像）
  { prop: 'isOutsourced', label: '委外加工', type: 'switch' },
  {
    prop: 'subcontractSupplierId',
    label: '外协供应商',
    required: true,
    type: 'select',
    clearable: true,
    filterable: true,
    remote: true,
    loading: supplierLoading.value,
    remoteMethod: (keyword: string) => loadSuppliers(keyword),
    options: suppliers.value.map((s) => ({ label: `${s.code} / ${s.name}`, value: s.id })),
    visibleWhen: (f: any) => f.isOutsourced === true
  },
  {
    prop: 'subcontractPrice',
    label: '加工费单价',
    type: 'number',
    precision: 4,
    suffix: '元/件',
    visibleWhen: (f: any) => f.isOutsourced === true
  },
  {
    prop: 'subcontractLeadDays',
    label: '外协提前期',
    type: 'number',
    suffix: '天',
    visibleWhen: (f: any) => f.isOutsourced === true
  },
  { prop: 'workInstruction', label: '作业指导' },
  { prop: 'remark', label: '备注' }
])

const emptyForm = {
  routingId: null,
  seq: null,
  code: '',
  name: '',
  workshopId: null,
  stdMinutes: null,
  laborRate: null,
  isKeyOperation: false,
  inspectionRequired: false,
  isOutsourced: false,
  subcontractSupplierId: null,
  subcontractSupplierName: '',
  subcontractPrice: 0,
  subcontractLeadDays: 0,
  workInstruction: '',
  remark: ''
}

/**
 * 保存前把供应商名冗余进表（列表要显示名字，MES 不落供应商镜像只能存冗余）。
 * 取消委外时四列清零：与后端 normalizeOutsource 一致，避免残留单价被 M119 当成在用委外价。
 */
function beforeSave(form: Record<string, any>) {
  if (form.isOutsourced !== true) {
    return {
      ...form,
      subcontractSupplierId: null,
      subcontractSupplierName: '',
      subcontractPrice: 0,
      subcontractLeadDays: 0
    }
  }
  const hit = suppliers.value.find((s) => String(s.id) === String(form.subcontractSupplierId))
  return { ...form, subcontractSupplierName: hit ? hit.name : form.subcontractSupplierName || '' }
}

async function loadSuppliers(keyword = '') {
  supplierLoading.value = true
  try {
    const data: any = await supplierOptionApi.options({ keyword: keyword || undefined })
    suppliers.value = Array.isArray(data) ? data : []
    if (!suppliers.value.length && keyword) {
      ElMessage.warning('ERP 没查到匹配的供应商（或暂时不可用），可换个关键词再试')
    }
  } catch {
    /* 请求拦截器已统一提示：供应商拉不到不影响工序列表，只是下拉为空 */
  } finally {
    supplierLoading.value = false
  }
}

/** 委外列：未委外显示 —；委外显示「供应商 · ¥单价/件」 */
function outsourceText(row: any) {
  if (!row.isOutsourced) {
    return '—'
  }
  const name = row.subcontractSupplierName || (row.subcontractSupplierId == null ? '未选供应商' : String(row.subcontractSupplierId))
  return `${name} · ¥${row.subcontractPrice == null ? 0 : row.subcontractPrice}/件`
}

function onRoutingChange() {
  // 筛选条件同步进 URL：刷新/后退都还在同一路线，也方便从工单页贴链接
  router.replace({ query: routingId.value ? { routingId: String(routingId.value) } : {} })
  listRef.value?.load()
}

/** 车间列：空 = 不限车间（APS 全厂按类型挑工位） */
function workshopLabel(id?: any) {
  if (id == null) {
    return '不限'
  }
  const hit = workshops.value.find((w) => String(w.id) === String(id))
  return hit ? hit.name : String(id)
}

async function loadWorkshops() {
  try {
    const data: any = await workshopApi.list({ pageNum: 1, pageSize: 200 })
    workshops.value = data.records || []
  } catch {
    /* 车间拉不到只影响下拉与「车间」列的文字，不阻塞工序列表 */
  }
}

async function loadRoutings() {
  try {
    const data: any = await routingApi.list({ pageNum: 1, pageSize: 200 })
    routings.value = data.records || []
  } catch {
    /* 路由列表拉不到不阻塞页面：只是下拉为空，工序列表仍可查 */
  }
}

onMounted(() => {
  loadRoutings()
  loadWorkshops()
  loadSuppliers()
  // URL 里带了路线就把它预选上（列表由 CrudList 自己按 extraQuery 加载）
})
</script>

<style scoped>
.filter-card { margin-bottom: 12px; }
.filter-bar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.filter-label { font-size: 13px; color: var(--el-text-color-regular); }
.filter-tip { font-size: 12px; color: var(--el-text-color-secondary); }
.filter-tip code {
  padding: 0 4px;
  border-radius: 3px;
  background: var(--el-fill-color-light);
  font-size: 12px;
}
.current-routing { font-size: 13px; color: var(--el-text-color-secondary); margin-right: auto; }
</style>
