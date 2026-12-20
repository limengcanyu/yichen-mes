<template>
  <el-card>
    <el-tabs v-model="tab">
      <el-tab-pane label="手工试算" name="manual">
        <div class="toolbar">
          <el-radio-group v-model="mode" @change="() => (result.lines = [])">
            <el-radio-button label="AUTO">先 ATP 后 CTP</el-radio-button>
            <el-radio-button label="ATP_ONLY">只看库存/在途</el-radio-button>
            <el-radio-button label="CTP_ONLY">强制按产能推</el-radio-button>
          </el-radio-group>
          <el-button type="primary" style="margin-left: 12px" :loading="loading" :disabled="!rows.length"
            @click="check">计算交期承诺</el-button>
          <el-button :disabled="rows.length >= 20" @click="addRow">加一行</el-button>
          <el-button :disabled="!rows.length" @click="rows = []">清空</el-button>
          <el-button :disabled="!result.lines?.length" @click="exportCsv">导出 CSV</el-button>
          <el-tooltip
            content="按「现有 + 有日期供给（在途/工单余量）− 已承诺销售待交」逐日滚动投影，承诺日取最后一个缺口之后；ATP 给不出再用 BOM 材料齐套 + 剩余产能正排"
            placement="top">
            <span class="hint">口径</span>
          </el-tooltip>
        </div>

        <el-alert v-for="(note, i) in result.notes || []" :key="`n${i}`" type="warning" :closable="false"
          show-icon class="tip" :title="note" />

        <!-- 待承诺需求：一次最多 20 行，行间不互相占量 -->
        <el-table :data="rows" border size="small" class="input-grid">
          <el-table-column label="#" type="index" width="46" align="center" />
          <el-table-column label="物料" min-width="280">
            <template #default="{ row }">
              <el-select v-model="row.materialId" filterable remote clearable :remote-method="searchMaterials"
                :loading="matLoading" placeholder="输入编码或名称搜索" style="width: 100%">
                <el-option v-for="m in materialOptions" :key="m.erpMaterialId"
                  :label="`${m.code} / ${m.name}`" :value="m.erpMaterialId" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="数量" width="150">
            <template #default="{ row }">
              <el-input-number v-model="row.qty" :min="0.0001" :precision="4" :controls="false" style="width: 100%" />
            </template>
          </el-table-column>
          <el-table-column label="期望交货日" width="170">
            <template #default="{ row }">
              <el-date-picker v-model="row.requestDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
            </template>
          </el-table-column>
          <el-table-column label="操作" width="80" align="center">
            <template #default="{ $index }">
              <el-button link type="danger" @click="rows.splice($index, 1)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>

        <div v-if="!rows.length" class="empty">先选物料、填数量和期望交货日，再点「计算交期承诺」</div>

        <template v-if="result.lines?.length">
          <div class="stats">
            <el-statistic title="评估行数" :value="result.lines.length" />
            <el-statistic title="可承诺" :value="stat.feasible" />
            <el-statistic title="按期" :value="stat.onTime"
              :value-style="stat.onTime ? { color: 'var(--el-color-success)' } : undefined" />
            <el-statistic title="需延期" :value="stat.late"
              :value-style="stat.late ? { color: 'var(--el-color-warning)' } : undefined" />
            <el-statistic title="给不出" :value="stat.infeasible"
              :value-style="stat.infeasible ? { color: 'var(--el-color-danger)' } : undefined" />
            <el-statistic title="ATP 窗口 / CTP 窗口" :value="`${result.horizon?.atpDays ?? '—'} / ${result.horizon?.ctpDays ?? '—'} 天`" />
          </div>

          <el-table :data="result.lines" border size="small" row-key="materialId" class="result-grid">
            <el-table-column type="expand">
              <template #default="{ row }">
                <div class="detail">
                  <div class="detail-block">
                    <div class="detail-title">ATP 投影（只列变化点，余额已扣本次承诺量）</div>
                    <!-- 限宽：表格默认拉满整页会把「余额」推到最右、中间留一大片空白 -->
                    <el-table :data="row.atp?.projection || []" border size="small" max-height="260"
                      style="width: 560px">
                      <el-table-column label="日期" prop="date" width="115" />
                      <el-table-column label="当日供给" prop="supply" width="105" align="right" />
                      <el-table-column label="当日需求" prop="demand" width="105" align="right" />
                      <el-table-column label="余额" prop="balance" width="115" align="right">
                        <template #default="s">
                          <span :class="Number(s.row.balance) < 0 ? 'neg' : ''">{{ s.row.balance }}</span>
                        </template>
                      </el-table-column>
                    </el-table>
                    <div class="detail-sub">
                      现有 <b>{{ row.atp?.onHand ?? 0 }}</b>
                      <span v-if="Number(row.atp?.undatedSupplyQty || 0) > 0">
                        ，另有未指定交期的供给 <b>{{ row.atp.undatedSupplyQty }}</b>（不参与承诺）
                      </span>
                    </div>
                  </div>

                  <div v-if="row.ctp" class="detail-block">
                    <div class="detail-title">
                      CTP：材料齐套日 {{ row.ctp.materialReadyDate || '—' }} → 排产完工日 {{ row.ctp.promiseDate || '算不出' }}
                    </div>
                    <el-table v-if="row.ctp.materials?.length" :data="row.ctp.materials" border size="small"
                      style="width: 720px">
                      <el-table-column label="子件" min-width="200">
                        <template #default="s">
                          <span v-if="s.row.componentCode">{{ s.row.componentCode }} / {{ s.row.componentName }}</span>
                          <span v-else class="dim">{{ s.row.componentMaterialId }}</span>
                        </template>
                      </el-table-column>
                      <el-table-column label="需求量" prop="requiredQty" width="110" align="right" />
                      <el-table-column label="到位日" width="120">
                        <template #default="s">
                          <span :class="s.row.unreliable ? 'warn' : ''">{{ s.row.readyDate || '窗口内无供给' }}</span>
                        </template>
                      </el-table-column>
                      <el-table-column label="来源" width="110">
                        <template #default="s">{{ sourceText(s.row.source) }}</template>
                      </el-table-column>
                    </el-table>

                    <el-table v-if="row.ctp.steps?.length" :data="row.ctp.steps" border size="small"
                      class="step-table" style="width: 720px">
                      <el-table-column label="工序" width="200">
                        <template #default="s">{{ s.row.seq }} · {{ s.row.name }}</template>
                      </el-table-column>
                      <el-table-column label="资源组" prop="stationType" width="120" />
                      <el-table-column label="占用（日期 × 分钟）" min-width="260">
                        <template #default="s">
                          <span v-for="(x, i) in s.row.slices" :key="i" class="slice">
                            {{ x.date }} × {{ x.minutes }}<span v-if="i < s.row.slices.length - 1">，</span>
                          </span>
                        </template>
                      </el-table-column>
                    </el-table>

                    <el-alert v-if="row.ctp.unassigned?.length" type="warning" :closable="false" show-icon
                      class="tip"
                      :title="`有 ${row.ctp.unassigned.length} 道工序排不进产能：` + row.ctp.unassigned.map((u: any) => `${u.seq || '-'} ${u.operationName || ''}（${reasonText(u.reason)}，${u.minutes} 分钟）`).join('；')" />
                  </div>

                  <div v-if="row.undatedSupply?.length" class="detail-block">
                    <div class="detail-title">未指定交期的供给（不参与承诺）</div>
                    <el-table :data="row.undatedSupply" border size="small">
                      <el-table-column label="来源" width="140">
                        <template #default="s">{{ s.row.source === 'WORK_ORDER' ? '在制工单' : '采购在途' }}</template>
                      </el-table-column>
                      <el-table-column label="单号" min-width="160">
                        <template #default="s">{{ s.row.docNo || '—' }}</template>
                      </el-table-column>
                      <el-table-column label="数量" prop="qty" width="110" align="right" />
                    </el-table>
                  </div>

                  <div v-if="row.notes?.length" class="detail-block">
                    <div class="detail-title">说明</div>
                    <ul class="notes">
                      <li v-for="(n, i) in row.notes" :key="i">{{ n }}</li>
                    </ul>
                  </div>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="物料" min-width="200">
              <template #default="{ row }">
                <span v-if="row.materialCode">{{ row.materialCode }} / {{ row.materialName }}</span>
                <span v-else class="dim">{{ row.materialId }}（未同步）</span>
              </template>
            </el-table-column>
            <el-table-column label="数量" width="100" align="right">
              <template #default="{ row }">{{ row.qty }} {{ row.unit || '' }}</template>
            </el-table-column>
            <el-table-column label="期望日" prop="requestDate" width="115" />
            <el-table-column label="承诺日" width="115">
              <template #default="{ row }">
                <span :class="row.feasible ? 'promise' : 'dim'">{{ row.promiseDate || '—' }}</span>
              </template>
            </el-table-column>
            <el-table-column label="结论" width="90" align="center">
              <template #default="{ row }">
                <el-tag v-if="!row.feasible" type="danger" effect="dark">不可行</el-tag>
                <el-tag v-else-if="row.onTime" type="success">按期</el-tag>
                <el-tag v-else type="warning">延期</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="卡在哪" width="110">
              <template #default="{ row }">
                <span :class="bindingClass(row.binding)">{{ bindingText(row.binding) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="依据" min-width="240" show-overflow-tooltip>
              <template #default="{ row }">
                {{ row.bindingDetail || '—' }}
                <div v-if="row.materialWarnings?.length" class="warn">
                  {{ row.materialWarnings.join('；') }}
                </div>
              </template>
            </el-table-column>
          </el-table>
        </template>
      </el-tab-pane>

      <el-tab-pane label="销售待交" name="sales">
        <div class="toolbar">
          <el-button type="primary" :loading="salesLoading" @click="loadSales">刷新待交行</el-button>
          <el-button :disabled="!promisableRows.length" :loading="calcAllLoading" @click="calcAll">
            算全部未承诺（{{ promisableRows.length }}）
          </el-button>
          <el-button :disabled="!readyToWrite.length" :loading="writing" @click="writeAll">
            写回全部已算（{{ readyToWrite.length }}）
          </el-button>
          <el-tooltip
            content="待交行来自 ERP 已审核销售订单；「算交期」用 ATP/CTP 推最早可交日，「写回」把结果写到 ERP 销售订单行的承诺日。承诺日不参与 MRP 需求日"
            placement="top">
            <span class="hint">口径</span>
          </el-tooltip>
        </div>

        <div class="stats">
          <el-statistic title="待交行数" :value="salesRows.length" />
          <el-statistic title="未承诺" :value="salesStat.unpromised" />
          <el-statistic title="已承诺" :value="salesStat.promised" />
          <el-statistic title="承诺晚于要求日" :value="salesStat.late"
            :value-style="salesStat.late ? { color: 'var(--el-color-danger)' } : undefined" />
        </div>

        <el-table :data="salesRows" border size="small" class="input-grid" v-loading="salesLoading">
          <el-table-column label="订单号" min-width="150" prop="orderNo" />
          <el-table-column label="客户" min-width="120">
            <template #default="{ row }">{{ row.customerName || '—' }}</template>
          </el-table-column>
          <el-table-column label="物料" min-width="200">
            <template #default="{ row }">
              <span v-if="row.materialCode">{{ row.materialCode }} / {{ row.materialName }}</span>
              <span v-else class="dim">{{ row.erpMaterialId }}（ERP 物料未同步）</span>
            </template>
          </el-table-column>
          <el-table-column label="待交量" width="100" align="right">
            <template #default="{ row }">{{ row.openQty }} {{ row.unit || '' }}</template>
          </el-table-column>
          <el-table-column label="要求日" width="120" align="center">
            <template #default="{ row }">
              <span :class="{ dim: row.dateFallback }">{{ row.deliveryDate || '—' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="已有承诺" width="120" align="center">
            <template #default="{ row }">
              <span v-if="row.promisedDate" :class="isLate(row.promisedDate, row.deliveryDate) ? 'bad' : 'good'">
                {{ row.promisedDate }}
              </span>
              <span v-else class="dim">未承诺</span>
            </template>
          </el-table-column>
          <el-table-column label="算出的承诺日" width="150" align="center">
            <template #default="{ row }">
              <span v-if="row.calc" :class="row.calc.feasible ? 'promise' : 'bad'">
                {{ row.calc.feasible ? row.calc.promiseDate : '窗口内给不出' }}
              </span>
              <span v-else class="dim">—</span>
            </template>
          </el-table-column>
          <el-table-column label="卡在哪" width="110">
            <template #default="{ row }">
              <span v-if="row.calc" :class="bindingClass(row.calc.binding)">{{ bindingText(row.calc.binding) }}</span>
              <span v-else class="dim">—</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="170" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" :disabled="!row.mapped" :loading="row.calculating"
                @click="calcOne(row)">算交期</el-button>
              <el-button link type="success" :disabled="!canWrite(row)" :loading="row.writing"
                @click="writeOne(row)">写回</el-button>
            </template>
          </el-table-column>
        </el-table>

        <div v-if="!salesRows.length && !salesLoading" class="empty">
          没有待交销售行（或 ERP 暂不可用，刷新重试）
        </div>
      </el-tab-pane>
    </el-tabs>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { atpApi } from '@/api/execution'
import { materialApi } from '@/api/material'
import { downloadCsv } from '@/utils/csv'

const tab = ref<'manual' | 'sales'>('manual')
const loading = ref(false)
const matLoading = ref(false)
const mode = ref<'AUTO' | 'ATP_ONLY' | 'CTP_ONLY'>('AUTO')
const materialOptions = ref<any[]>([])
const rows = ref<any[]>([blankRow()])
const result = reactive<any>({ mode: '', horizon: {}, lines: [], notes: [] })

function blankRow() {
  return { materialId: null, qty: 1, requestDate: '' }
}

function addRow() {
  rows.value.push(blankRow())
}

const stat = computed(() => {
  const lines = result.lines || []
  const feasible = lines.filter((l: any) => l.feasible)
  return {
    feasible: feasible.length,
    onTime: feasible.filter((l: any) => l.onTime).length,
    late: feasible.filter((l: any) => !l.onTime).length,
    infeasible: lines.length - feasible.length
  }
})

async function searchMaterials(kw: string) {
  matLoading.value = true
  try {
    const data: any = await materialApi.list({ keyword: kw || undefined, pageNum: 1, pageSize: 50 })
    materialOptions.value = data.records || []
  } catch {
    /* 拦截器已提示 */
  } finally {
    matLoading.value = false
  }
}

async function check() {
  const lines = rows.value.filter((r) => r.materialId)
  if (!lines.length) return ElMessage.warning('至少选一行物料')
  if (lines.some((r) => !r.qty || Number(r.qty) <= 0)) return ElMessage.warning('数量必须大于 0')
  loading.value = true
  try {
    const data: any = await atpApi.check({
      mode: mode.value,
      lines: lines.map((r) => ({
        materialId: r.materialId,
        qty: r.qty,
        requestDate: r.requestDate || undefined
      }))
    })
    Object.assign(result, { mode: '', horizon: {}, lines: [], notes: [] }, data)
  } catch (e: any) {
    ElMessage.error(e?.message || '计算失败')
  } finally {
    loading.value = false
  }
}

const BINDING: Record<string, string> = {
  DUE_DATE_OK: '期望日可满足',
  STOCK: '库存/在途',
  MATERIAL: '材料齐套',
  CAPACITY: '产能',
  BEYOND_HORIZON: '窗口内给不出'
}

function bindingText(v: string) {
  return BINDING[v] || v || '—'
}

function bindingClass(v: string) {
  if (v === 'BEYOND_HORIZON') return 'bad'
  if (v === 'DUE_DATE_OK') return 'good'
  return 'warn'
}

const SOURCE: Record<string, string> = {
  ON_HAND: '现有',
  IN_TRANSIT: '采购在途',
  WORK_ORDER: '在制工单',
  NONE: '无供给'
}

function sourceText(v: string) {
  return SOURCE[v] || v || '—'
}

const REASON: Record<string, string> = {
  NO_STATION_TYPE: '工序未维护资源组',
  NO_AVAILABLE_STATION: '没有可用工位',
  NO_CAPACITY: '窗口内装不下'
}

function reasonText(v: string) {
  return REASON[v] || v
}

// ---------------- 销售待交（M28） ----------------
// 待交行来自 ERP，承诺日写回 ERP；MES 不落库，刷新即回读真值源。
const salesLoading = ref(false)
const calcAllLoading = ref(false)
const writing = ref(false)
const salesRows = ref<any[]>([])

/** 能算交期的行：物料已同步（否则没有 MES materialId）且还没算过 */
const promisableRows = computed(() =>
  salesRows.value.filter((r: any) => r.mapped && !r.calc && !r.calculating).slice(0, 20))

/** 能写回的行：算出了可行日期 */
const canWrite = (row: any) => !!row.calc?.feasible && !!row.calc?.promiseDate && !row.calc.written

const readyToWrite = computed(() => salesRows.value.filter(canWrite).slice(0, 50))

const salesStat = computed(() => {
  const rows = salesRows.value
  return {
    unpromised: rows.filter((r: any) => !r.promisedDate).length,
    promised: rows.filter((r: any) => !!r.promisedDate).length,
    late: rows.filter((r: any) => r.promisedDate && isLate(r.promisedDate, r.deliveryDate)).length
  }
})

/** 承诺日晚于客户要求日（yyyy-MM-dd 可安全比串；要求日为空时不算拖延） */
function isLate(promised: string, request: string | null) {
  return !!request && promised > request
}

async function loadSales() {
  salesLoading.value = true
  try {
    const data: any = await atpApi.openItems()
    salesRows.value = (data || []).map((r: any) => ({ ...r, calc: null, calculating: false, writing: false }))
  } catch (e: any) {
    // ERP 不可用时后端返回 40001，这里必须显示出来：空表会被读成「订单都交完了」
    ElMessage.error(e?.message || '拉取待交销售行失败')
    salesRows.value = []
  } finally {
    salesLoading.value = false
  }
}

/** 单行算交期：excludeSalesItemId 必须带上本行，否则这行会把自己算成已占用（承诺日系统性偏晚） */
async function calcOne(row: any) {
  if (!row.mapped) return ElMessage.warning('物料未同步到 MES，无法算交期')
  row.calculating = true
  try {
    const data: any = await atpApi.check({
      mode: 'AUTO',
      excludeSalesItemId: String(row.itemId),
      lines: [{ materialId: row.materialId, qty: row.openQty, requestDate: row.deliveryDate || undefined }]
    })
    row.calc = (data.lines || [])[0] || null
    if (row.calc && !row.calc.feasible) ElMessage.warning(`${row.orderNo}：窗口内给不出交期`)
  } catch (e: any) {
    ElMessage.error(e?.message || '计算失败')
  } finally {
    row.calculating = false
  }
}

async function calcAll() {
  const targets = promisableRows.value
  if (!targets.length) return
  calcAllLoading.value = true
  try {
    // 逐行算而不是一次 20 行：每行要带自己的 excludeSalesItemId，混在一批里会互相抵减
    for (const row of targets) {
      await calcOne(row)
    }
    ElMessage.success(`已算 ${targets.length} 行`)
  } finally {
    calcAllLoading.value = false
  }
}

async function writeOne(row: any) {
  if (!canWrite(row)) return
  row.writing = true
  try {
    await atpApi.promises({ items: [{ itemId: row.itemId, promisedDate: row.calc.promiseDate }] })
    row.calc.written = true
    ElMessage.success(`${row.orderNo} 承诺日 ${row.calc.promiseDate} 已写回 ERP`)
    await loadSales()
  } catch (e: any) {
    ElMessage.error(e?.message || '写回失败')
  } finally {
    row.writing = false
  }
}

async function writeAll() {
  const targets = readyToWrite.value
  if (!targets.length) return
  writing.value = true
  try {
    const resp: any = await atpApi.promises({
      items: targets.map((r: any) => ({ itemId: r.itemId, promisedDate: r.calc.promiseDate }))
    })
    ElMessage.success(`已写回 ${resp?.accepted ?? targets.length} 行`)
    await loadSales()
  } catch (e: any) {
    ElMessage.error(e?.message || '写回失败')
  } finally {
    writing.value = false
  }
}

onMounted(() => loadSales())

function exportCsv() {
  const header = ['物料编码', '物料名称', '数量', '单位', '期望日', '承诺日', '结论', '卡在哪',
    '依据', '现有量', '无交期供给', 'CTP材料齐套日']
  const body = (result.lines || []).map((l: any) => [
    l.materialCode || '', l.materialName || '', l.qty, l.unit || '', l.requestDate,
    l.promiseDate || '',
    !l.feasible ? '不可行' : l.onTime ? '按期' : '延期',
    bindingText(l.binding), l.bindingDetail || '',
    l.atp?.onHand ?? '', l.atp?.undatedSupplyQty ?? '',
    l.ctp?.materialReadyDate || ''
  ])
  downloadCsv(`交期承诺-${new Date().toISOString().slice(0, 10)}.csv`, header, body)
}
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  row-gap: 8px;
}

.hint {
  margin-left: auto;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  border-bottom: 1px dashed var(--el-border-color);
  cursor: help;
}

.tip {
  margin-top: 12px;
}

.input-grid {
  margin-top: 12px;
}

.empty {
  margin: 16px 0;
  color: var(--el-text-color-secondary);
  font-size: 13px;
}

.stats {
  display: flex;
  gap: 28px;
  margin: 16px 0;
  flex-wrap: wrap;
  align-items: center;
}

.promise {
  font-weight: 600;
  color: var(--el-color-primary);
}

.dim {
  color: var(--el-text-color-secondary);
}

.good {
  color: var(--el-color-success);
}

.warn {
  color: var(--el-color-warning);
}

.bad,
.neg {
  color: var(--el-color-danger);
}

.detail {
  padding: 4px 12px 12px;
}

.detail-block + .detail-block {
  margin-top: 14px;
}

.detail-title {
  font-size: 13px;
  font-weight: 600;
  margin-bottom: 6px;
}

.detail-sub {
  margin-top: 6px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.step-table {
  margin-top: 8px;
}

.slice {
  font-variant-numeric: tabular-nums;
}

.notes {
  margin: 0;
  padding-left: 18px;
  font-size: 12px;
  color: var(--el-text-color-regular);
}
</style>
