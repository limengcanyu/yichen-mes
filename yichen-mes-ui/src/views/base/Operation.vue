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
import CrudList from './CrudList.vue'
import { operationApi, routingApi, workshopApi } from '@/api/base'

const route = useRoute()
const router = useRouter()

const listRef = ref<any>(null)
const routings = ref<any[]>([])
const workshops = ref<any[]>([])
/** 当前筛选的路线（null = 全部）；初始值来自 URL 的 routingId，便于从工艺路线页带参跳进来 */
const routingId = ref<any>(route.query.routingId ? String(route.query.routingId) : null)

const currentRoutingLabel = computed(() => {
  const hit = routings.value.find((r) => String(r.id) === String(routingId.value))
  return hit ? `当前路线：${hit.code} / ${hit.name}` : ''
})

/** 附加筛选：只有选了路线才按路线过滤（后端 routingId 可选） */
const extraQuery = computed(() => (routingId.value ? { routingId: routingId.value } : {}))

const columns: any[] = [
  { prop: 'seq', label: '序号', minWidth: 80 },
  {
    prop: 'workshopId',
    label: '车间',
    minWidth: 140,
    format: (row: any) => workshopLabel(row.workshopId)
  },
  { prop: 'code', label: '工序编码', minWidth: 130 },
  { prop: 'name', label: '工序名称', minWidth: 160 },
  {
    prop: 'stdMinutes',
    label: '标准工时(分)',
    minWidth: 120,
    format: (row: any) => (row.stdMinutes == null ? '—' : String(row.stdMinutes))
  },
  {
    prop: 'laborRate',
    label: '人工费率(元/时)',
    minWidth: 140,
    format: (row: any) => (row.laborRate == null ? '默认' : String(row.laborRate))
  },
  {
    prop: 'isKeyOperation',
    label: '关键工序',
    minWidth: 100,
    format: (row: any) => (row.isKeyOperation ? '是' : '否')
  },
  {
    prop: 'inspectionRequired',
    label: '必检',
    minWidth: 90,
    format: (row: any) => (row.inspectionRequired ? '是' : '否')
  },
  { prop: 'status', label: '状态', minWidth: 100 }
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
  workInstruction: '',
  remark: ''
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
