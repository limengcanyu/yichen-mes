<template>
  <el-card>
    <div class="toolbar">
      <el-button type="primary" @click="openCreate">新建</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column
        v-for="col in columns"
        :key="col.prop"
        :prop="col.prop"
        :label="col.label"
        :min-width="col.minWidth || 120"
      />
      <el-table-column label="操作" width="140" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button link type="danger" @click="handleDelete(row)">删除</el-button>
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

    <el-dialog v-model="formVisible" :title="form.id ? '编辑' : '新建'" width="520px">
      <el-form :model="form" label-width="110px">
        <el-form-item v-for="f in formFields" :key="f.prop" :label="f.label" :required="f.required">
          <el-select
            v-if="f.type === 'select'"
            v-model="form[f.prop]"
            style="width: 100%"
          >
            <el-option v-for="opt in f.options || []" :key="opt.value" :label="opt.label" :value="opt.value" />
          </el-select>
          <el-input-number
            v-else-if="f.type === 'number'"
            v-model="form[f.prop]"
            :precision="f.precision || 0"
            :min="0"
            style="width: 100%"
          />
          <el-switch
            v-else-if="f.type === 'switch'"
            v-model="form[f.prop]"
          />
          <el-input
            v-else
            v-model="form[f.prop]"
            :disabled="f.prop === 'code' && !!form.id"
            :placeholder="f.placeholder"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'

interface Column { prop: string; label: string; minWidth?: number }
interface FormField {
  prop: string; label: string; required?: boolean
  type?: string; placeholder?: string; precision?: number
  options?: { label: string; value: any }[]
}

const props = defineProps<{
  api: { list: any; create: any; update: any; remove: any }
  columns: Column[]
  formFields: FormField[]
  emptyForm: Record<string, any>
}>()

const records = ref<any[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const loading = ref(false)
const formVisible = ref(false)
const saving = ref(false)
const form = ref<Record<string, any>>({})

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await props.api.list({ pageNum: pageNum.value, pageSize }) as any
    records.value = data.records
    total.value = Number(data.total)
  } catch { /* 请求拦截器已统一提示错误，这里只负责复位状态 */ 
  } finally {
    loading.value = false
  }
}

function openCreate() {
  form.value = { ...props.emptyForm }
  formVisible.value = true
}

function openEdit(row: any) {
  form.value = { ...row }
  formVisible.value = true
}

async function save() {
  for (const f of props.formFields) {
    if (f.required && !form.value[f.prop]) {
      ElMessage.warning(`${f.label}不能为空`)
      return
    }
  }
  saving.value = true
  try {
    if (form.value.id) {
      await props.api.update(form.value.id, form.value)
    } else {
      await props.api.create(form.value)
    }
    ElMessage.success('保存成功')
    formVisible.value = false
    await load(pageNum.value)
  } catch { /* 请求拦截器已统一提示错误，这里只负责复位状态 */ 
  } finally {
    saving.value = false
  }
}

async function handleDelete(row: any) {
  await ElMessageBox.confirm(`确定删除「${row.name || row.code}」吗？`, '提示', { type: 'warning' })
  await props.api.remove(row.id)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}

onMounted(() => load())
</script>

<style scoped>
.toolbar { display: flex; align-items: center; margin-bottom: 12px; }
.pager { margin-top: 12px; justify-content: flex-end; }
</style>
