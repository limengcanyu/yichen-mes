<template>
  <CrudList
    :api="calendarApi"
    :columns="columns"
    :form-fields="formFields"
    :empty-form="emptyForm"
    :action-width="260"
  >
    <template #toolbar>
      <span class="tip">
        排程按「工作日 + 班次区间」推算工序起止；工位没绑日历时用这里标记的默认日历。
        一天多班、周末停班/加班都在行操作「班次 / 例外」里配
      </span>
    </template>
    <template #row-actions="{ row }">
      <el-button link type="primary" @click="openDetail(row)">班次 / 例外</el-button>
    </template>
  </CrudList>

  <CalendarDetail v-model="detailVisible" :calendar="current" />
</template>

<script setup lang="ts">
import { ref } from 'vue'
import CrudList from './CrudList.vue'
import CalendarDetail from './CalendarDetail.vue'
import { calendarApi } from '@/api/base'

const detailVisible = ref(false)
const current = ref<any>(null)

function openDetail(row: any) {
  current.value = row
  detailVisible.value = true
}

/** work_days 是 7 位 0/1，index 0 = 周一，与后端 ApsCalendar 一致 */
const WORK_DAY_OPTIONS = [
  { label: '周一至周五（双休）', value: '1111100' },
  { label: '周一至周六（单休）', value: '1111110' },
  { label: '每天（连续生产）', value: '1111111' },
  { label: '周一、周五', value: '1000100' }
]

function workDaysLabel(value?: string) {
  if (!value) return '—'
  const hit = WORK_DAY_OPTIONS.find((o) => o.value === value)
  return hit ? hit.label : value
}

const columns = [
  { prop: 'code', label: '日历编码', minWidth: 140 },
  { prop: 'name', label: '名称', minWidth: 160 },
  { prop: 'workDays', label: '工作日', minWidth: 180, format: (row: any) => workDaysLabel(row.workDays) },
  { prop: 'dayStart', label: '上班时间', minWidth: 100 },
  {
    prop: 'dayMinutes',
    label: '每日工时(分)',
    minWidth: 120,
    format: (row: any) => (row.dayMinutes == null ? '—' : String(row.dayMinutes))
  },
  { prop: 'isDefault', label: '默认', minWidth: 80, format: (row: any) => (row.isDefault ? '是' : '否') },
  { prop: 'remark', label: '备注', minWidth: 180 }
]

const formFields = [
  { prop: 'code', label: '日历编码', required: true, placeholder: '如 CAL-DAY' },
  { prop: 'name', label: '名称', required: true, placeholder: '如 标准白班' },
  { prop: 'workDays', label: '工作日', required: true, type: 'select', options: WORK_DAY_OPTIONS },
  { prop: 'dayStart', label: '上班时间', placeholder: 'HH:mm，如 08:00' },
  { prop: 'dayMinutes', label: '每日工时', type: 'number', suffix: '分钟' },
  { prop: 'isDefault', label: '设为默认', type: 'switch' },
  { prop: 'remark', label: '备注' }
]

const emptyForm = {
  code: '',
  name: '',
  workDays: '1111100',
  dayStart: '08:00',
  dayMinutes: 480,
  isDefault: false,
  remark: ''
}
</script>

<style scoped>
.tip { font-size: 12px; color: var(--el-text-color-secondary); margin-right: auto; }
</style>
