<template>
  <CrudList
    :api="routingApi"
    :columns="columns"
    :form-fields="formFields"
    :empty-form="emptyForm"
    :action-width="200"
  >
    <template #row-actions="{ row }">
      <el-button link type="primary" @click="goOperations(row)">工序</el-button>
    </template>
  </CrudList>
</template>

<script setup lang="ts">
import { useRouter } from 'vue-router'
import CrudList from './CrudList.vue'
import { routingApi } from '@/api/base'

const router = useRouter()

const columns = [
  { prop: 'code', label: '路线编码', minWidth: 140 },
  { prop: 'name', label: '路线名称', minWidth: 180 },
  { prop: 'routeVersion', label: '版本', minWidth: 90 },
  { prop: 'productMaterialId', label: '产出物料ID', minWidth: 130 },
  { prop: 'status', label: '状态', minWidth: 100 }
]

const formFields = [
  { prop: 'code', label: '路线编码', required: true, placeholder: '如 RT-001' },
  { prop: 'name', label: '路线名称', required: true },
  { prop: 'routeVersion', label: '版本号', required: true, placeholder: '如 1.0' },
  { prop: 'productMaterialId', label: '产出物料ID', type: 'number' },
  { prop: 'remark', label: '备注' }
]

const emptyForm = { code: '', name: '', routeVersion: '1.0', productMaterialId: null, remark: '' }

/** 带路线 id 跳工序页：工序列表按该路线过滤（人工费率就维护在那儿） */
function goOperations(row: any) {
  router.push({ path: '/base/operations', query: { routingId: String(row.id) } })
}
</script>
