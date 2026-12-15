<template>
  <CrudList
    :api="factoryApi"
    :columns="columns"
    :form-fields="formFields"
    :empty-form="emptyForm"
  />
</template>

<script setup lang="ts">
import CrudList from './CrudList.vue'
import { factoryApi } from '@/api/base'

const columns = [
  { prop: 'code', label: '厂区编码', minWidth: 140 },
  { prop: 'name', label: '厂区名称', minWidth: 180 },
  { prop: 'address', label: '地址', minWidth: 220 },
  { prop: 'status', label: '状态', minWidth: 100 }
]

const formFields = [
  { prop: 'code', label: '厂区编码', required: true, placeholder: '如 FAC-01' },
  { prop: 'name', label: '厂区名称', required: true },
  { prop: 'address', label: '地址' },
  { prop: 'remark', label: '备注' }
]

const emptyForm = { code: '', name: '', address: '', remark: '' }
</script>
