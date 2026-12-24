<template>
  <el-card shadow="never">
    <div class="head">
      <span class="title">序列号追溯</span>
      <span class="unit-tip">MES 回答「同工单关联」，件级的入出库流水在 ERP 查</span>
    </div>

    <div class="toolbar">
      <el-radio-group v-model="mode" size="small">
        <el-radio-button value="serial">按序列号</el-radio-button>
        <el-radio-button value="order">按工单号</el-radio-button>
      </el-radio-group>
      <el-input v-model="keyword" :placeholder="mode === 'serial' ? '成品号或料号，如 P-SN-001' : '工单号，如 WO202612240001'"
        clearable style="width: 320px" @keyup.enter="search" />
      <el-button type="primary" :loading="loading" @click="search">查询</el-button>
    </div>

    <!-- 按工单：一张工单的「领了哪些号 / 报了哪些号 / 差几件」 -->
    <template v-if="mode === 'order' && orderTrace">
      <el-descriptions :column="3" border class="mt12">
        <el-descriptions-item label="工单号">{{ orderTrace.workOrderDocNo }}</el-descriptions-item>
        <el-descriptions-item label="成品物料">{{ orderTrace.productMaterialCode || '-' }}</el-descriptions-item>
        <el-descriptions-item label="已报工序列号">{{ orderTrace.serialCount }} 件</el-descriptions-item>
        <el-descriptions-item label="数量差（报工 − 号数）">
          <span :class="{ 'gap-warn': Number(orderTrace.serialGap) !== 0 }">{{ orderTrace.serialGap ?? '-' }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="ERP 件级链路" :span="2">
          <span class="unit-tip">{{ orderTrace.erpTraceHint || '-' }}</span>
        </el-descriptions-item>
      </el-descriptions>

      <div class="section">领用的组件序列号</div>
      <el-table :data="orderTrace.issueSerials || []" border size="small" empty-text="这张工单没有按号领用的物料">
        <el-table-column prop="materialCode" label="物料编码" width="140" />
        <el-table-column prop="issueDocNo" label="领料单号" width="170" />
        <el-table-column label="序列号" min-width="320">
          <template #default="{ row }">
            <el-tag v-for="no in row.serialNos" :key="no" size="small" class="sn-tag">{{ no }}</el-tag>
          </template>
        </el-table-column>
      </el-table>

      <div class="section">报工的成品序列号</div>
      <el-table :data="orderTrace.productSerials || []" border size="small" empty-text="还没有按号报工">
        <el-table-column prop="serialNo" label="序列号" min-width="200" />
        <el-table-column label="报工时间" width="180">
          <template #default="{ row }">{{ fmtTime(row.reportedAt) }}</template>
        </el-table-column>
      </el-table>
    </template>

    <!-- 按号：这一个号是领来的料，还是本工单产出的成品 -->
    <template v-if="mode === 'serial' && serialTrace">
      <el-descriptions :column="2" border class="mt12">
        <el-descriptions-item label="序列号">{{ serialTrace.serialNo }}</el-descriptions-item>
        <el-descriptions-item label="物料编码">{{ serialTrace.materialCode || '-' }}</el-descriptions-item>
        <el-descriptions-item label="领自领料单">{{ serialTrace.issuedByDocNo || '不是 MES 领的料' }}</el-descriptions-item>
        <el-descriptions-item label="所属工单">{{ serialTrace.issuedByWorkOrderNo || '-' }}</el-descriptions-item>
        <el-descriptions-item label="产出工单">{{ serialTrace.producedByWorkOrderNo || '不是 MES 产的成品' }}</el-descriptions-item>
        <el-descriptions-item label="同工单兄弟成品号">
          <template v-if="(serialTrace.siblingSerials || []).length">
            <el-tag v-for="no in serialTrace.siblingSerials" :key="no" size="small" class="sn-tag">{{ no }}</el-tag>
          </template>
          <span v-else class="unit-tip">-</span>
        </el-descriptions-item>
        <el-descriptions-item label="ERP 件级链路" :span="2">
          <span class="unit-tip">{{ serialTrace.erpTraceHint || '-' }}</span>
        </el-descriptions-item>
      </el-descriptions>

      <div class="section">同工单领用的组件序列号</div>
      <div class="peer-box">
        <template v-if="(serialTrace.peerComponentSerials || []).length">
          <el-tag v-for="no in serialTrace.peerComponentSerials" :key="no" size="small" class="sn-tag">{{ no }}</el-tag>
        </template>
        <span v-else class="unit-tip">这张工单没有按号领用的组件</span>
      </div>
    </template>

    <el-empty v-if="!loading && !orderTrace && !serialTrace" description="输入号或工单号后查询" />
  </el-card>
</template>

<script setup lang="ts">
import { ref } from 'vue'
import { ElMessage } from 'element-plus'
import { serialTraceApi } from '@/api/trace'

const mode = ref<'serial' | 'order'>('serial')
const keyword = ref('')
const loading = ref(false)
const serialTrace = ref<any>(null)
const orderTrace = ref<any>(null)

function fmtTime(v?: string) {
  return v ? String(v).replace('T', ' ').slice(0, 19) : '-'
}

async function search() {
  const kw = keyword.value.trim()
  if (!kw) return ElMessage.warning(mode.value === 'serial' ? '请输入序列号' : '请输入工单号')
  loading.value = true
  serialTrace.value = null
  orderTrace.value = null
  try {
    if (mode.value === 'serial') {
      serialTrace.value = await serialTraceApi.bySerial(kw)
    } else {
      orderTrace.value = await serialTraceApi.byWorkOrder(kw)
    }
  } catch (e: any) {
    // 「查不到」是正常结果：提示去 ERP 查，不当成页面错误
    ElMessage.warning(e?.message || '没有查到，件级流水请到 ERP 查')
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.head {
  display: flex;
  align-items: baseline;
  gap: 12px;
  margin-bottom: 12px;
}
.title {
  font-size: 16px;
  font-weight: 600;
}
.toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.unit-tip {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.peer-box {
  padding: 12px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  min-height: 44px;
}
.section {
  margin: 16px 0 8px;
  font-weight: 600;
}
.sn-tag {
  margin: 0 4px 4px 0;
}
.gap-warn {
  color: var(--el-color-warning);
}
.mt12 {
  margin-top: 12px;
}
</style>
