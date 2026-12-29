<template>
  <el-card>
    <div class="toolbar">
      <slot name="toolbar" />
      <el-button type="primary" @click="openCreate">新建</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column
        v-for="col in columns"
        :key="col.prop"
        :label="col.label"
        :min-width="col.minWidth || 120"
        :align="col.align"
      >
        <template #default="{ row }">
          <span>{{ col.format ? col.format(row) : row[col.prop] }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" :width="actionWidth" fixed="right" class-name="col-actions">
        <template #default="{ row }">
          <slot name="row-actions" :row="row" />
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
        <template v-for="f in formFields" :key="f.prop">
          <el-form-item
            v-if="!f.visibleWhen || f.visibleWhen(form)"
            :label="f.label"
            :required="f.required"
          >
            <el-select
              v-if="f.type === 'select'"
              v-model="form[f.prop]"
              :clearable="f.clearable === true"
              :placeholder="f.placeholder || ''"
              :filterable="f.filterable === true"
              :remote="f.remote === true"
              :remote-method="f.remoteMethod"
              :loading="f.loading === true"
              style="width: 100%"
            >
              <el-option v-for="opt in f.options || []" :key="opt.value" :label="opt.label" :value="opt.value" />
            </el-select>
            <div v-else-if="f.type === 'number'" class="num-field">
              <el-input-number
                v-model="form[f.prop]"
                :precision="f.precision || 0"
                :min="0"
                :value-on-clear="null"
                style="flex: 1"
              />
              <span v-if="f.suffix" class="num-suffix">{{ f.suffix }}</span>
            </div>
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
        </template>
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

interface Column {
  prop: string; label: string; minWidth?: number
  /** 对齐方式：数值列用 right，短状态/序号可用 center；缺省 left */
  align?: 'left' | 'center' | 'right'
  /** 列展示格式化：返回空串表示不显示（如 null 费率显示"—"） */
  format?: (row: any) => string
}
interface FormField {
  prop: string; label: string; required?: boolean
  type?: string; placeholder?: string; precision?: number
  /** 数字字段右侧单位文案，如「元/小时」 */
  suffix?: string
  /** 下拉是否可清空（空值有语义的字段必须开，否则一旦选了就回不到「不限」） */
  clearable?: boolean
  options?: { label: string; value: any }[]
  /** 下拉可输入过滤（本地过滤，选项量大时用） */
  filterable?: boolean
  /** 下拉远程搜索：配合 remoteMethod 使用（选项在服务端筛，如 ERP 供应商） */
  remote?: boolean
  remoteMethod?: (keyword: string) => void
  /** 远程下拉的加载态 */
  loading?: boolean
  /** 条件显隐：返回 false 的字段不渲染（如「勾了委外才出供应商」） */
  visibleWhen?: (form: Record<string, any>) => boolean
}

const props = withDefaults(defineProps<{
  api: { list: any; create: any; update: any; remove: any }
  columns: Column[]
  formFields: FormField[]
  emptyForm: Record<string, any>
  /** 固定附加筛选条件（如按工艺路线看工序），与列表查询参数合并 */
  extraQuery?: Record<string, any>
  /** 操作列宽度：行操作插槽多一个按钮就调大，默认 140 */
  actionWidth?: number
  /** 保存前整形：返回要提交的对象（如把下拉显示名填进冗余字段），不返回则用原表单 */
  beforeSave?: (form: Record<string, any>) => Record<string, any> | void
}>(), {
  extraQuery: undefined,
  actionWidth: 140,
  beforeSave: undefined
})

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
    const data = await props.api.list({ ...props.extraQuery, pageNum: pageNum.value, pageSize }) as any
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
    const payload = props.beforeSave ? (props.beforeSave({ ...form.value }) || form.value) : form.value
    if (payload.id) {
      await props.api.update(payload.id, payload)
    } else {
      await props.api.create(payload)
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

/** 父页面改筛选条件（extraQuery 变化）后手动刷新：listRef.value.load() */
defineExpose({ load, openCreate })
</script>

<style scoped>
.toolbar { display: flex; align-items: center; gap: 8px; margin-bottom: 12px; }
.num-field { display: flex; align-items: center; gap: 6px; width: 100%; }
.num-suffix { color: var(--el-text-color-secondary); font-size: 12px; white-space: nowrap; }
.pager { margin-top: 12px; justify-content: flex-end; }
</style>
