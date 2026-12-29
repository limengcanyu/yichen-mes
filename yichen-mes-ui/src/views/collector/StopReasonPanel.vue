<template>
  <CrudList
    ref="listRef"
    :api="api"
    :columns="columns"
    :form-fields="formFields"
    :empty-form="emptyForm"
    :extra-query="{ includeDisabled }"
    :action-width="190"
  >
    <template #toolbar>
      <span class="tip">
        停机原因是损失分析的口径来源：勾了「计划停机」的原因从可用时间里扣除；其余算停机损失，未分类的不会并进设备故障
      </span>
      <el-switch v-model="includeDisabled" active-text="显示停用" @change="reload" />
    </template>
    <template #row-actions="{ row }">
      <el-button link :type="row.enabled ? 'warning' : 'success'" @click="toggle(row)">
        {{ row.enabled ? '停用' : '启用' }}
      </el-button>
    </template>
  </CrudList>
</template>

<script setup lang="ts">
import { nextTick, ref } from 'vue'
import { ElMessage } from 'element-plus'
import CrudList from '@/views/base/CrudList.vue'
import { collectorApi } from '@/api/collector'

const listRef = ref<InstanceType<typeof CrudList>>()
const includeDisabled = ref(false)

/** extraQuery 是 props，@change 时 props 还没更新，先等一次 nextTick 再查，否则查的还是旧过滤条件 */
async function reload() {
  await nextTick()
  listRef.value?.load()
}

/** 列表接口不分页（主数据量小），这里适配成 CrudList 要的 { records, total } */
const api = {
  list: async (params: any) => {
    const rows = (await collectorApi.stopReasons(params?.includeDisabled === true)) as any
    return { records: rows, total: rows.length }
  },
  create: (data: any) => collectorApi.createStopReason(data),
  update: (id: any, data: any) => collectorApi.updateStopReason(id, data),
  remove: (id: any) => collectorApi.removeStopReason(id)
}

const LOSS_OPTIONS = [
  { label: '设备故障（EQUIP_FAILURE）', value: 'EQUIP_FAILURE' },
  { label: '换型调整（SETUP_ADJUST）', value: 'SETUP_ADJUST' },
  { label: '短停（IDLE_MINOR）', value: 'IDLE_MINOR' },
  { label: '降速（SPEED_LOSS）', value: 'SPEED_LOSS' },
  { label: '质量损失（QUALITY_LOSS）', value: 'QUALITY_LOSS' },
  { label: '试车/首件（STARTUP_LOSS）', value: 'STARTUP_LOSS' },
  { label: '外部因素（EXTERNAL）', value: 'EXTERNAL' }
]

const columns = [
  { prop: 'code', label: '编码', minWidth: 150 },
  { prop: 'name', label: '原因名称', minWidth: 160 },
  { prop: 'lossCategoryLabel', label: '损失分类', minWidth: 140 },
  {
    prop: 'planned',
    label: '计划停机',
    minWidth: 100,
    format: (row: any) => (row.planned ? '是（不计损失）' : '否')
  },
  {
    prop: 'enabled',
    label: '状态',
    minWidth: 90,
    format: (row: any) => (row.enabled ? '启用' : '停用')
  },
  {
    prop: 'sortNo',
    label: '排序',
    minWidth: 80,
    align: 'right' as const,
    format: (row: any) => (row.sortNo == null ? '—' : String(row.sortNo))
  }
]

const formFields = [
  { prop: 'code', label: '编码', required: true, placeholder: '大写字母开头，如 EQUIP_FAULT' },
  { prop: 'name', label: '原因名称', required: true, placeholder: '如 设备故障' },
  { prop: 'lossCategory', label: '损失分类', required: true, type: 'select', options: LOSS_OPTIONS },
  { prop: 'planned', label: '计划停机', type: 'switch' },
  { prop: 'sortNo', label: '排序', type: 'number' }
]

const emptyForm = {
  code: '',
  name: '',
  lossCategory: 'EQUIP_FAILURE',
  planned: false,
  enabled: true,
  sortNo: 0
}

async function toggle(row: any) {
  await collectorApi.updateStopReason(row.id, { ...row, enabled: !row.enabled })
  ElMessage.success(row.enabled ? '已停用（历史记录保留）' : '已启用')
  reload()
}
</script>

<style scoped>
.tip {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  margin-right: auto;
}
</style>
