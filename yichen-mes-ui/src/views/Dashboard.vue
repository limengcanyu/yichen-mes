<template>
  <div>
    <el-row :gutter="20">
      <el-col :span="6">
        <el-card><div class="stat"><div class="label">进行中工单</div><div class="value">{{ stats.inProgress }}</div></div></el-card>
      </el-col>
      <el-col :span="6">
        <el-card><div class="stat"><div class="label">已完工工单</div><div class="value done">{{ stats.completed }}</div></div></el-card>
      </el-col>
      <el-col :span="6">
        <el-card><div class="stat"><div class="label">批次总数</div><div class="value">{{ stats.batches }}</div></div></el-card>
      </el-col>
      <el-col :span="6">
        <el-card><div class="stat"><div class="label">检验单</div><div class="value">{{ stats.inspections }}</div></div></el-card>
      </el-col>
    </el-row>

    <el-card style="margin-top: 20px">
      <template #header><div class="card-head"><span>易宸 MES · 生产执行概览</span><el-tag type="success" size="small">一期三大闭环已就绪</el-tag></div></template>
      <el-row :gutter="16">
        <el-col :span="8">
          <div class="feature">
            <el-icon :size="24" color="#409eff"><Tickets /></el-icon>
            <div><b>工单执行</b><p>下达 → 派工 → 报工 → 完工，数量级联与报废口径全程可追溯。</p></div>
          </div>
        </el-col>
        <el-col :span="8">
          <div class="feature">
            <el-icon :size="24" color="#18a058"><Connection /></el-icon>
            <div><b>批次追溯</b><p>来料到成品谱系自动闭合，支持正反向追溯与谱系图。</p></div>
          </div>
        </el-col>
        <el-col :span="8">
          <div class="feature">
            <el-icon :size="24" color="#e8833a"><CircleCheck /></el-icon>
            <div><b>质量检验</b><p>关键工序强制检验，NCR 返工复检闭环。</p></div>
          </div>
        </el-col>
      </el-row>
      <div class="pda-entry">
        <span>现场作业？打开 PDA 工位端扫码报工；管理视角查看看板与 OEE / SPC</span>
        <div class="entry-btns">
          <el-button @click="router.push('/report/board')">车间看板</el-button>
          <el-button type="primary" @click="openPda">进入工位端</el-button>
        </div>
      </div>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { onMounted, reactive } from 'vue'
import { useRouter } from 'vue-router'
import { workOrderApi } from '@/api/execution'
import { batchApi } from '@/api/trace'
import { inspectionApi } from '@/api/quality'

const router = useRouter()
const stats = reactive({ inProgress: 0, completed: 0, batches: 0, inspections: 0 })

onMounted(async () => {
  try {
    const page: any = await workOrderApi.list({ pageNum: 1, pageSize: 1000 })
    const orders = page.records || []
    stats.inProgress = orders.filter((o: any) => ['RELEASED', 'IN_PROGRESS', 'ON_HOLD'].includes(o.status)).length
    stats.completed = orders.filter((o: any) => ['COMPLETED', 'CLOSED'].includes(o.status)).length
    const bp: any = await batchApi.list({ pageNum: 1, pageSize: 1 })
    stats.batches = bp.total || 0
    const ip: any = await inspectionApi.orders({ pageNum: 1, pageSize: 1 })
    stats.inspections = ip.total || 0
  } catch { /* 拦截器已提示 */ }
})

function openPda() { router.push('/pda') }
</script>

<style scoped>
.card-head { display: flex; justify-content: space-between; align-items: center; }
.stat { text-align: center; padding: 12px 0; }
.stat .label { color: #909399; font-size: 14px; }
.stat .value { font-size: 32px; font-weight: 500; color: #303133; margin-top: 8px; }
.stat .value.done { color: #18a058; }
.feature { display: flex; gap: 12px; padding: 12px 0; }
.feature b { font-size: 15px; }
.feature p { font-size: 13px; color: #909399; line-height: 1.6; margin: 4px 0 0; }
.pda-entry { margin-top: 16px; padding: 16px; background: #f0f7ff; border-radius: 8px; display: flex; align-items: center; justify-content: space-between; font-size: 14px; color: #303133; }
.entry-btns { display: flex; gap: 8px; }
</style>
