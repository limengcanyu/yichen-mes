<template>
  <CrudList
    :api="routingApi"
    :columns="columns"
    :form-fields="formFields"
    :empty-form="emptyForm"
  />
</template>

<script setup lang="ts">
import CrudList from './CrudList.vue'
import { routingApi } from '@/api/base'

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
</script>
