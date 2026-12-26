<template>
  <el-card>
    <div class="toolbar">
      <el-button type="primary" @click="openCreate">新建角色</el-button>
    </div>
    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="code" label="角色编码" min-width="140" />
      <el-table-column prop="name" label="角色名称" min-width="160" />
      <el-table-column prop="status" label="状态" min-width="100" />
      <el-table-column label="操作" width="140" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button link type="danger" :disabled="String(row.id) === '1'" @click="handleDelete(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-pagination class="pager" layout="total, prev, pager, next" :total="total" :page-size="pageSize" :current-page="pageNum" @current-change="load" />

    <el-dialog v-model="formVisible" :title="form.id ? '编辑角色' : '新建角色'" width="480px">
      <el-form :model="form" label-width="100px">
        <el-form-item label="角色编码" required>
          <el-input v-model="form.code" :disabled="!!form.id" placeholder="如 OPERATOR" />
        </el-form-item>
        <el-form-item label="角色名称" required>
          <el-input v-model="form.name" />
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
import request from '@/api/request'

const records = ref<any[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const loading = ref(false)
const formVisible = ref(false)
const saving = ref(false)
const form = ref<any>({})

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data = await request.get('/v1/system/roles', { params: { pageNum: pageNum.value, pageSize } }) as any
    records.value = data.records
    total.value = Number(data.total)
  } catch { /* 请求拦截器已统一提示错误，这里只负责复位状态 */ 
  } finally {
    loading.value = false
  }
}

function openCreate() {
  form.value = { code: '', name: '' }
  formVisible.value = true
}

function openEdit(row: any) {
  form.value = { ...row }
  formVisible.value = true
}

async function save() {
  if (!form.value.code || !form.value.name) {
    ElMessage.warning('编码和名称不能为空')
    return
  }
  saving.value = true
  try {
    if (form.value.id) {
      await request.put(`/v1/system/roles/${form.value.id}`, form.value)
    } else {
      await request.post('/v1/system/roles', form.value)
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
  await ElMessageBox.confirm(`确定删除「${row.name}」吗？`, '提示', { type: 'warning' })
  await request.delete(`/v1/system/roles/${row.id}`)
  ElMessage.success('删除成功')
  await load(pageNum.value)
}

onMounted(() => load())
</script>

<style scoped>
.toolbar { display: flex; align-items: center; margin-bottom: 12px; }
.pager { margin-top: 12px; justify-content: flex-end; }
</style>
