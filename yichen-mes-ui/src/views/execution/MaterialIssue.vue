<template>
  <el-card>
    <div class="toolbar">
      <el-button type="primary" @click="openCreate">新建领料单</el-button>
      <el-select v-model="statusFilter" placeholder="状态筛选" clearable style="width: 150px; margin-left: 12px" @change="load(1)">
        <el-option v-for="s in statuses" :key="s.value" :label="s.label" :value="s.value" />
      </el-select>
      <el-select v-model="typeFilter" placeholder="来源筛选" clearable style="width: 150px; margin-left: 12px" @change="load(1)">
        <el-option label="手工开单" value="MANUAL" />
        <el-option label="倒冲生成" value="BACKFLUSH" />
      </el-select>
      <el-input v-model="keyword" placeholder="单号 / 工单号" clearable style="width: 200px; margin-left: 12px"
        @keyup.enter="load(1)" @clear="load(1)" />
      <el-button style="margin-left: 8px" @click="load(1)">查询</el-button>
      <el-button style="margin-left: 8px" :loading="syncLoading" @click="syncMaterials">同步物料</el-button>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="领料单号" width="150" show-overflow-tooltip />
      <el-table-column prop="workOrderDocNo" label="工单号" width="150" show-overflow-tooltip />
      <el-table-column label="来源" width="72">
        <template #default="{ row }">
          <el-tag v-if="row.issueType === 'BACKFLUSH'" type="warning" size="small">倒冲</el-tag>
          <span v-else>手工</span>
        </template>
      </el-table-column>
      <el-table-column prop="status" label="状态" width="88">
        <template #default="{ row }">
          <el-tag :type="statusType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="发料时间" width="166" show-overflow-tooltip>
        <template #default="{ row }">{{ fmtTime(row.issueTime) }}</template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" min-width="120" show-overflow-tooltip />
      <el-table-column prop="createdTime" label="创建时间" width="166" show-overflow-tooltip>
        <template #default="{ row }">{{ formatDateTime(row.createdTime) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="224" fixed="right" class-name="col-actions">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button v-if="row.status === 'DRAFT'" link type="primary" @click="openEdit(row)">编辑</el-button>
          <el-button v-if="row.status === 'DRAFT'" link type="success" :loading="actingId === row.id" @click="act(row, 'issue')">发料</el-button>
          <el-button v-if="row.status === 'DRAFT'" link type="danger" @click="act(row, 'cancel')">取消</el-button>
          <el-button v-if="row.status === 'ISSUED'" link type="warning" :loading="actingId === row.id" @click="act(row, 'reverse')">红冲</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-pagination class="pager" layout="total, prev, pager, next" :total="total" :page-size="pageSize"
      :current-page="pageNum" @current-change="load" />

    <!-- 新建 / 编辑 -->
    <el-drawer v-model="formVisible" :title="form.id ? '编辑领料单' : '新建领料单'" size="70%">
      <el-form :model="form" label-width="100px">
        <el-form-item label="工单" required>
          <el-select v-model="form.workOrderId" filterable placeholder="请选择工单" style="width: 320px"
            :disabled="!!form.id" @change="onOrderChange">
            <el-option v-for="o in workOrders" :key="o.id"
              :label="`${o.docNo}（计划 ${o.planQty}，${o.status}）`" :value="o.id" />
          </el-select>
          <span class="unit-tip">发料确认后不可修改，整单推送到 ERP 原料仓出库</span>
        </el-form-item>
        <el-form-item label="发料场景">
          <el-radio-group v-model="form.issueScene" @change="onSceneChange">
            <el-radio label="NORMAL">普通领料</el-radio>
            <el-radio label="SUBCONTRACT">委外发料</el-radio>
          </el-radio-group>
          <span class="unit-tip">
            普通领料走 ERP 领料出库；委外发料走 ERP 委外发料接口（只写 SUBCON_OUT、只记一次成本），
            每行必须挂委外工序，且数量不得超过 ERP 委外单的组件待发量
          </span>
        </el-form-item>
        <el-form-item v-if="form.issueScene === 'SUBCONTRACT'" label="ERP 委外单">
          <el-input v-model="form.subcontractNo" placeholder="在工单抽屉「委外工序下发」后得到的 SC 单号"
            style="width: 320px" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.remark" placeholder="可空" style="width: 480px" />
        </el-form-item>
      </el-form>

      <el-table :data="form.lines" border size="small">
        <el-table-column label="物料" min-width="240">
          <template #default="{ row }">
            <el-select v-model="row.materialId" filterable remote clearable :remote-method="searchMaterials"
              :loading="matLoading" placeholder="搜编码 / 名称" style="width: 100%"
              no-match-text="没有匹配的物料，先点上方「同步物料」"
              @change="(id: string) => onMaterialChange(row, id)">
              <el-option v-for="m in materialOptions" :key="m.erpMaterialId || m.id"
                :label="`${m.code} ${m.name}${m.spec ? '（' + m.spec + '）' : ''}`"
                :value="String(m.erpMaterialId || m.id)" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column prop="materialCode" label="物料编码" width="130" />
        <el-table-column v-if="form.issueScene === 'SUBCONTRACT'" label="委外工序" width="180">
          <template #default="{ row }">
            <el-select v-model="row.operationTaskId" clearable placeholder="选委外工序" style="width: 100%">
              <el-option v-for="t in outsourcedTasks" :key="t.id"
                :label="`第 ${t.seq} 道 ${t.operationName || t.operationId}`" :value="String(t.id)" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="需求量" width="120">
          <template #default="{ row }">
            <el-input-number v-model="row.requiredQty" :min="0" :precision="4" :controls="false" style="width: 100%" />
          </template>
        </el-table-column>
        <el-table-column label="实发量" width="120">
          <template #default="{ row }">
            <el-input-number v-model="row.issueQty" :min="0.0001" :precision="4" :controls="false" style="width: 100%" />
          </template>
        </el-table-column>
        <el-table-column label="ERP 结存 / 缺口" width="170">
          <template #default="{ row }">
            <span v-if="row.onHandQty != null" :class="{ 'short-line': row.shortage != null && row.shortage > 0 }">
              {{ row.onHandQty }} / {{ row.shortage }}
            </span>
            <span v-else class="unit-tip">库存未知</span>
          </template>
        </el-table-column>
        <el-table-column label="批次 / 序列号" min-width="260">
          <template #default="{ row }">
            <el-button v-if="row.tracking === 'SERIAL'" size="small" plain
              :type="row.serialNos ? 'primary' : 'default'" @click="openSerialPicker(row)">
              {{ row.serialNos ? `已选 ${serialCountOf(row)} 件` : '选序列号' }}
            </el-button>
            <template v-else>
              <el-select v-model="row.batchId" clearable filterable
                :loading="!!availLoading[String(row.materialId)]"
                :placeholder="row.materialId ? '不做批次管理可留空' : '先选物料'"
                :disabled="!row.materialId" style="width: 100%"
                @change="(id: string) => onBatchChange(row, id)">
                <el-option v-for="b in batchOptions(row)" :key="b.batchId"
                  :label="batchLabel(b)" :value="String(b.batchId)"
                  :disabled="b.erpBucket === 'NO'">
                  <span>{{ batchLabel(b) }}</span>
                  <span v-if="b.source === 'ERP'" class="batch-src src-erp">ERP</span>
                  <span v-else class="batch-src src-manual">手工</span>
                </el-option>
              </el-select>
              <div v-if="row.materialId" class="batch-foot">
                <span class="batch-hint">{{ batchHint(row) }}</span>
                <el-button v-if="pickedCandidate(row)?.conflict" link type="warning" size="small"
                  @click="adoptErp(row)">认领为 ERP 批次</el-button>
                <el-button link size="small" :loading="!!availLoading[String(row.materialId)]"
                  @click="refreshCandidates(row)">从 ERP 刷新</el-button>
              </div>
            </template>
          </template>
        </el-table-column>
        <el-table-column label="" width="60">
          <template #default="{ $index }">
            <el-button link type="danger" @click="form.lines.splice($index, 1)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
      <div class="line-actions">
        <el-button plain @click="addLine">+ 添加明细行</el-button>
        <el-button type="primary" plain :loading="suggestLoading" :disabled="!form.workOrderId"
          @click="fillFromBom">按 BOM 生成明细</el-button>
        <span v-if="suggestMeta" class="unit-tip">{{ suggestMeta }}</span>
      </div>

      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存草稿</el-button>
      </template>
    </el-drawer>

    <!-- 详情 -->
    <el-drawer v-model="detailVisible" :title="`领料单 - ${detail?.header?.docNo || ''}`" size="72%">
      <el-descriptions :column="2" border v-if="detail">
        <el-descriptions-item label="状态">
          <el-tag :type="statusType(detail.header.status)" size="small">{{ statusLabel(detail.header.status) }}</el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="工单号">{{ detail.header.workOrderDocNo }}</el-descriptions-item>
        <el-descriptions-item label="发料时间">{{ fmtTime(detail.header.issueTime) }}</el-descriptions-item>
        <el-descriptions-item label="备注">{{ detail.header.remark || '-' }}</el-descriptions-item>
      </el-descriptions>
      <el-table :data="detail?.lines || []" border size="small" class="detail-table"
        :summary-method="costSummary" show-summary>
        <el-table-column prop="lineNo" label="行号" width="55" align="center" />
        <el-table-column prop="materialCode" label="物料编码" width="115" />
        <el-table-column prop="requiredQty" label="需求量" width="80" align="right" />
        <el-table-column prop="issueQty" label="实发量" width="80" align="right" />
        <el-table-column prop="batchNo" label="批次号" min-width="130" show-overflow-tooltip />
        <el-table-column label="序列号" min-width="170" show-overflow-tooltip>
          <template #default="{ row }">{{ row.serialNos ? row.serialNos : '-' }}</template>
        </el-table-column>
        <el-table-column label="已退" width="65" align="right">
          <template #default="{ row }">{{ row.returnedQty ?? 0 }}</template>
        </el-table-column>
        <el-table-column label="已报废" width="75" align="right">
          <template #default="{ row }">{{ row.scrappedQty ?? 0 }}</template>
        </el-table-column>
        <el-table-column label="可处理" width="75" align="right">
          <template #default="{ row }">{{ returnableOf(row) }}</template>
        </el-table-column>
        <el-table-column label="成本（已发 / 已退）" width="150" align="right">
          <template #default="{ row }">
            <div v-if="hasCost(row)" class="cost-cell">
              <div>{{ money(row.issuedCostAmount) }}</div>
              <div class="cost-sub">已退 {{ money(row.returnedCostAmount ?? 0) }}</div>
            </div>
            <span v-else class="cost-missing">未回填</span>
          </template>
        </el-table-column>
        <el-table-column prop="status" label="行状态" width="105">
          <template #default="{ row }">
            <el-tag :type="row.status === 'RETURNED' ? 'info' : row.status === 'PARTIAL_RETURNED' ? 'warning' : 'success'" size="small">
              {{ lineStatusLabel(row.status) }}
            </el-tag>
          </template>
        </el-table-column>
      </el-table>

      <div class="return-head">
        <span>退料记录</span>
        <el-button
          v-if="detail?.header?.status === 'ISSUED' && returnableLines.length"
          type="warning" size="small" @click="openReturn">退料</el-button>
      </div>
      <el-table :data="returns" border size="small" empty-text="暂无退料记录">
        <el-table-column prop="docNo" label="退料单号" min-width="170" />
        <el-table-column label="退料时间" min-width="160">
          <template #default="{ row }">{{ fmtTime(row.returnTime) }}</template>
        </el-table-column>
        <el-table-column prop="remark" label="备注" min-width="160" show-overflow-tooltip />
        <el-table-column label="操作" width="90">
          <template #default="{ row }">
            <el-button link type="primary" @click="openReturnDetail(row)">明细</el-button>
          </template>
        </el-table-column>
      </el-table>

      <div class="return-head">
        <span>报废记录</span>
        <el-button
          v-if="detail?.header?.status === 'ISSUED' && scrapableLines.length"
          type="danger" plain size="small" @click="openScrap">报废</el-button>
      </div>
      <el-table :data="scraps" border size="small" empty-text="暂无报废记录">
        <el-table-column prop="docNo" label="报废单号" min-width="170" />
        <el-table-column label="报废时间" min-width="160">
          <template #default="{ row }">{{ fmtTime(row.scrapTime) }}</template>
        </el-table-column>
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag :type="row.status === 'REVERSED' ? 'info' : 'danger'" size="small">
              {{ row.status === 'REVERSED' ? '已冲销' : '已报废' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="remark" label="备注" min-width="140" show-overflow-tooltip />
        <el-table-column label="操作" width="150">
          <template #default="{ row }">
            <el-button link type="primary" @click="openScrapDetail(row)">明细</el-button>
            <el-button v-if="row.status === 'SCRAPPED'" link type="danger" @click="reverseScrap(row)">冲销</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-drawer>

    <!-- 退料 -->
    <el-dialog v-model="returnVisible" title="退料（按领料行退数量）" width="720px">
      <el-alert type="info" :closable="false" show-icon
        title="退料一次过账：回补原批次并推送 ERP 入库；已有退料的领料单不能再整单红冲。" class="mb12" />
      <el-alert v-if="returnForm.issueType === 'BACKFLUSH'" type="warning" :closable="false" show-icon
        title="倒冲单退料 = 确认实际少耗：减少净耗用与 ERP 成本，同时释放倒冲额度（未清缺口会拦完工）；要作废整次倒冲请整单红冲。" class="mb12" />
      <el-table :data="returnForm.lines" border size="small">
        <el-table-column prop="materialCode" label="物料编码" min-width="120" show-overflow-tooltip />
        <el-table-column prop="batchNo" label="批次号" min-width="150" show-overflow-tooltip>
          <template #default="{ row }">{{ row.batchNo || '无批次' }}</template>
        </el-table-column>
        <el-table-column label="已发" width="68" align="right">
          <template #default="{ row }">{{ row.issueQty }}</template>
        </el-table-column>
        <el-table-column label="可退" width="68" align="right">
          <template #default="{ row }">{{ row.returnable }}</template>
        </el-table-column>
        <el-table-column label="退料数量" width="132">
          <template #default="{ row }">
            <el-select v-if="row.serialOptions" v-model="row.serials" multiple size="small"
              placeholder="选要退的号" style="width: 100%" @change="(v: string[]) => onSerialsPicked(row, v)">
              <el-option v-for="no in row.serialOptions" :key="no" :label="no" :value="no" />
            </el-select>
            <el-input-number v-else v-model="row.qty" :min="0" :max="Number(row.returnable)" :precision="4" :controls="false" size="small" style="width: 100%" />
          </template>
        </el-table-column>
        <el-table-column label="退料原因" width="132">
          <template #default="{ row }">
            <el-select v-model="row.reason" size="small" filterable style="width: 100%">
              <el-option v-for="r in returnReasons" :key="r.value" :label="r.label" :value="r.value" />
            </el-select>
          </template>
        </el-table-column>
      </el-table>
      <el-input v-model="returnForm.remark" class="mt12" placeholder="退料备注（可选，原因请在上表选择）" maxlength="200" />
      <template #footer>
        <el-button @click="returnVisible = false">取消</el-button>
        <el-button type="primary" :loading="returnSaving" @click="submitReturn">确认退料</el-button>
      </template>
    </el-dialog>

    <!-- 退料单明细 -->
    <el-dialog v-model="returnDetailVisible" :title="`退料单 - ${returnDetail?.header?.docNo || ''}`" width="620px">
      <el-table :data="returnDetail?.lines || []" border size="small">
        <el-table-column prop="lineNo" label="行号" width="70" align="center" />
        <el-table-column prop="materialCode" label="物料编码" min-width="130" />
        <el-table-column prop="batchNo" label="批次号" min-width="170" show-overflow-tooltip />
        <el-table-column prop="qty" label="退料数量" width="120" align="right" />
        <el-table-column prop="returnReasonLabel" label="退料原因" width="110" />
        <el-table-column prop="remark" label="备注" min-width="140" show-overflow-tooltip />
      </el-table>
    </el-dialog>

    <!-- 报废（M20） -->
    <el-dialog v-model="scrapVisible" title="报废（按领料行报报废）" width="720px">
      <el-alert type="info" :closable="false" show-icon
        title="报废只记账、不动库存：料在发料时已从批次与 ERP 原料仓扣过，报废不再回补；报废后该行不能再退同样的数量。"
        class="mb12" />
      <el-table :data="scrapForm.lines" border size="small">
        <el-table-column prop="materialCode" label="物料编码" min-width="120" show-overflow-tooltip />
        <el-table-column prop="batchNo" label="批次号" min-width="150" show-overflow-tooltip>
          <template #default="{ row }">{{ row.batchNo || '无批次' }}</template>
        </el-table-column>
        <el-table-column label="已发" width="68" align="right">
          <template #default="{ row }">{{ row.issueQty }}</template>
        </el-table-column>
        <el-table-column label="可报废" width="72" align="right">
          <template #default="{ row }">{{ row.scrapable }}</template>
        </el-table-column>
        <el-table-column label="报废数量" width="132">
          <template #default="{ row }">
            <el-select v-if="row.serialOptions" v-model="row.serials" multiple size="small"
              placeholder="选要报废的号" style="width: 100%" @change="(v: string[]) => onSerialsPicked(row, v)">
              <el-option v-for="no in row.serialOptions" :key="no" :label="no" :value="no" />
            </el-select>
            <el-input-number v-else v-model="row.qty" :min="0" :max="Number(row.scrapable)" :precision="4"
              :controls="false" size="small" style="width: 100%" />
          </template>
        </el-table-column>
        <el-table-column label="报废原因" width="132">
          <template #default="{ row }">
            <el-select v-model="row.reason" size="small" filterable style="width: 100%">
              <el-option v-for="r in scrapReasons" :key="r.value" :label="r.label" :value="r.value" />
            </el-select>
          </template>
        </el-table-column>
      </el-table>
      <el-input v-model="scrapForm.remark" class="mt12" placeholder="报废备注（可选，原因请在上表选择）" maxlength="200" />
      <template #footer>
        <el-button @click="scrapVisible = false">取消</el-button>
        <el-button type="danger" :loading="scrapSaving" @click="submitScrap">确认报废</el-button>
      </template>
    </el-dialog>

    <!-- 报废单明细 -->
    <el-dialog v-model="scrapDetailVisible" :title="`报废单 - ${scrapDetail?.header?.docNo || ''}`" width="620px">
      <el-table :data="scrapDetail?.lines || []" border size="small">
        <el-table-column prop="lineNo" label="行号" width="70" align="center" />
        <el-table-column prop="materialCode" label="物料编码" min-width="130" />
        <el-table-column prop="batchNo" label="批次号" min-width="170" show-overflow-tooltip />
        <el-table-column prop="qty" label="报废数量" width="120" align="right" />
        <el-table-column prop="scrapReasonLabel" label="报废原因" width="110" />
        <el-table-column prop="remark" label="备注" min-width="140" show-overflow-tooltip />
      </el-table>
    </el-dialog>

    <!-- 选序列号（M67）：号的可选清单来自 ERP（MES 没有件级库存），这里只做勾选 -->
    <el-dialog v-model="serialVisible" :title="`选序列号 - ${serialTarget?.materialCode || ''}`" width="820px">
      <div class="serial-toolbar">
        <el-input v-model="serialKeyword" placeholder="输入序列号关键字过滤" clearable style="width: 240px"
          @input="onSerialKeyword" />
        <span class="unit-tip">只列 ERP 原料仓里还有量的件；勾选数量就是实发量</span>
      </div>
      <el-table ref="serialTableRef" :data="serialRows" row-key="serialNo" border size="small" height="380"
        v-loading="serialLoading" @selection-change="onSerialPicked">
        <el-table-column type="selection" width="45" reserve-selection />
        <el-table-column prop="serialNo" label="序列号" min-width="180" />
        <el-table-column label="成本" width="100" align="right">
          <template #default="{ row }">{{ money(row.costPrice) }}</template>
        </el-table-column>
        <el-table-column prop="productionDate" label="生产日期" width="120" />
        <el-table-column prop="warrantyEnd" label="保修到期" width="120" />
        <el-table-column label="检验" width="90">
          <template #default="{ row }">{{ row.inspectionStatus || 'NONE' }}</template>
        </el-table-column>
      </el-table>
      <template #footer>
        <el-button @click="serialVisible = false">取消</el-button>
        <el-button type="primary" @click="confirmSerials">用这 {{ pickedSerials.length }} 件</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import { formatDateTime } from '@/utils/datetime'
import { ElMessage, ElMessageBox } from 'element-plus'
import { materialIssueApi, materialReturnApi, materialScrapApi } from '@/api/issue'
import { workOrderApi } from '@/api/execution'
import { batchApi } from '@/api/trace'
import { materialApi } from '@/api/material'
import { serialOptionApi } from '@/api/base'

const statuses = [
  { value: 'DRAFT', label: '草稿' },
  { value: 'ISSUED', label: '已发料' },
  { value: 'CANCELED', label: '已取消' },
  { value: 'REVERSED', label: '已红冲' }
]

const records = ref<any[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = ref(20)
const loading = ref(false)
const statusFilter = ref('')
const typeFilter = ref('')
const keyword = ref('')
const actingId = ref<string | null>(null)

const workOrders = ref<any[]>([])
const batches = ref<any[]>([])
/** 选批候选缓存（M112）：materialId → BatchCandidateView；随物料选择按需拉取，不是一次性把全量批次灌进来 */
const availMap = ref<Record<string, any>>({})
const availLoading = ref<Record<string, boolean>>({})
const materialOptions = ref<any[]>([])
const matLoading = ref(false)
const syncLoading = ref(false)

const suggestLoading = ref(false)
const suggestMeta = ref('')
const formVisible = ref(false)
const saving = ref(false)
const form = reactive<any>({ id: null, workOrderId: null, remark: '', issueScene: 'NORMAL', subcontractNo: '', lines: [] })
/** 委外发料可选工序（只列 isOutsourced 的任务；普通领料不用） */
const outsourcedTasks = ref<any[]>([])

const detailVisible = ref(false)
const returns = ref<any[]>([])
const returnVisible = ref(false)
const returnSaving = ref(false)
const returnForm = reactive<any>({ issueId: null, remark: '', lines: [] })

/** 退料原因字典（M19，字典只在后端维护一处） */
const returnReasons = ref<{ value: string; label: string }[]>([])

async function loadReturnReasons() {
  try {
    returnReasons.value = (await materialIssueApi.returnReasons()) as unknown as any[]
  } catch {
    // 字典拉不到时退化为空下拉，不阻塞退料（后端默认 OTHER）
    returnReasons.value = []
  }
}

/** 报废（M20）：记录、字典、弹窗状态 */
const scraps = ref<any[]>([])
const scrapReasons = ref<{ value: string; label: string }[]>([])
const scrapVisible = ref(false)
const scrapSaving = ref(false)
const scrapForm = reactive<any>({ issueId: null, remark: '', lines: [] })
const scrapDetailVisible = ref(false)
const scrapDetail = ref<any>(null)

async function loadScrapReasons() {
  try {
    scrapReasons.value = (await materialIssueApi.scrapReasons()) as unknown as any[]
  } catch {
    // 字典拉不到时退化为空下拉，不阻塞报废（后端默认 OTHER）
    scrapReasons.value = []
  }
}
const returnDetailVisible = ref(false)
const returnDetail = ref<any>(null)
const detail = ref<any>(null)

async function load(page = pageNum.value) {
  loading.value = true
  try {
    const data: any = await materialIssueApi.list({
      pageNum: page, pageSize: pageSize.value,
      status: statusFilter.value || undefined,
      issueType: typeFilter.value || undefined,
      keyword: keyword.value || undefined
    })
    records.value = data.records
    total.value = Number(data.total || 0)
    pageNum.value = page
  } catch { /* 请求拦截器已统一提示错误，这里只负责复位状态 */ 
  } finally {
    loading.value = false
  }
}

async function loadRefs() {
  const orders: any = await workOrderApi.list({ pageNum: 1, pageSize: 200 })
  workOrders.value = orders.records
  const bs: any = await batchApi.list({ pageNum: 1, pageSize: 200 })
  batches.value = bs.records
  loadMaterials('')
}

// ---------------------------------------------------------------- 序列号（M67）

const serialVisible = ref(false)
const serialLoading = ref(false)
const serialKeyword = ref('')
const serialRows = ref<any[]>([])
const serialTarget = ref<any>(null)
const serialTableRef = ref<any>(null)
const pickedSerials = ref<any[]>([])
let serialTimer: any = null

/** 「SERIAL-ABC,SN-XYZ」→ 数组；空串 → 空数组（与后端 SerialNos.parse 同口径，不去重不排序） */
function splitSerials(raw: string | null | undefined): string[] {
  if (!raw) return []
  return String(raw).split(',').map((s) => s.trim()).filter((s) => s.length > 0)
}

function serialCountOf(row: any) {
  return splitSerials(row.serialNos).length
}

/** 打开选号：先把已选号打上勾（分页不会被搜索框冲掉，reserve-selection 兜着） */
async function openSerialPicker(row: any) {
  serialTarget.value = row
  serialKeyword.value = ''
  pickedSerials.value = []
  serialVisible.value = true
  await loadSerialRows()
}

async function loadSerialRows() {
  if (!serialTarget.value?.materialId) {
    serialRows.value = []
    return
  }
  serialLoading.value = true
  try {
    const rows: any = await serialOptionApi.available({
      materialId: String(serialTarget.value.materialId),
      keyword: serialKeyword.value || undefined,
      limit: 200
    })
    serialRows.value = rows || []
    await nextTick()
    applyPickedSelection()
  } catch {
    /* 请求拦截器已统一提示 */
    serialRows.value = []
  } finally {
    serialLoading.value = false
  }
}

/** 回显：把行上已有的号在表格里勾上 */
function applyPickedSelection() {
  const table = serialTableRef.value
  if (!table) return
  table.clearSelection()
  const wanted = new Set(splitSerials(serialTarget.value?.serialNos))
  serialRows.value.forEach((r: any) => {
    if (wanted.has(r.serialNo)) table.toggleRowSelection(r, true)
  })
}

function onSerialKeyword() {
  if (serialTimer) clearTimeout(serialTimer)
  serialTimer = setTimeout(loadSerialRows, 300)
}

function onSerialPicked(rows: any[]) {
  pickedSerials.value = rows
}

/** 确认选号：实发量由号数覆写（后端也这么判，前端不给「数量与号数不一致」的机会） */
function confirmSerials() {
  if (!serialTarget.value) return
  if (!pickedSerials.value.length) return ElMessage.warning('请至少勾选一件')
  serialTarget.value.serialNos = pickedSerials.value.map((r: any) => r.serialNo).join(',')
  serialTarget.value.issueQty = pickedSerials.value.length
  serialVisible.value = false
}

/** 退料/报废弹窗里按号勾选：数量跟着号数走 */
function onSerialsPicked(row: any, picked: string[]) {
  row.qty = (picked || []).length
}

/** 物料远程搜索：缓存表只读，数据来自 ERP 同步 */
async function loadMaterials(kw: string) {
  matLoading.value = true
  try {
    const data: any = await materialApi.list({ keyword: kw || undefined, pageNum: 1, pageSize: 50 })
    materialOptions.value = data.records || []
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    matLoading.value = false
  }
}

let materialSearchTimer: any = null
function searchMaterials(kw: string) {
  if (materialSearchTimer) clearTimeout(materialSearchTimer)
  materialSearchTimer = setTimeout(() => loadMaterials(kw), 300)
}

function onMaterialChange(line: any, id: string) {
  const hit = materialOptions.value.find((m: any) => String(m.erpMaterialId || m.id) === String(id))
  line.materialCode = hit ? hit.code : ''
  line.tracking = hit ? hit.tracking : null
  // 换成别的物料：号与批次都作废，否则会把上一个物料的号带到新行上
  line.serialNos = null
  line.batchId = null
  void loadCandidates(line)
}

/**
 * 按需从 ERP 同步该物料的真实批次（M112）。
 * 失败不阻断发料：后端已降级为「返回本地存量 + stale 标记」，这里只需把提示显示出来。
 */
async function loadCandidates(line: any) {
  const mid = line.materialId ? String(line.materialId) : ''
  if (!mid) return
  if (availMap.value[mid]) return // 同一物料多行复用，别为每行都打一次 ERP
  availLoading.value[mid] = true
  try {
    availMap.value[mid] = await batchApi.available({ materialId: mid })
  } catch {
    /* 请求拦截器已统一提示；保留 undefined 让 batchOptions 走本地回退 */
  } finally {
    availLoading.value[mid] = false
  }
}

async function syncMaterials() {
  syncLoading.value = true
  try {
    const r: any = await materialApi.sync()
    if (r && r.skipped) {
      ElMessage.warning(r.message || 'ERP 未启用，未执行同步')
    } else {
      ElMessage.success(`物料同步完成：拉取 ${r.fetched}，新增 ${r.inserted}，更新 ${r.updated}`)
      loadMaterials('')
    }
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    syncLoading.value = false
  }
}

function newLine() {
  return { materialId: '', materialCode: '', requiredQty: null, issueQty: null, batchId: null,
    serialNos: null, tracking: null, onHandQty: null, shortage: null, operationTaskId: null }
}

function addLine() {
  form.lines.push(newLine())
}

function openCreate() {
  form.id = null
  form.workOrderId = null
  form.remark = ''
  form.issueScene = 'NORMAL'
  form.subcontractNo = ''
  outsourcedTasks.value = []
  form.lines = [newLine()]
  formVisible.value = true
  loadRefs()
}

async function openEdit(row: any) {
  const data: any = await materialIssueApi.detail(row.id)
  form.id = row.id
  form.workOrderId = data.header.workOrderId
  form.remark = data.header.remark
  form.issueScene = data.header.issueScene || 'NORMAL'
  form.subcontractNo = data.header.subcontractNo || ''
  loadOutsourcedTasks()
  form.lines = data.lines.map((l: any) => ({
    materialId: l.materialId == null ? '' : String(l.materialId),
    materialCode: l.materialCode,
    requiredQty: l.requiredQty == null ? null : Number(l.requiredQty),
    issueQty: Number(l.issueQty),
    batchId: l.batchId == null ? null : String(l.batchId),
    serialNos: l.serialNos || null,
    tracking: l.tracking || null
  }))
  formVisible.value = true
  loadRefs()
  // 已选好的批次要显示成「批次号」而不是裸 id，逐行补拉候选（同一物料只打一次 ERP）
  form.lines.forEach((l: any) => void loadCandidates(l))
}

async function openDetail(row: any) {
  try {
    detail.value = await materialIssueApi.detail(row.id)
  } catch (e: any) {
    ElMessage.error(e?.message || '领料单详情加载失败')
    return
  }
  returns.value = []
  scraps.value = []
  detailVisible.value = true
  try {
    returns.value = (await materialIssueApi.returns(row.id)) as any
  } catch (e: any) {
    ElMessage.error(e?.message || '退料记录加载失败')
  }
  try {
    scraps.value = (await materialIssueApi.scraps(row.id)) as any
  } catch (e: any) {
    ElMessage.error(e?.message || '报废记录加载失败')
  }
}

/** 后端 LocalDateTime 直出是 2026-12-17T20:12:20.645277，列表里要截到秒 */
function fmtTime(v?: string) {
  return v ? String(v).replace('T', ' ').slice(0, 19) : '-'
}

/** 金额展示（千分位两位）：成本只由 ERP 回传，MES 不自己算价 */
const money = (value: number | string | null | undefined) =>
  Number(value ?? 0).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })

/** 该行有成本吗：有领料但金额为 0 说明 M21 之前的老单据还没回填，不能显示成 ¥0 */
function hasCost(row: any) {
  return row?.issuedCostAmount != null && Number(row.issuedCostAmount) > 0
}

/** 表尾：只合计成本两列，其余留空，避免"合计行号 42"这种噪音 */
function costSummary({ columns }: any) {
  const lines = detail.value?.lines || []
  const issued = lines.reduce((sum: number, row: any) => sum + Number(row.issuedCostAmount ?? 0), 0)
  const returned = lines.reduce((sum: number, row: any) => sum + Number(row.returnedCostAmount ?? 0), 0)
  return columns.map((_col: any, index: number) => {
    if (index === 0) return '合计'
    const label = _col?.label || ''
    if (label.startsWith('成本')) return money(issued)
    if (index === 8) return '已退 ' + money(returned)
    return ''
  })
}

/** 一行的可处理量：已发 − 已退 − 已报废（退料与报废共用同一个池） */
function returnableOf(row: any) {
  if (row.status === 'RETURNED' || row.status === 'REVERSED') return 0
  const left = Number(row.issueQty || 0) - Number(row.returnedQty || 0) - Number(row.scrappedQty || 0)
  return left > 0 ? Number(left.toFixed(4)) : 0
}

const returnableLines = computed(() => (detail.value?.lines || []).filter((l: any) => returnableOf(l) > 0))

function lineStatusLabel(status: string) {
  return ({ ISSUED: '已发料', PARTIAL_RETURNED: '部分退回', RETURNED: '已退回', REVERSED: '已红冲' } as any)[status] || status
}

function openReturn() {
  returnForm.issueId = detail.value?.header?.id
  returnForm.remark = ''
  returnForm.issueType = detail.value?.header?.issueType
  returnForm.lines = returnableLines.value.map((l: any) => {
    // 按号管理的行：可退号由后端算好（已发的号 − 已退 − 已废），前端只勾选
    const serialOptions = l.tracking === 'SERIAL' ? (l.returnableSerialNos || []) : null
    return {
      issueLineId: l.id,
      materialCode: l.materialCode,
      batchNo: l.batchNo,
      serialOptions,
      serials: [],
      issueQty: l.issueQty,
      returnable: serialOptions ? serialOptions.length : returnableOf(l),
      reason: 'OTHER',
      qty: 0
    }
  })
  returnVisible.value = true
}

async function submitReturn() {
  const picked = returnForm.lines.filter((l: any) => Number(l.qty) > 0)
  if (!picked.length) return ElMessage.warning('请填写至少一行的退料数量')
  if (picked.some((l: any) => Number(l.qty) > Number(l.returnable))) return ElMessage.warning('退料数量不能超过可退量')
  returnSaving.value = true
  try {
    await materialIssueApi.createReturn(returnForm.issueId, {
      remark: returnForm.remark || null,
      lines: picked.map((l: any) => ({
        issueLineId: String(l.issueLineId),
        qty: Number(l.qty),
        serialNos: l.serialOptions ? (l.serials || []).join(',') : null,
        reason: l.reason || 'OTHER',
        remark: null
      }))
    })
    ElMessage.success('已退料')
    returnVisible.value = false
    await openDetail({ id: returnForm.issueId })
    load()
  } catch (e: any) {
    ElMessage.error(e?.message || '退料失败')
  } finally {
    returnSaving.value = false
  }
}

async function openReturnDetail(row: any) {
  try {
    returnDetail.value = await materialReturnApi.detail(row.id)
    returnDetailVisible.value = true
  } catch (e: any) {
    ElMessage.error(e?.message || '退料明细加载失败')
  }
}

// ---------------------------------------------------------------- 报废（M20）

const scrapableLines = computed(() => (detail.value?.lines || []).filter((l: any) => returnableOf(l) > 0))

function openScrap() {
  scrapForm.issueId = detail.value?.header?.id
  scrapForm.remark = ''
  scrapForm.lines = scrapableLines.value.map((l: any) => {
    const serialOptions = l.tracking === 'SERIAL' ? (l.returnableSerialNos || []) : null
    return {
      issueLineId: l.id,
      materialCode: l.materialCode,
      batchNo: l.batchNo,
      serialOptions,
      serials: [],
      issueQty: l.issueQty,
      scrapable: serialOptions ? serialOptions.length : returnableOf(l),
      reason: 'OTHER',
      qty: 0
    }
  })
  scrapVisible.value = true
}

async function submitScrap() {
  const picked = scrapForm.lines.filter((l: any) => Number(l.qty) > 0)
  if (!picked.length) return ElMessage.warning('请填写至少一行的报废数量')
  if (picked.some((l: any) => Number(l.qty) > Number(l.scrapable))) return ElMessage.warning('报废数量不能超过可报废量')
  scrapSaving.value = true
  try {
    await materialIssueApi.createScrap(scrapForm.issueId, {
      remark: scrapForm.remark || null,
      lines: picked.map((l: any) => ({
        issueLineId: String(l.issueLineId),
        qty: Number(l.qty),
        serialNos: l.serialOptions ? (l.serials || []).join(',') : null,
        reason: l.reason || 'OTHER',
        remark: null
      }))
    })
    ElMessage.success('已报废')
    scrapVisible.value = false
    await openDetail({ id: scrapForm.issueId })
    load()
  } catch (e: any) {
    ElMessage.error(e?.message || '报废失败')
  } finally {
    scrapSaving.value = false
  }
}

async function openScrapDetail(row: any) {
  try {
    scrapDetail.value = await materialScrapApi.detail(row.id)
    scrapDetailVisible.value = true
  } catch (e: any) {
    ElMessage.error(e?.message || '报废明细加载失败')
  }
}

async function reverseScrap(row: any) {
  try {
    await ElMessageBox.confirm(
      `确认冲销报废单 ${row.docNo} 吗？已报废数量会退回可处理池（报废的料实物不会回来）。`,
      '报废冲销', { type: 'warning', confirmButtonText: '冲销', cancelButtonText: '取消' })
  } catch {
    return
  }
  try {
    await materialScrapApi.reverse(row.id)
    ElMessage.success('已冲销')
    await openDetail({ id: scrapForm.issueId || detail.value?.header?.id })
  } catch (e: any) {
    ElMessage.error(e?.message || '冲销失败')
  }
}

function onOrderChange() {
  // 不自动灌行：BOM 建议必须由人点「按 BOM 生成明细」确认，避免覆盖手填内容
  suggestMeta.value = ''
  loadOutsourcedTasks()
}

/** 委外发料的工序下拉：只列本工单标记委外的任务（后端会再校验一遍） */
async function loadOutsourcedTasks() {
  outsourcedTasks.value = []
  if (!form.workOrderId) return
  try {
    const list = await workOrderApi.tasks(form.workOrderId) as unknown as any[]
    outsourcedTasks.value = (list || []).filter((t: any) => t.isOutsourced)
  } catch { outsourcedTasks.value = [] }
}

function onSceneChange() {
  if (form.issueScene !== 'SUBCONTRACT') {
    form.subcontractNo = ''
    form.lines.forEach((l: any) => { l.operationTaskId = null })
  } else {
    loadOutsourcedTasks()
  }
}

/** 按工单 BOM 生成领料明细：建议量由后端算，前端只做填充 */
async function fillFromBom() {
  if (!form.workOrderId) return ElMessage.warning('请先选择工单')
  suggestLoading.value = true
  try {
    const data: any = await workOrderApi.materialSuggest(String(form.workOrderId))
    if (data.message) {
      suggestMeta.value = ''
      ElMessage.warning(data.message)
      return
    }
    form.lines = (data.lines || []).map((l: any) => ({
      // ID 一律字符串：雪花 ID 超 JS 安全整数
      materialId: l.materialId == null ? '' : String(l.materialId),
      materialCode: l.materialCode,
      requiredQty: Number(l.suggestQty),
      issueQty: Number(l.suggestQty),
      batchId: null,
      serialNos: null,
      tracking: l.tracking || null,
      onHandQty: l.onHandQty == null ? null : Number(l.onHandQty),
      shortage: l.shortage == null ? null : Number(l.shortage)
    }))
    const shortageCount = (data.lines || []).filter((l: any) => l.shortage != null && Number(l.shortage) > 0).length
    suggestMeta.value = `BOM ${data.bomCode} ${data.bomVersion}（基准 ${data.baseQty}，工单 ${data.planQty}）`
      + (shortageCount ? `，${shortageCount} 项缺料` : '')
    if (shortageCount) {
      ElMessage.warning(`已按 BOM 生成 ${form.lines.length} 行，其中 ${shortageCount} 项库存不足`)
    } else {
      ElMessage.success(`已按 BOM 生成 ${form.lines.length} 行明细`)
    }
  } catch {
    /* 请求拦截器已统一提示 */
  } finally {
    suggestLoading.value = false
  }
}

function batchOptions(line: any): any[] {
  const mid = line.materialId ? String(line.materialId) : ''
  const view = mid ? availMap.value[mid] : null
  if (view && Array.isArray(view.candidates)) return view.candidates
  // 回退：还没拉到候选（或 ERP 未启用）时用批次列表页的数据，避免下拉一片空白
  const fallback = !line.materialCode
    ? batches.value
    : batches.value.filter((b: any) => b.materialCode === line.materialCode)
  return fallback.map((b: any) => ({
    batchId: b.id, batchNo: b.batchNo, remainingQty: b.remainingQty,
    source: b.source, stale: false, conflict: false
  }))
}

/**
 * 下拉文案：来源前缀 + 余量 + 快照/冲突/无桶标记。
 *
 * <p>{@code erpBucket=NO}（M123）要写明「ERP 无桶」：这类批次只存在于 MES 台账，
 * 选中后 ERP 按批号精确扣桶必报库存不足，所以下拉里直接 disable，别让人选了再失败。
 */
function batchLabel(b: any): string {
  const prefix = b.source === 'ERP' ? 'ERP · ' : ''
  const stale = b.stale ? '（上次同步值）' : ''
  const conflict = b.conflict ? ' ⚠与本地手工批次同名' : ''
  const noBucket = b.erpBucket === 'NO' ? ' ⛔ ERP 无桶，不可发料' : ''
  return `${prefix}${b.batchNo}（剩 ${b.remainingQty ?? '-'}）${stale}${conflict}${noBucket}`
}

/** 选批下拉下方的一行提示：三种空态各说一句话，别让用户以为「没批次＝不能发料」 */
function batchHint(line: any): string {
  const mid = line.materialId ? String(line.materialId) : ''
  const view = mid ? availMap.value[mid] : null
  if (!view) return ''
  if (view.stale) {
    return `ERP 暂不可达（${view.syncError || '连接失败'}），以下为上次同步结果，实际可用量以 ERP 为准`
  }
  if (view.noBatchManaged) {
    return '该物料在 ERP 没有真实批次（不按批次管理），可直接发料，ERP 按先进先出自动分配'
  }
  if (Array.isArray(view.candidates) && view.candidates.length === 0) {
    return '该物料在此仓没有可用批次'
  }
  return ''
}

/** 手动重拉：清掉该物料的候选缓存再打一次 ERP（页面上的「从 ERP 刷新」） */
async function refreshCandidates(line: any) {
  const mid = line.materialId ? String(line.materialId) : ''
  if (!mid) return
  delete availMap.value[mid]
  await loadCandidates(line)
}

/** 当前行选中的候选（用于判断要不要显示「认领」入口） */
function pickedCandidate(line: any): any {
  if (!line.batchId) return null
  return batchOptions(line).find((b: any) => String(b.batchId) === String(line.batchId)) || null
}

/**
 * 认领为 ERP 批次：M111 降级回写造的手工行批号正好是 ERP 批号，真机里同名冲突是常态，
 * 由人确认后把来源语义改过来，之后这个批次才走「余量不拦、以 ERP 为准」的路径。
 */
async function adoptErp(line: any) {
  const picked = pickedCandidate(line)
  if (!picked) return
  try {
    await batchApi.adoptErp(String(picked.batchId))
    ElMessage.success('已认领为 ERP 批次，可用量按 ERP 刷新')
    const mid = String(line.materialId)
    delete availMap.value[mid]
    await loadCandidates(line)
  } catch {
    /* 请求拦截器已统一提示 */
  }
}

function onBatchChange(line: any, id: string) {
  const hit = batchOptions(line).find((b: any) => String(b.batchId) === String(id))
  if (hit && !line.materialCode && hit.materialCode) line.materialCode = hit.materialCode
}

async function save() {
  if (!form.workOrderId) return ElMessage.warning('请选择工单')
  if (!form.lines.length) return ElMessage.warning('至少一行领料明细')
  if (form.issueScene === 'SUBCONTRACT') {
    if (!form.subcontractNo) return ElMessage.warning('委外发料必须填 ERP 委外单号')
    if (form.lines.some((l: any) => !l.operationTaskId)) return ElMessage.warning('委外发料的每一行都要选委外工序')
  }
  saving.value = true
  try {
    const payload = {
      workOrderId: form.workOrderId,
      remark: form.remark,
      issueScene: form.issueScene,
      subcontractNo: form.issueScene === 'SUBCONTRACT' ? form.subcontractNo : null,
      lines: form.lines.map((l: any) => ({
        // ID 一律按字符串传输：雪花 ID 超出 JS 安全整数，转 Number 会静默丢精度
        materialId: l.materialId ? String(l.materialId) : null,
        materialCode: l.materialCode || undefined,
        requiredQty: l.requiredQty == null ? null : l.requiredQty,
        issueQty: l.issueQty,
        batchId: l.batchId ? String(l.batchId) : null,
        serialNos: l.serialNos || null,
        operationTaskId: l.operationTaskId ? String(l.operationTaskId) : null
      }))
    }
    if (form.id) {
      await materialIssueApi.update(form.id, payload)
    } else {
      await materialIssueApi.create(payload)
    }
    ElMessage.success('已保存草稿')
    formVisible.value = false
    load(1)
  } catch { /* 请求拦截器已统一提示错误，这里只负责复位状态 */ 
  } finally {
    saving.value = false
  }
}

const actionText = {
  issue: '发料确认',
  cancel: '取消确认',
  reverse: '红冲确认'
}

async function act(row: any, action: 'issue' | 'cancel' | 'reverse') {
  const describe = {
    issue: `确认发料 ${row.docNo}？将扣减批次并推送到 ERP 出库，确认后不可修改。`,
    cancel: `取消领料单 ${row.docNo}？`,
    reverse: `确认红冲 ${row.docNo}？将回补批次并推送 ERP 反向入库，红冲后单据终态不可再发料。`
  } as Record<string, string>
  // 取消确认框是 reject，必须吞掉，否则冒成 unhandledrejection（pageerror）
  try {
    await ElMessageBox.confirm(describe[action], actionText[action], { type: 'warning' })
  } catch {
    return
  }
  actingId.value = row.id
  try {
    await (materialIssueApi as any)[action](row.id)
    ElMessage.success({ issue: '已发料', cancel: '已取消', reverse: '已红冲' }[action])
    load()
  } catch (e: any) {
    // 失败原因已由 request 拦截器统一提示；这里必须吞掉，否则变成 unhandledrejection
    if (!e?.message) ElMessage.error('操作失败')
  } finally {
    actingId.value = null
  }
}

function statusType(status: string) {
  return ({ DRAFT: 'info', ISSUED: 'success', CANCELED: 'danger', REVERSED: 'warning' } as any)[status] || 'info'
}

function statusLabel(status: string) {
  return statuses.find((s) => s.value === status)?.label || status
}

onMounted(() => {
  load(1)
  loadReturnReasons()
  loadScrapReasons()
})
</script>

<style scoped>
/* 选批候选的三种提示（M112）：来源标签、快照/冲突警示、空态说明 */
.batch-src {
  float: right;
  margin-left: 8px;
  padding: 0 4px;
  border-radius: 2px;
  font-size: 11px;
  line-height: 16px;
}
.src-erp {
  color: var(--el-color-success);
  border: 1px solid var(--el-color-success-light-5);
}
.src-manual {
  color: var(--el-color-warning);
  border: 1px solid var(--el-color-warning-light-5);
}
.batch-foot {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 2px;
}
.batch-hint {
  flex: 1;
  color: var(--el-color-warning);
  font-size: 12px;
  line-height: 1.4;
}

.cost-cell {
  line-height: 1.5;
}

.cost-sub {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.cost-missing {
  color: var(--el-text-color-placeholder);
}

.toolbar {
  display: flex;
  align-items: center;
  margin-bottom: 12px;
  flex-wrap: wrap;
}
.pager {
  margin-top: 12px;
  justify-content: flex-end;
}
.unit-tip {
  margin-left: 12px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.line-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 12px;
  flex-wrap: wrap;
}
.short-line {
  color: var(--el-color-danger);
}
.return-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin: 16px 0 8px;
  font-weight: 600;
}

.serial-toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}

.detail-table {
  margin-top: 12px;
}
</style>
