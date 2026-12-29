<template>
  <div class="dashboard">
    <el-row :gutter="16">
      <el-col :xs="12" :sm="12" :md="6">
        <el-card class="kpi-card" shadow="never">
          <div class="kpi-inner">
            <div class="kpi-icon tone-brand"><el-icon :size="22"><Tickets /></el-icon></div>
            <div class="kpi-meta">
              <div class="label">进行中工单</div>
              <div class="value">{{ stats.inProgress }}</div>
            </div>
          </div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="12" :md="6">
        <el-card class="kpi-card" shadow="never">
          <div class="kpi-inner">
            <div class="kpi-icon tone-success"><el-icon :size="22"><CircleCheck /></el-icon></div>
            <div class="kpi-meta">
              <div class="label">已完工工单</div>
              <div class="value success">{{ stats.completed }}</div>
            </div>
          </div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="12" :md="6">
        <el-card class="kpi-card" shadow="never">
          <div class="kpi-inner">
            <div class="kpi-icon tone-info"><el-icon :size="22"><Connection /></el-icon></div>
            <div class="kpi-meta">
              <div class="label">批次总数</div>
              <div class="value">{{ stats.batches }}</div>
            </div>
          </div>
        </el-card>
      </el-col>
      <el-col :xs="12" :sm="12" :md="6">
        <el-card class="kpi-card" shadow="never">
          <div class="kpi-inner">
            <div class="kpi-icon tone-warning"><el-icon :size="22"><DocumentChecked /></el-icon></div>
            <div class="kpi-meta">
              <div class="label">检验单</div>
              <div class="value warning">{{ stats.inspections }}</div>
            </div>
          </div>
        </el-card>
      </el-col>
    </el-row>

    <el-card class="overview-card" shadow="never">
      <template #header>
        <div class="card-head">
          <span class="card-title">易宸 MES · 生产执行概览</span>
          <el-tag type="success" size="small" effect="light">三大闭环已就绪</el-tag>
        </div>
      </template>
      <el-row :gutter="16">
        <el-col :xs="24" :sm="8">
          <div class="feature">
            <div class="feature-icon tone-brand"><el-icon :size="20"><Tickets /></el-icon></div>
            <div>
              <b>工单执行</b>
              <p>下达 → 派工 → 报工 → 完工，数量级联与报废口径全程可追溯。</p>
            </div>
          </div>
        </el-col>
        <el-col :xs="24" :sm="8">
          <div class="feature">
            <div class="feature-icon tone-success"><el-icon :size="20"><Connection /></el-icon></div>
            <div>
              <b>批次追溯</b>
              <p>来料到成品谱系自动闭合，支持正反向追溯与谱系图。</p>
            </div>
          </div>
        </el-col>
        <el-col :xs="24" :sm="8">
          <div class="feature">
            <div class="feature-icon tone-warning"><el-icon :size="20"><CircleCheck /></el-icon></div>
            <div>
              <b>质量检验</b>
              <p>关键工序强制检验，NCR 返工复检闭环。</p>
            </div>
          </div>
        </el-col>
      </el-row>
      <div class="pda-entry">
        <div class="pda-text">
          <el-icon :size="18" class="pda-icon"><Monitor /></el-icon>
          <span>现场作业？打开 PDA 工位端扫码报工；管理视角查看车间看板与 OEE / SPC。</span>
        </div>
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
.dashboard { display: flex; flex-direction: column; gap: 16px; }

/* ---- KPI 指标卡 ---- */
.kpi-card {
  border: 1px solid var(--border-color-light);
  border-radius: var(--radius-lg);
  transition: transform var(--dur) var(--ease), box-shadow var(--dur) var(--ease), border-color var(--dur) var(--ease);
}
.kpi-card:hover {
  transform: translateY(-2px);
  box-shadow: var(--shadow-md);
  border-color: var(--brand-200);
}
.kpi-card :deep(.el-card__body) { padding: 18px 20px; }
.kpi-inner { display: flex; align-items: center; gap: 14px; }
.kpi-icon {
  width: 46px; height: 46px;
  flex-shrink: 0;
  border-radius: var(--radius-md);
  display: flex; align-items: center; justify-content: center;
}
.tone-brand   { background: var(--brand-50);  color: var(--brand-600); }
.tone-success { background: var(--success-surface); color: var(--color-success); }
.tone-info    { background: var(--info-surface);    color: var(--color-info); }
.tone-warning { background: var(--warning-surface); color: var(--color-warning); }
.kpi-meta { min-width: 0; }
.kpi-meta .label {
  color: var(--text-secondary);
  font-size: var(--text-sm);
  white-space: nowrap;
}
.kpi-meta .value {
  font-size: 28px;
  font-weight: 600;
  line-height: 1.25;
  margin-top: 2px;
  color: var(--text-primary);
  font-variant-numeric: tabular-nums;
}
.kpi-meta .value.success { color: var(--color-success); }
.kpi-meta .value.warning { color: var(--color-warning); }

/* ---- 概览卡 ---- */
.overview-card {
  border: 1px solid var(--border-color-light);
  border-radius: var(--radius-lg);
}
.overview-card :deep(.el-card__header) {
  padding: 14px 20px;
  border-bottom: 1px solid var(--border-color-light);
}
.overview-card :deep(.el-card__body) { padding: 20px; }
.card-head { display: flex; justify-content: space-between; align-items: center; }
.card-title { font-size: 15px; font-weight: 600; color: var(--text-primary); }

.feature { display: flex; gap: 12px; padding: 8px 4px; }
.feature-icon {
  width: 38px; height: 38px;
  flex-shrink: 0;
  border-radius: var(--radius-sm);
  display: flex; align-items: center; justify-content: center;
}
.feature b { font-size: 14.5px; color: var(--text-primary); }
.feature p {
  font-size: 13px;
  color: var(--text-secondary);
  line-height: 1.7;
  margin: 5px 0 0;
}

.pda-entry {
  margin-top: 18px;
  padding: 14px 16px;
  background: var(--brand-50);
  border: 1px solid var(--brand-100);
  border-radius: var(--radius-md);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  font-size: 13.5px;
  color: var(--text-regular);
}
.pda-text { display: flex; align-items: center; gap: 9px; min-width: 0; }
.pda-icon { color: var(--brand-600); flex-shrink: 0; }
.entry-btns { display: flex; gap: 8px; flex-shrink: 0; }

@media (max-width: 768px) {
  .pda-entry { flex-direction: column; align-items: stretch; }
  .entry-btns { justify-content: flex-end; }
}
</style>
