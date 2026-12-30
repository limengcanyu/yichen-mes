<template>
  <el-card>
    <div class="toolbar">
      <el-button type="primary" @click="openCreate">新建工单</el-button>
      <el-button @click="openCostGap" :loading="costGapLoading">成本收口</el-button>
      <el-select v-model="statusFilter" placeholder="状态筛选" clearable style="width: 150px; margin-left: 12px" @change="load(1)">
        <el-option v-for="s in statuses" :key="s.value" :label="s.label" :value="s.value" />
      </el-select>
    </div>

    <el-table :data="records" v-loading="loading" border>
      <el-table-column prop="docNo" label="工单号" min-width="170" />
      <el-table-column prop="sourceOrderNo" label="来源订单" min-width="120" />
      <el-table-column prop="planQty" label="计划数" width="90" align="right" />
      <el-table-column prop="producedQty" label="合格数" width="90" align="right" />
      <el-table-column prop="scrapQty" label="报废数" width="90" align="right" />
      <el-table-column label="层级" width="80">
        <template #default="{ row }">
          <el-tag v-if="row.bomLevel > 0" type="warning" size="small">L{{ row.bomLevel }}</el-tag>
          <span v-else>L0</span>
        </template>
      </el-table-column>
      <el-table-column prop="priority" label="优先级" width="80" align="right" />
      <el-table-column prop="status" label="状态" width="110">
        <template #default="{ row }">
          <el-tag :type="statusType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="计划时间" min-width="170">
        <template #default="{ row }">
          <div v-if="row.planStartTime || row.planEndTime" class="plan-time">
            <div>{{ fmtTime(row.planStartTime) || '—' }} 开工</div>
            <div class="sub">{{ fmtTime(row.planEndTime) || '—' }} 完工</div>
          </div>
          <span v-else>—</span>
        </template>
      </el-table-column>
      <el-table-column prop="createdTime" label="创建时间" min-width="160">
        <template #default="{ row }">{{ formatDateTime(row.createdTime) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="440" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openTasks(row)">工序</el-button>
          <el-button v-if="row.status === 'CREATED'" link type="primary" @click="act(row, 'schedule')">排程</el-button>
          <el-button v-if="row.status === 'SCHEDULED'" link type="primary" @click="openCheck(row)">齐套 / 下达</el-button>
          <el-button v-if="['CREATED', 'SCHEDULED'].includes(row.status)" link type="primary"
                     @click="explodeSub(row)">展开子工单</el-button>
          <el-button v-if="row.status === 'IN_PROGRESS'" link type="primary" @click="act(row, 'complete')">完工</el-button>
          <el-button v-if="row.status === 'COMPLETED'" link type="primary" @click="act(row, 'close')">关闭</el-button>
          <el-button v-if="['CREATED', 'SCHEDULED'].includes(row.status)" link type="danger" @click="act(row, 'cancel')">取消</el-button>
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

    <!-- 新建工单 -->
    <el-dialog v-model="formVisible" title="新建工单" width="520px">
      <el-form :model="form" label-width="110px">
        <el-form-item label="工艺路线" required>
          <el-select v-model="form.routingId" filterable placeholder="请选择工艺路线" style="width: 100%">
            <el-option v-for="r in routings" :key="r.id" :label="`${r.code} ${r.name}`" :value="r.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="计划数量" required>
          <el-input-number v-model="form.planQty" :min="0.0001" :precision="4" style="width: 100%" />
        </el-form-item>
        <el-form-item label="来源订单号">
          <el-input v-model="form.sourceOrderNo" placeholder="ERP 生产订单号（可空）" />
        </el-form-item>
        <el-form-item label="成品批次">
          <el-input v-model="form.productBatchNo" placeholder="可空，按追踪策略" />
        </el-form-item>
        <el-form-item label="优先级">
          <el-input-number v-model="form.priority" :min="1" :max="99" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">创建</el-button>
      </template>
    </el-dialog>

    <!-- 展开子工单结果 -->
    <el-dialog v-model="subVisible" title="展开子工单" width="720px">
      <template v-if="subResult">
        <el-descriptions :column="3" border size="small">
          <el-descriptions-item label="根工单">{{ subResult.rootDocNo }}</el-descriptions-item>
          <el-descriptions-item label="计划数量">{{ subResult.rootPlanQty }}</el-descriptions-item>
          <el-descriptions-item label="最大层级">L{{ subResult.maxLevel }}</el-descriptions-item>
        </el-descriptions>
        <div class="line-title">
          新建 {{ subResult.created.length }} / 复用 {{ subResult.reused.length }}
          / 更新 {{ subResult.updated.length }} / 跳过 {{ subResult.skipped.length }}
        </div>
        <el-table :data="subRows" border size="small" max-height="320">
          <el-table-column label="结果" width="80">
            <template #default="{ row }">
              <el-tag :type="subActionType(row.action)" size="small">{{ subActionLabel(row.action) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="bomLevel" label="层级" width="70">
            <template #default="{ row }">L{{ row.bomLevel }}</template>
          </el-table-column>
          <el-table-column prop="materialCode" label="半成品" min-width="120" show-overflow-tooltip />
          <el-table-column prop="planQty" label="计划数量" width="120" align="right" />
          <el-table-column prop="docNo" label="工单号" min-width="150" show-overflow-tooltip>
            <template #default="{ row }">{{ row.docNo || '-' }}</template>
          </el-table-column>
          <el-table-column prop="message" label="说明" min-width="200" show-overflow-tooltip>
            <template #default="{ row }">{{ row.message || '' }}</template>
          </el-table-column>
        </el-table>
        <div class="hint" v-if="subResult.notes?.length">
          <div v-for="(n, i) in subResult.notes" :key="i">{{ n }}</div>
        </div>
      </template>
      <template #footer>
        <el-button @click="subVisible = false">关闭</el-button>
        <el-button type="primary" :loading="subLoading" @click="explodeSub(subOrderFor, true)">按当前数量重算</el-button>
      </template>
    </el-dialog>

    <!-- 工序任务抽屉 -->
    <el-drawer v-model="taskDrawer" :title="`工序任务 - ${currentOrder?.docNo || ''}`" size="60%">
      <!-- M66：完工了但成品没进 ERP 库存（序列号或成本被拒）必须显眼，否则售后追溯从这里断掉 -->
      <div v-if="inboundPending" class="drawer-tip">
        <el-alert type="warning" :closable="false" show-icon
          title="完工入库未完成（序列号或成本可能被 ERP 拒绝）"
          description="工单保持「已完工」不回滚；请到 Outbox 运维页查看 WO_COMPLETED 事件并人工重投。" />
      </div>
      <div v-if="currentStatus === 'RELEASED' || currentStatus === 'IN_PROGRESS'" class="drawer-tip">
        <el-alert type="info" :closable="false"
          text="首个工序开工后工单进入执行中；每道工序报工完成后才能派工下一道。" />
      </div>
      <el-table :data="tasks" border v-loading="taskLoading">
        <el-table-column prop="seq" label="序号" width="70" align="center" />
        <el-table-column prop="operationName" label="工序" min-width="120" show-overflow-tooltip>
          <template #default="{ row }">{{ operationName(row) }}</template>
        </el-table-column>
        <el-table-column prop="status" label="状态" width="100">
          <template #default="{ row }">
            <el-tag :type="taskStatusType(row.status)" size="small">{{ taskStatusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="planQty" label="计划" width="80" align="right" />
        <el-table-column prop="qualifiedQty" label="合格" width="80" align="right" />
        <el-table-column prop="scrapQty" label="报废" width="80" align="right" />
        <el-table-column label="操作" width="230" fixed="right">
          <template #default="{ row }">
            <el-button v-if="row.status === 'PENDING'" link type="primary" @click="taskAct(row, 'dispatch')">派工</el-button>
            <el-button v-if="row.status === 'DISPATCHED'" link type="primary" @click="taskAct(row, 'start')">开工</el-button>
            <el-button v-if="row.status === 'IN_PROGRESS'" link type="primary" @click="openReport(row)">报工</el-button>
            <el-button v-if="row.status === 'IN_PROGRESS'" link type="primary" @click="taskAct(row, 'complete')">完工</el-button>
          </template>
        </el-table-column>
      </el-table>
      <div class="subcontract-box">
        <el-divider content-position="left">委外工序下发（ERP 委外加工单）</el-divider>
        <div class="variance-tip">
          <span>下发只建 ERP 委外单：不动库存、不记账；发料在领料单里选「委外发料」场景，走 ERP 委外发料接口（只记一次成本）</span>
          <span class="tip-sub">组件取 BOM 中挂在该工序的用料行；该工序没有用料行时生成纯加工费委外单（不拦）</span>
        </div>
        <div class="subcontract-actions">
          <el-button type="primary" size="small" :loading="dispatching" @click="doDispatch">下发委外</el-button>
          <span v-if="!subcontracts.length" class="tip-sub">本工单没有标记委外的工序</span>
        </div>
        <el-table v-if="subcontracts.length" :data="subcontracts" border size="small">
          <el-table-column prop="operationSeq" label="序" width="50" align="center" />
          <el-table-column prop="operationName" label="工序" min-width="100" show-overflow-tooltip />
          <el-table-column prop="supplierName" label="外协厂" min-width="100" show-overflow-tooltip />
          <el-table-column prop="qty" label="数量" width="70" align="right" />
          <el-table-column prop="processingAmount" label="加工费" width="88" align="right">
            <template #default="{ row }">¥{{ money(row.processingAmount) }}</template>
          </el-table-column>
          <el-table-column prop="erpBizNo" label="ERP 委外单" width="140" show-overflow-tooltip />
          <el-table-column label="已收/待收" width="100" align="right">
            <template #default="{ row }">
              <span v-if="row.pendingQty === null || row.pendingQty === undefined" class="tip-sub">—</span>
              <span v-else>{{ row.receivedQty ?? 0 }}/{{ row.pendingQty }}</span>
            </template>
          </el-table-column>
          <el-table-column prop="status" label="状态" width="80">
            <template #default="{ row }">
              <el-tooltip v-if="row.errorMsg" :content="row.errorMsg" placement="top">
                <el-tag :type="row.status === 'SENT' ? 'success' : row.status === 'FAILED' ? 'danger' : 'info'"
                        size="small">{{ subcontractStatusLabel(row.status) }}</el-tag>
              </el-tooltip>
              <el-tag v-else :type="row.status === 'SENT' ? 'success' : row.status === 'FAILED' ? 'danger' : 'info'"
                      size="small">{{ subcontractStatusLabel(row.status) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="组件待发（ERP）" min-width="160">
            <template #default="{ row }">
              <span v-if="!(row.components || []).length" class="tip-sub">无组件</span>
              <span v-else class="component-chips">
                <el-tag v-for="c in row.components" :key="c.materialId" size="small"
                        :type="Number(c.pendingQty) > 0 ? 'warning' : 'success'">
                  {{ c.materialCode || c.materialId }} 待发 {{ c.pendingQty }}<template
                    v-if="c.returnableQty != null"> · 可退 {{ num(c.returnableQty) }}</template><template
                    v-if="c.issuedAmount != null"> · 已发 ¥{{ money(c.issuedAmount) }}</template>
                </el-tag>
              </span>
            </template>
          </el-table-column>
          <el-table-column label="已退（组件）" width="76" align="right">
            <template #default="{ row }">
              <span v-if="returnedTotal(row) == null" class="tip-sub">—</span>
              <span v-else>{{ returnedTotal(row) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="收货" width="90" align="center">
            <template #default="{ row }">
              <el-button v-if="row.status === 'SENT' && Number(row.pendingQty) > 0" link type="primary"
                         @click="openReceipt(row)">收货</el-button>
              <span v-else class="tip-sub">—</span>
            </template>
          </el-table-column>
        </el-table>

        <el-divider content-position="left">委外收货台账（ERP 入库为准）</el-divider>
        <div class="variance-tip">
          <span>收货即调 ERP 委外收货：成品入库 + 凭证（1405/1408/2202）+ 加工费应付都在 ERP</span>
          <span class="tip-sub">金额取 ERP 回执；生产完工时 MES 只入「产出 − 委外已收」那部分，整单委外不再重复入库</span>
        </div>
        <el-table v-if="receipts.length" :data="receipts" border size="small">
          <el-table-column prop="seqNo" label="次" width="50" align="center" />
          <el-table-column prop="receiptDate" label="收货日" width="100" />
          <el-table-column prop="operationSeq" label="序" width="50" align="center" />
          <el-table-column prop="quantity" label="数量" width="70" align="right" />
          <el-table-column label="料钱" width="90" align="right">
            <template #default="{ row }">¥{{ money(row.componentCostAmount) }}</template>
          </el-table-column>
          <el-table-column label="加工费" width="90" align="right">
            <template #default="{ row }">¥{{ money(row.processingAmount) }}</template>
          </el-table-column>
          <el-table-column label="入库成本" width="100" align="right">
            <template #default="{ row }">¥{{ money(row.totalAmount) }}</template>
          </el-table-column>
          <el-table-column prop="erpReceiptNo" label="ERP 收货单" min-width="140" show-overflow-tooltip />
        </el-table>
      </div>

      <div class="variance-box">
        <el-divider content-position="left">用料差异（BOM 标准需求 vs 实耗 = 已发 − 已退）</el-divider>
        <div class="variance-tip">
          <span v-if="variance && variance.bomCode">BOM {{ variance.bomCode }} / {{ variance.bomVersion }}</span>
          <span v-else>工单没有 BOM，只列实际领料</span>
          <span class="tip-sub">差异为负 = 少耗（负差异）；退料释放倒冲额度、不改净耗口径；报废（M20）只记账，不减净耗、不回补批次</span>
        </div>
        <div class="cost-summary">
          <template v-if="variance?.costed">
            <span>净耗成本 <b>¥{{ money(variance?.totalNetCost) }}</b></span>
            <span class="cost-sep">·</span>
            <span>差异金额（估算）<b :class="Number(variance?.totalVarianceCost) > 0 ? 'cost-over' : ''">
              {{ signedMoney(variance?.totalVarianceCost) }}</b></span>
            <span class="cost-sep">·</span>
            <span>报废损失（估算）<b>¥{{ money(variance?.totalScrappedCost) }}</b></span>
            <span class="cost-note">金额由 ERP 过账回传；<b>净耗成本即完工入库成本</b>（M22 起产成品按这张工单的净耗金额定价）；差异与报废金额是按行单位成本折算的估算值</span>
          </template>
          <span v-else class="cost-missing">成本未回填（本单在成本回读上线前发料）</span>
        </div>
        <!-- M22-B：成品入库成本是否已按材料成本落定 -->
        <div class="finished-cost">
          <template v-if="currentOrder?.finishedCostAmount != null">
            <el-tag type="success" size="small">成品成本已归集</el-tag>
            <span>
              入库成本 <b>¥{{ money(currentOrder.finishedCostAmount) }}</b>
              <span v-if="currentOrder.finishedInboundNo" class="tip-sub">（{{ currentOrder.finishedInboundNo }}）</span>
            </span>
            <!-- M22-C-1：人工成本已含在入库成本里，单列出来便于核对（工时不填则为空） -->
            <span v-if="currentOrder.laborCostAmount != null" class="tip-sub">
              其中人工 <b>¥{{ money(currentOrder.laborCostAmount) }}</b>
              <template v-if="currentOrder.laborMinutes != null">（{{ currentOrder.laborMinutes }} 分钟）</template>
            </span>
            <!-- M22-C-2：制造费用 = 人工 × 附加率；未配置附加率时不显示（不是「0 元费用」，是「没摊」） -->
            <span v-if="currentOrder.overheadCostAmount != null" class="tip-sub">
              其中制造费用 <b>¥{{ money(currentOrder.overheadCostAmount) }}</b>
            </span>
          </template>
          <template v-else-if="currentStatus === 'COMPLETED'">
            <el-tag type="warning" size="small">成品按默认价暂估入库</el-tag>
            <span class="tip-sub">领料成本与工时补齐后可重估，把成品金额纠正到这张工单的实际材料 + 人工 + 制造费用成本</span>
            <el-button link type="primary" :loading="revaluing" @click="doRevalue">按工单成本重估</el-button>
          </template>
        </div>
        <div v-if="(variance?.returnedByReason || []).length" class="reason-summary">
          <span>退料按原因：</span>
          <el-tag v-for="r in variance.returnedByReason" :key="r.reason" size="small"
                  :type="r.reason === 'MATERIAL_DEFECT' ? 'danger' : 'info'" class="reason-tag">
            {{ r.reasonLabel }} {{ r.qty }}
          </el-tag>
        </div>
        <div v-if="(variance?.scrappedByReason || []).length" class="reason-summary">
          <span>报废按原因：</span>
          <el-tag v-for="r in variance.scrappedByReason" :key="r.reason" size="small" type="danger" class="reason-tag">
            {{ r.reasonLabel }} {{ r.qty }}
          </el-tag>
        </div>
        <el-table :data="variance?.lines || []" border size="small" v-loading="varianceLoading">
          <el-table-column prop="materialCode" label="物料" min-width="140">
            <template #default="{ row }">
              {{ row.materialCode || row.materialId }}
              <el-tag v-if="row.backflush" type="warning" size="small">倒冲</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="标准需求" width="110" align="right">
            <template #default="{ row }">{{ row.demandQty }}</template>
          </el-table-column>
          <el-table-column label="已领" width="100" align="right">
            <template #default="{ row }">{{ row.issuedQty }}</template>
          </el-table-column>
          <el-table-column label="已退" width="100" align="right">
            <template #default="{ row }">
              <el-tooltip v-if="(row.returnedByReason || []).length" placement="top">
                <template #content>
                  <div v-for="r in row.returnedByReason" :key="r.reason">{{ r.reasonLabel }} {{ r.qty }}</div>
                </template>
                <span class="reason-cell">{{ row.returnedQty }}</span>
              </el-tooltip>
              <span v-else>{{ row.returnedQty }}</span>
            </template>
          </el-table-column>
          <el-table-column label="净耗" width="100" align="right">
            <template #default="{ row }">{{ row.netQty }}</template>
          </el-table-column>
          <el-table-column label="已报废" width="110" align="right">
            <template #default="{ row }">
              <el-tooltip v-if="(row.scrappedByReason || []).length" placement="top">
                <template #content>
                  <div v-for="r in row.scrappedByReason" :key="r.reason">{{ r.reasonLabel }} {{ r.qty }}</div>
                  <div class="tooltip-note">报废只记账：不减净耗、不回补批次</div>
                </template>
                <span class="reason-cell">{{ row.scrappedQty }}</span>
              </el-tooltip>
              <span v-else>{{ row.scrappedQty ?? 0 }}</span>
            </template>
          </el-table-column>
          <el-table-column label="净耗成本" width="110" align="right">
            <template #default="{ row }">
              <span v-if="row.unitCost != null">{{ money(row.netCostAmount) }}</span>
              <span v-else class="cost-missing">未回填</span>
            </template>
          </el-table-column>
          <el-table-column label="差异" width="110">
            <template #default="{ row }">
              <el-tag :type="row.verdict === 'OVER' ? 'danger' : row.verdict === 'UNDER' ? 'success' : 'info'" size="small">
                {{ row.verdict === 'MATCH' ? '相符' : row.variance }}
              </el-tag>
              <div v-if="row.varianceCostAmount != null && row.verdict !== 'MATCH'" class="cost-sub">
                {{ signedMoney(row.varianceCostAmount) }}
              </div>
            </template>
          </el-table-column>
        </el-table>
        <el-table v-if="(variance?.extraLines || []).length" :data="variance?.extraLines || []" border size="small" class="mt12">
          <el-table-column label="计划外领料（BOM 里没有）" min-width="160">
            <template #default="{ row }">{{ row.materialCode || row.materialId }}</template>
          </el-table-column>
          <el-table-column label="已领" width="110" align="right">
            <template #default="{ row }">{{ row.issuedQty }}</template>
          </el-table-column>
          <el-table-column label="已退" width="110" align="right">
            <template #default="{ row }">{{ row.returnedQty }}</template>
          </el-table-column>
          <el-table-column label="净耗" width="110" align="right">
            <template #default="{ row }">{{ row.netQty }}</template>
          </el-table-column>
          <el-table-column label="已报废" width="110" align="right">
            <template #default="{ row }">{{ row.scrappedQty ?? 0 }}</template>
          </el-table-column>
          <el-table-column label="净耗成本" width="110" align="right">
            <template #default="{ row }">
              <span v-if="Number(row.issuedCostAmount ?? 0) > 0">{{ money(row.netCostAmount) }}</span>
              <span v-else class="cost-missing">未回填</span>
            </template>
          </el-table-column>
        </el-table>
      </div>

      <div class="backflush-box">
        <el-divider content-position="left">倒冲记录（末工序报工后按 BOM 自动扣料）</el-divider>
        <el-alert v-if="backflushGaps.length" type="warning" :closable="false" show-icon class="gap-alert">
          <template #title>
            未清倒冲缺口：{{ gapText }}
            <el-button link type="warning" :loading="gapSupplementing" @click="supplementGap">补领缺口</el-button>
          </template>
          缺口按「BOM 标准需求 − 净投料（已领 − 已退）」算，不补就完工会被拦。
        </el-alert>
        <el-table :data="backflushRecords" border size="small" v-loading="backflushLoading">
          <el-table-column prop="docNo" label="倒冲流水" min-width="150" show-overflow-tooltip />
          <el-table-column prop="issueDocNo" label="生成领料单" min-width="160" show-overflow-tooltip>
            <template #default="{ row }">{{ row.issueDocNo || '-' }}</template>
          </el-table-column>
          <el-table-column prop="status" label="结果" width="100">
            <template #default="{ row }">
              <el-tag :type="row.status === 'DONE' ? 'success' : row.status === 'PARTIAL' ? 'warning' : 'danger'" size="small">
                {{ row.status === 'DONE' ? '已扣料' : row.status === 'PARTIAL' ? '部分扣料' : '失败' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="补领量" width="100" align="right">
            <template #default="{ row }">{{ row.supplementedQty || '-' }}</template>
          </el-table-column>
          <el-table-column label="已扣" width="90" align="right">
            <template #default="{ row }">{{ row.issuedQty ?? '-' }}</template>
          </el-table-column>
          <el-table-column label="已退" width="90" align="right">
            <template #default="{ row }">{{ row.returnedQty ?? '-' }}</template>
          </el-table-column>
          <el-table-column label="净耗" width="90" align="right">
            <template #default="{ row }">{{ row.netQty ?? '-' }}</template>
          </el-table-column>
          <el-table-column prop="message" label="说明" min-width="260" show-overflow-tooltip>
            <template #default="{ row }">{{ row.message || '-' }}</template>
          </el-table-column>
          <el-table-column label="操作" width="150">
            <template #default="{ row }">
              <el-button v-if="row.status === 'FAILED'" link type="primary"
                :loading="backflushRetrying === row.id" @click="retryBackflush(row)">补倒冲</el-button>
              <el-button v-else-if="row.status === 'PARTIAL'" link type="warning"
                :loading="backflushRetrying === row.id" @click="supplementBackflush(row)">补领</el-button>
              <span v-else>-</span>
            </template>
          </el-table-column>
        </el-table>
      </div>

      <div class="exception-box">
        <el-divider content-position="left">异常事件</el-divider>
        <el-form :inline="true" :model="exceptionForm">
          <el-form-item label="类型">
            <el-select v-model="exceptionForm.type" style="width: 140px">
              <el-option label="物料短缺" value="MATERIAL_SHORTAGE" />
              <el-option label="设备故障" value="EQUIPMENT_DOWN" />
              <el-option label="质量问题" value="QUALITY_ISSUE" />
              <el-option label="其他" value="OTHER" />
            </el-select>
          </el-form-item>
          <el-form-item label="描述">
            <el-input v-model="exceptionForm.description" placeholder="异常描述" style="width: 180px" />
          </el-form-item>
          <el-form-item>
            <el-button type="warning" @click="createException">登记并挂起</el-button>
          </el-form-item>
        </el-form>
        <div v-if="currentStatus === 'ON_HOLD'" class="hold-tip">
          <span>工单已挂起，关闭异常后可恢复：</span>
          <el-input v-model="resolution" placeholder="处理结果" style="width: 200px" />
          <el-button type="success" @click="resolveAndResume">关闭异常并恢复</el-button>
        </div>
      </div>

      <div class="serial-box">
        <el-divider content-position="left">
          序列号（{{ serialInfo?.serialNos?.length || 0 }} 个）
        </el-divider>
        <div v-if="!(serialInfo?.serialNos || []).length" class="cost-missing">
          {{ serialInfo?.required ? `未申报（本单需 ${serialInfo?.expectedQty} 个号）` : '本物料不按序列号管理' }}
        </div>
        <div v-else class="serial-chips">
          <el-tag v-for="item in serialInfo.serialNos" :key="item.serialNo" size="small" class="serial-chip">
            {{ item.serialNo }}
          </el-tag>
        </div>
        <div v-if="serialInfo?.serialNos?.length" class="tip-sub">
          序列号档案与流向（卖给谁、退过没）在 ERP「序列号追溯」页查；MES 只记「哪张工单产的」。
        </div>
      </div>
    </el-drawer>

    <!-- 完工采号（M66）：只对 tracking=SERIAL 的产出物料弹 -->
    <el-dialog v-model="serialVisible" title="序列号采集" width="560px" @closed="serialText = ''">
      <SerialNosInput ref="serialInputRef" v-model="serialText" :expected-qty="serialExpected" />
      <template #footer>
        <el-button @click="serialVisible = false">取消</el-button>
        <el-button type="primary" @click="submitSerialComplete">确定并完工</el-button>
      </template>
    </el-dialog>

    <!-- 报工 -->
    <el-dialog v-model="reportVisible" title="工序报工" width="460px">
      <el-form :model="reportForm" label-width="110px">
        <el-form-item label="合格数量" required>
          <el-input-number v-model="reportForm.qualifiedQty" :min="0" :precision="4" style="width: 100%" />
        </el-form-item>
        <el-form-item label="报废数量">
          <el-input-number v-model="reportForm.scrapQty" :min="0" :precision="4" style="width: 100%" />
        </el-form-item>
        <el-form-item label="工时(分钟)">
          <el-input-number v-model="reportForm.workMinutes" :min="0" />
        </el-form-item>
        <el-form-item label="幂等键">
          <el-input v-model="reportForm.clientRef" placeholder="可选，防重复提交" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="reportVisible = false">取消</el-button>
        <el-button type="primary" @click="submitReport">提交报工</el-button>
      </template>
    </el-dialog>

    <!-- M120 委外收货 -->
    <el-dialog v-model="receiptVisible" title="委外收货（调 ERP 收货入库）" width="480px">
      <el-form :model="receiptForm" label-width="110px">
        <el-form-item label="委外工序">
          <span>{{ receiptForm.operationSeq }} · {{ receiptForm.supplierName }}</span>
        </el-form-item>
        <el-form-item label="待收数量">
          <span class="tip-sub">{{ receiptForm.pendingQty }}</span>
        </el-form-item>
        <el-form-item label="本次收货" required>
          <el-input-number v-model="receiptForm.quantity" :min="0" :max="Number(receiptForm.pendingQty)"
                           :precision="4" style="width: 100%" />
        </el-form-item>
        <el-form-item label="收货日期">
          <el-date-picker v-model="receiptForm.receiptDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="批次号">
          <el-input v-model="receiptForm.batchNo" placeholder="可选，空则按 ERP 默认" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="receiptVisible = false">取消</el-button>
        <el-button type="primary" :loading="receiving" @click="submitReceipt">确认收货</el-button>
      </template>
    </el-dialog>

    <!-- 齐套检查 / 下达 -->
    <el-dialog v-model="checkVisible" :title="`齐套检查 - ${currentCheck?.docNo || ''}`" width="720px">
      <div v-loading="checkLoading">
        <el-alert v-if="checkData?.message" :title="checkData.message" type="info" :closable="false" show-icon />
        <div v-else-if="checkData" class="check-summary">
          <el-tag :type="checkData.ready ? 'success' : 'danger'" size="small">
            {{ checkData.ready ? '齐套，可下达' : '缺料，不建议下达' }}
          </el-tag>
          <span v-if="checkData.bomCode" class="check-meta">BOM {{ checkData.bomCode }} {{ checkData.bomVersion }}</span>
          <span v-if="checkData.unknownCount" class="check-meta warn">
            {{ checkData.unknownCount }} 项库存未知（不视为缺料）
          </span>
        </div>
        <el-table :data="checkData?.lines || []" border size="small" class="check-table">
          <el-table-column prop="materialCode" label="物料编码" width="130" show-overflow-tooltip />
          <el-table-column prop="materialName" label="物料名称" min-width="160" show-overflow-tooltip />
          <el-table-column prop="requiredQty" label="需求" width="110" align="right" />
          <el-table-column label="ERP 结存" width="120" align="right">
            <template #default="{ row }">
              <span v-if="row.onHandQty != null">{{ row.onHandQty }}</span>
              <span v-else class="check-meta">库存未知</span>
            </template>
          </el-table-column>
          <el-table-column label="缺口" width="110" align="right">
            <template #default="{ row }">
              <span :class="shortageClass(row)">{{ row.shortage == null ? '-' : row.shortage }}</span>
            </template>
          </el-table-column>
        </el-table>
      </div>
      <template #footer>
        <el-button @click="checkVisible = false">取消</el-button>
        <el-button v-if="checkData && !checkData.ready" type="danger" plain
          @click="releaseFromCheck(true)">强制下达</el-button>
        <el-button v-else type="primary" :disabled="checkLoading" @click="releaseFromCheck(false)">下达</el-button>
      </template>
    </el-dialog>

    <!-- M125 完工成本收口：ERP 完工入库没拆出材料/人工/费用的历史工单，批量补一次重估 -->
    <el-dialog v-model="costGapVisible" title="完工成本收口" width="880px">
      <div class="cost-gap-head">
        <span v-if="costGapResult" class="tip-sub">
          本次扫描 <b>{{ costGapResult.scanned }}</b> 张：重估 <b>{{ costGapResult.revalued }}</b>、跳过
          <b>{{ costGapResult.skipped }}</b>、失败 <b>{{ costGapResult.failed }}</b>；
          ERP 缺分项行 <b>{{ costGapResult.unsplitBefore }}</b> 行 / ¥{{ money(costGapResult.unsplitAmountBefore) }}
          → <b>{{ costGapResult.unsplitAfter }}</b> 行 / ¥{{ money(costGapResult.unsplitAmountAfter) }}
        </span>
        <span v-else-if="costGapPlan" class="tip-sub">
          计划：将重估 <b>{{ costGapPlan.revalued }}</b> 张、跳过 <b>{{ costGapPlan.skipped }}</b> 张；ERP 缺分项
          <b>{{ costGapPlan.unsplitBefore }}</b> 行 / ¥{{ money(costGapPlan.unsplitAmountBefore) }}。
          <span class="plan-tip">下面只是预演，点「确认执行」才会真正推 ERP。</span>
        </span>
        <span v-else class="tip-sub">
          只处理「已完工、且 ERP 完工入库缺材料分项」的工单。成本算不齐（有领料行未定价 / 净额为 0）的会跳过并给出原因，
          不会发出半截金额。
        </span>
      </div>
      <el-table :data="(costGapResult || costGapPlan)?.rows || []" border size="small" max-height="360">
        <el-table-column prop="docNo" label="工单号" min-width="150" show-overflow-tooltip />
        <el-table-column label="动作" width="88">
          <template #default="{ row }">
            <el-tag size="small" :type="row.action === 'REVALUE' ? 'success' : row.action === 'FAIL' ? 'danger' : 'info'">
              {{ row.action === 'REVALUE' ? '重估' : row.action === 'FAIL' ? '失败' : '跳过' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="归集成本" width="108" align="right">
          <template #default="{ row }">{{ row.amount == null ? '-' : money(row.amount) }}</template>
        </el-table-column>
        <el-table-column label="已入账" width="108" align="right">
          <template #default="{ row }">{{ row.finishedCostAmount == null ? '-' : money(row.finishedCostAmount) }}</template>
        </el-table-column>
        <el-table-column label="缺分项" width="86" align="right">
          <template #default="{ row }">{{ row.unsplitCount ?? 0 }}</template>
        </el-table-column>
        <el-table-column label="说明" min-width="230" show-overflow-tooltip>
          <template #default="{ row }">{{ row.reason || (row.action === 'REVALUE' ? '将推一次重估' : '') }}</template>
        </el-table-column>
      </el-table>
      <template #footer>
        <el-button @click="costGapVisible = false">关闭</el-button>
        <el-button @click="openCostGap" :loading="costGapLoading">重新预演</el-button>
        <el-button type="primary" :loading="costGapRunning" :disabled="Number(costGapPlan?.revalued || 0) === 0"
          @click="runCostGap">确认执行</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { formatDateTime } from '@/utils/datetime'
import { ElMessage, ElMessageBox } from 'element-plus'
import { workOrderApi, taskApi, exceptionApi } from '@/api/execution'
import { routingApi, operationApi } from '@/api/base'
import SerialNosInput from '@/components/SerialNosInput.vue'

/** 金额（千分位两位）：只在成本已回填时展示，历史单显示"未回填"而不是 ¥0.00 */
const money = (value: number | string | null | undefined) =>
  Number(value ?? 0).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })

/** 带符号金额：负数写成 -¥6.40 而不是 ¥-6.40（会计写法） */
const signedMoney = (value: number | string | null | undefined) => {
  const n = Number(value ?? 0)
  return (n < 0 ? '-¥' : '¥') + money(Math.abs(n))
}

/** 数量（去尾零）：3.6000 显示成 3.6，10.0000 显示成 10 */
const num = (value: number | string | null | undefined) =>
  Number(value ?? 0).toFixed(4).replace(/\.?0+$/, '') || '0'

/**
 * 委外区「已退」列：组件已退合计（M121）。
 * 真值在 ERP（组件行的 returnedQty）；ERP 读不到时回落到台账镜像 returnedQty，都为 null 才显示「—」。
 */
const returnedTotal = (row: any): string | null => {
  const components = row.components || []
  if (components.length) {
    const sum = components.reduce((acc: number, c: any) => acc + Number(c.returnedQty ?? 0), 0)
    return num(sum)
  }
  return row.returnedQty == null ? null : num(row.returnedQty)
}

interface Row { id: string; docNo: string; status: string; planQty: number; producedQty: number; [key: string]: any }

const statuses = [
  { value: 'CREATED', label: '已创建' }, { value: 'SCHEDULED', label: '已排程' },
  { value: 'RELEASED', label: '已下达' }, { value: 'IN_PROGRESS', label: '执行中' },
  { value: 'ON_HOLD', label: '已挂起' }, { value: 'COMPLETED', label: '已完工' },
  { value: 'CLOSED', label: '已关闭' }, { value: 'CANCELED', label: '已取消' }
]

const records = ref<Row[]>([])
const total = ref(0)
const pageNum = ref(1)
const pageSize = 20
const loading = ref(false)
const statusFilter = ref('')

const formVisible = ref(false)
const saving = ref(false)
const form = reactive<Record<string, any>>({ routingId: null, planQty: 1, sourceOrderNo: '', productBatchNo: '', priority: 5 })
const routings = ref<any[]>([])

const taskDrawer = ref(false)
const taskLoading = ref(false)
const currentOrder = ref<Row | null>(null)
const revaluing = ref(false)
// M125 完工成本收口：先 dryRun 出计划，用户看清「哪些要重估 / 哪些算不齐」再执行
const costGapVisible = ref(false)
const costGapLoading = ref(false)
const costGapRunning = ref(false)
const costGapPlan = ref<any | null>(null)
const costGapResult = ref<any | null>(null)
const tasks = ref<any[]>([])
const subcontracts = ref<any[]>([])
const dispatching = ref(false)
// M120 委外收货：台账倒序展示；表单只填数量/日期/批次，金额由 ERP 回执决定
const receipts = ref<any[]>([])
const receiptVisible = ref(false)
const receiving = ref(false)
const receiptForm = reactive<any>({
  dispatchId: '', operationSeq: '', supplierName: '', pendingQty: 0, quantity: 0, receiptDate: '', batchNo: ''
})
const variance = ref<any>(null)
const varianceLoading = ref(false)
const backflushRecords = ref<any[]>([])
const backflushGaps = ref<any[]>([])
const gapSupplementing = ref(false)
const backflushLoading = ref(false)
const backflushRetrying = ref<string | null>(null)
const operations = ref<any[]>([])
const exceptionForm = reactive({ type: 'EQUIPMENT_DOWN', description: '' })
const resolution = ref('')
const currentExceptionId = ref<string | null>(null)

const subVisible = ref(false)
const subLoading = ref(false)
const subResult = ref<any>(null)
const subOrderFor = ref<Row | null>(null)
const subRows = computed(() => {
  const r = subResult.value
  if (!r) return []
  const rows: any[] = []
  ;['created', 'reused', 'updated'].forEach(k => (r[k] || []).forEach((i: any) => rows.push({ ...i, action: i.action || k })))
  ;(r.skipped || []).forEach((i: any) => rows.push({ ...i, action: 'skipped', planQty: '-' }))
  return rows
})
const subActionLabel = (a: string) => ({
  created: '新建', reused: '已存在', updated: '已更新', skipped: '跳过'
}[a] || a)
const subActionType = (a: string) => ({
  created: 'success', reused: 'info', updated: 'warning', skipped: 'danger'
}[a] || 'info') as any

// M66 完工采号
const serialVisible = ref(false)
const serialText = ref('')
const serialExpected = ref(0)
const serialRow = ref<Row | null>(null)
const serialInputRef = ref<any>(null)
const serialInfo = ref<any>(null)
const pendingSerialNos = ref('')

const checkVisible = ref(false)
const checkLoading = ref(false)
const checkData = ref<any>(null)
const currentCheck = ref<Row | null>(null)

const reportVisible = ref(false)
const reportTaskId = ref<string | null>(null)
const reportForm = reactive({ qualifiedQty: 0, scrapQty: 0, workMinutes: 0, clientRef: '' })

const currentStatus = computed(() => currentOrder.value?.status || '')

/** 完工了但 ERP 没收到成品：入库回写单号为空即视为没落库（设计 D6，工单不回滚，靠 Outbox 重投） */
const inboundPending = computed(() => {
  const row = currentOrder.value
  return !!row && row.status === 'COMPLETED'
    && Number(row.producedQty ?? 0) > 0
    && !row.finishedInboundNo
})

const statusLabel = (s: string) => statuses.find(x => x.value === s)?.label || s
const statusType = (s: string) => ({
  CREATED: 'info', SCHEDULED: 'info', RELEASED: 'warning', IN_PROGRESS: 'primary',
  ON_HOLD: 'danger', COMPLETED: 'success', CLOSED: 'success', CANCELED: 'info'
}[s] || 'info') as any
const taskStatusLabel = (s: string) => ({
  PENDING: '待派工', DISPATCHED: '已派工', IN_PROGRESS: '执行中', PAUSED: '暂停',
  COMPLETED: '已完工', CANCELED: '已取消'
}[s] || s)
const taskStatusType = (s: string) => ({
  PENDING: 'info', DISPATCHED: 'warning', IN_PROGRESS: 'primary',
  COMPLETED: 'success', PAUSED: 'danger', CANCELED: 'info'
}[s] || 'info') as any

/** 计划时间紧凑显示：排程回写的是带 T 的 ISO 串，列表里只留到分钟 */
function fmtTime(value?: string) {
  return value ? String(value).replace('T', ' ').slice(0, 16) : ''
}

async function load(page = 1) {
  pageNum.value = page
  loading.value = true
  try {
    const data: any = await workOrderApi.list({
      pageNum: pageNum.value, pageSize, ...(statusFilter.value ? { status: statusFilter.value } : {})
    })
    records.value = data.records
    total.value = Number(data.total)
  } catch { /* 请求拦截器已统一提示错误，这里只负责复位状态 */ 
  } finally {
    loading.value = false
  }
}

function openCreate() {
  Object.assign(form, { routingId: null, planQty: 1, sourceOrderNo: '', productBatchNo: '', priority: 5 })
  formVisible.value = true
}

async function save() {
  if (!form.routingId || !form.planQty) {
    ElMessage.warning('工艺路线和计划数量必填')
    return
  }
  saving.value = true
  try {
    await workOrderApi.create({ ...form })
    ElMessage.success('工单已创建')
    formVisible.value = false
    await load(pageNum.value)
  } finally {
    saving.value = false
  }
}

async function act(row: Row, action: string) {
  // 完工要先知道「这件是不是按序列号管理」——是的话得先采号
  if (action === 'complete') {
    await openComplete(row)
    return
  }
  const labels: Record<string, string> = {
    schedule: '排程', release: '下达', complete: '完工', close: '关闭', cancel: '取消'
  }
  // 确认框取消是 reject，业务错误也可能抛，统一吞掉：提示由拦截器负责
  try {
    await ElMessageBox.confirm(`确认${labels[action]}工单 ${row.docNo} 吗？`, '提示', { type: 'warning' })
    await (workOrderApi as any)[action](row.id)
    ElMessage.success(`${labels[action]}成功`)
    await load(pageNum.value)
  } catch {
    /* 其余错误拦截器已提示、用户取消也走这里 */
  }
}

/** 完工入口：SERIAL 物料先弹采号框，其它物料保持「一次点击」的老习惯 */
async function openComplete(row: Row) {
  let summary: any = null
  try {
    summary = await workOrderApi.serialSummary(row.id)
  } catch { return }
  if (!summary?.required) {
    await confirmComplete(row, '')
    return
  }
  serialRow.value = row
  serialExpected.value = summary.expectedQty || 0
  serialText.value = ''
  serialVisible.value = true
}

/** 采号框确定：先在本地拦一遍个数与重复，再交给后端（后端仍会校验，前端只是让用户少走一轮） */
async function submitSerialComplete() {
  const input = serialInputRef.value
  const count = input?.count ?? 0
  if (count !== serialExpected.value) {
    ElMessage.warning(`需要 ${serialExpected.value} 个序列号，当前 ${count} 个`)
    return
  }
  if ((input?.duplicates || []).length) {
    ElMessage.warning(`序列号重复：${input.duplicates.join('、')}`)
    return
  }
  const nos = input?.serialize?.() || ''
  const row = serialRow.value
  serialVisible.value = false
  if (row) await confirmComplete(row, nos)
}

async function confirmComplete(row: Row, serialNos: string) {
  try {
    await ElMessageBox.confirm(`确认完工工单 ${row.docNo} 吗？`, '提示', { type: 'warning' })
  } catch { return }
  pendingSerialNos.value = serialNos
  try {
    await workOrderApi.complete(row.id, false, serialNos || undefined)
    ElMessage.success('完工成功')
    await load(pageNum.value)
  } catch (e: any) {
    // 30039：有未清倒冲缺口，给「强制完工」的逃生口（与下达缺料的 30032 同范式）
    if (e?.code === 30039) {
      await forceComplete(row, e.message)
    }
  }
}

async function forceComplete(row: Row, message: string) {
  try {
    await ElMessageBox.confirm(
      `${message}｜强制完工会把缺口写成异常事件并记入工单备注，确定继续？`,
      '存在未清倒冲缺口', { type: 'warning', confirmButtonText: '强制完工', cancelButtonText: '先去补领' })
    // 强制完工也要带上同一批号：号已经填过一遍，不能让用户重填
    await workOrderApi.complete(row.id, true, pendingSerialNos.value || undefined)
    ElMessage.success('已强制完工，缺口已留痕')
    await load(pageNum.value)
  } catch { /* 取消或业务错误已提示 */ }
}

/** 缺口可读文案：C-601 缺 2、C-602 缺 1.5（各物料量纲不同，不做合计） */
const gapText = computed(() =>
  backflushGaps.value
    .map(g => `${g.materialCode || g.materialId} 缺 ${Number(g.gap).toFixed(2).replace(/\.?0+$/, '')}`)
    .join('、'))

/** 补领缺口：对最近一条可用流水调补领，后端按净额重算 gap */
async function supplementGap() {
  const record = backflushRecords.value.find(r => r.status !== 'FAILED')
  if (!record) {
    ElMessage.warning('还没有可补领的倒冲流水')
    return
  }
  gapSupplementing.value = true
  try {
    await workOrderApi.supplementBackflush(record.id)
    ElMessage.success('已按缺口补领')
    await loadBackflush()
  } catch { /* 拦截器已提示 */ } finally { gapSupplementing.value = false }
}

/** 齐套检查弹窗：缺料时只给「强制下达」，齐套时给「下达」 */
async function openCheck(row: Row) {
  currentCheck.value = row
  checkData.value = null
  checkVisible.value = true
  checkLoading.value = true
  try {
    checkData.value = await workOrderApi.shortageCheck(row.id) as unknown as any
  } catch { /* 拦截器已提示 */ } finally { checkLoading.value = false }
}

async function releaseFromCheck(force: boolean) {
  const row = currentCheck.value
  if (!row) return
  const text = force
    ? `强制下达 ${row.docNo}？缺料会生成一条异常事件留痕，请确认已与生产确认。`
    : `确认下达工单 ${row.docNo} 吗？`
  try {
    await ElMessageBox.confirm(text, force ? '强制下达' : '下达', { type: 'warning' })
    await workOrderApi.release(row.id, force)
    ElMessage.success(force ? '已强制下达，缺料已记为异常事件' : '下达成功')
    checkVisible.value = false
    await load(pageNum.value)
  } catch { /* 取消或业务错误（如缺料 30032）已提示 */ }
}

function shortageClass(line: any) {
  return line.shortage != null && Number(line.shortage) > 0 ? 'short-line' : ''
}

async function explodeSub(row: Row | null, replan = false) {
  if (!row) return
  subOrderFor.value = row
  try {
    if (!replan) {
      await ElMessageBox.confirm(
        `按 ${row.docNo} 的 BOM 展开生成半成品子工单？已存在的子工单会复用，不会重复建。`,
        '展开子工单', { type: 'info' })
    }
    subLoading.value = true
    const res: any = await workOrderApi.explodeSubOrders(row.id, replan)
    subResult.value = res
    subVisible.value = true
    const created = res.created?.length || 0
    const reused = res.reused?.length || 0
    const skipped = res.skipped?.length || 0
    ElMessage.success(`新建 ${created} 张，复用 ${reused} 张` + (skipped ? `，跳过 ${skipped} 张` : ''))
    await load(pageNum.value)
  } catch { /* 取消或业务错误已提示 */
  } finally { subLoading.value = false }
}

async function openTasks(row: Row) {
  currentOrder.value = row
  taskDrawer.value = true
  serialInfo.value = null
  subcontracts.value = []
  receipts.value = []
  await loadTasks()
  await loadBackflush()
  await loadSubcontracts()
  await loadReceipts()
  // 序列号懒加载：详情打开才查，列表页不为此多打一次接口
  try {
    serialInfo.value = await workOrderApi.serialSummary(row.id)
  } catch { serialInfo.value = null }
}

async function loadSubcontracts() {
  if (!currentOrder.value) return
  try {
    subcontracts.value = await workOrderApi.subcontracts(currentOrder.value.id) as unknown as any[]
  } catch { subcontracts.value = [] }
}

async function loadReceipts() {
  if (!currentOrder.value) return
  try {
    receipts.value = await workOrderApi.subcontractReceipts(currentOrder.value.id) as unknown as any[]
  } catch { receipts.value = [] }
}

function openReceipt(row: any) {
  receiptForm.dispatchId = row.id
  receiptForm.operationSeq = row.operationSeq
  receiptForm.supplierName = row.supplierName || ''
  receiptForm.pendingQty = Number(row.pendingQty ?? 0)
  // 默认收满：真机上外协厂一次送回全部是常态，改小比填大省事
  receiptForm.quantity = Number(row.pendingQty ?? 0)
  receiptForm.receiptDate = new Date().toISOString().slice(0, 10)
  receiptForm.batchNo = ''
  receiptVisible.value = true
}

async function submitReceipt() {
  if (!currentOrder.value) return
  if (!(Number(receiptForm.quantity) > 0)) {
    ElMessage.warning('收货数量必须大于 0')
    return
  }
  receiving.value = true
  try {
    await workOrderApi.receiveSubcontract(currentOrder.value.id, {
      dispatchId: receiptForm.dispatchId,
      quantity: Number(receiptForm.quantity),
      receiptDate: receiptForm.receiptDate || undefined,
      batchNo: receiptForm.batchNo || undefined
    })
    ElMessage.success('已收货，ERP 已入库并记账')
    receiptVisible.value = false
    // 待收量以 ERP 为准：收货后重拉下发台账（pendingQty 来自 ERP）
    await loadSubcontracts()
    await loadReceipts()
  } finally {
    receiving.value = false
  }
}

async function doDispatch() {
  if (!currentOrder.value) return
  dispatching.value = true
  try {
    subcontracts.value = await workOrderApi.dispatchSubcontracts(currentOrder.value.id) as unknown as any[]
    const failed = subcontracts.value.filter((r: any) => r.status === 'FAILED').length
    if (!subcontracts.value.length) {
      ElMessage.warning('本工单没有标记委外的工序')
    } else if (failed > 0) {
      ElMessage.warning(`已下发 ${subcontracts.value.length - failed} 道，${failed} 道失败（悬停状态查看原因）`)
    } else {
      ElMessage.success('委外单已下发到 ERP')
    }
  } finally {
    dispatching.value = false
  }
}

function subcontractStatusLabel(status: string) {
  return { NEW: '未下发', SENT: '已下发', FAILED: '失败' }[status] || status
}

async function doRevalue() {
  if (!currentOrder.value) return
  revaluing.value = true
  try {
    const result: any = await workOrderApi.revalueCost(currentOrder.value.id)
    if (result?.revalued) {
      ElMessage.success(result.message || '成本已重估')
      // 金额落回工单：重拉列表并同步当前工单，避免抽屉里显示旧值
      await load()
      currentOrder.value = records.value.find((r: any) => r.id === currentOrder.value?.id) || currentOrder.value
    } else {
      ElMessage.warning(result?.message || '条件不满足，未重估')
    }
  } finally {
    revaluing.value = false
  }
}

/** M125 成本收口：先 dryRun 出计划（不发 ERP 请求、不改库） */
async function openCostGap() {
  costGapLoading.value = true
  try {
    costGapResult.value = null
    costGapPlan.value = await workOrderApi.revalueCostGaps({ dryRun: true })
    costGapVisible.value = true
  } finally {
    costGapLoading.value = false
  }
}

/** M125 成本收口：确认执行。结果保留在弹窗里，好让用户看到「缺分项 N→0」 */
async function runCostGap() {
  costGapRunning.value = true
  try {
    const result: any = await workOrderApi.revalueCostGaps({ dryRun: false })
    costGapResult.value = result
    if (Number(result?.revalued) > 0) {
      ElMessage.success(`已重估 ${result.revalued} 张工单`)
      await load()
    } else {
      ElMessage.warning('这次没有需要重估的工单')
    }
  } finally {
    costGapRunning.value = false
  }
}

async function loadVariance() {
  if (!currentOrder.value?.id) return
  varianceLoading.value = true
  try {
    variance.value = await workOrderApi.materialVariance(currentOrder.value.id) as unknown as any
  } catch (e: any) {
    variance.value = null
    ElMessage.error(e?.message || '用料差异加载失败')
  } finally { varianceLoading.value = false }
}

async function loadBackflush() {
  if (!currentOrder.value) return
  loadVariance()
  backflushLoading.value = true
  try {
    backflushRecords.value = await workOrderApi.backflush(currentOrder.value.id) as unknown as any[]
    backflushGaps.value = await workOrderApi.backflushGap(currentOrder.value.id) as unknown as any[]
  } catch { /* 请求拦截器已统一提示 */
  } finally { backflushLoading.value = false }
}

async function retryBackflush(record: any) {
  try {
    await ElMessageBox.confirm(`补倒冲：重试报工流水 ${record.docNo} 的倒冲？`, '补倒冲', { type: 'warning' })
    backflushRetrying.value = record.id
    const res: any = await workOrderApi.retryBackflush(record.reportId)
    if (res && res.status === 'DONE') ElMessage.success('补倒冲成功')
    else if (res && res.status === 'PARTIAL') ElMessage.warning('仍缺料，已部分扣料，请补料后再试')
    else ElMessage.error(res?.message || '补倒冲仍失败')
    await loadBackflush()
  } catch { /* 取消或业务错误已提示 */
  } finally { backflushRetrying.value = null }
}

/** 差异补领：按工单累计缺口补扣，可能补满也可能仍缺 */
async function supplementBackflush(record: any) {
  try {
    await ElMessageBox.confirm(
      `补领：按 BOM 总需求补扣 ${record.docNo} 的缺口？库存不足只补到能补的量。`,
      '倒冲差异补领', { type: 'warning' })
    backflushRetrying.value = record.id
    const res: any = await workOrderApi.supplementBackflush(record.id)
    if (res && res.status === 'DONE') ElMessage.success('补领成功，缺口已补齐')
    else if (res && res.status === 'PARTIAL') ElMessage.warning(res.message || '仍缺料，已补部分')
    else ElMessage.error(res?.message || '补领失败')
    await loadBackflush()
  } catch { /* 取消或业务错误已提示 */
  } finally { backflushRetrying.value = null }
}

async function loadTasks() {
  if (!currentOrder.value) return
  taskLoading.value = true
  try {
    tasks.value = await workOrderApi.tasks(currentOrder.value.id) as unknown as any[]
    if (operations.value.length === 0) {
      operations.value = await operationApi.list({ pageNum: 1, pageSize: 500 }) as unknown as any[]
    }
    const ops: any[] = []
    for (const t of tasks.value) {
      let op = operations.value.find((o: any) => o.id === t.operationId)
      if (!op) {
        op = await operationApi.get(t.operationId) as unknown as any
        operations.value.push(op)
      }
      ops.push({ ...t, operationName: op?.name || op?.code || '' })
    }
    tasks.value = ops
  } catch { /* 请求拦截器已统一提示错误，这里只负责复位状态 */ 
  } finally {
    taskLoading.value = false
  }
}

const operationName = (row: any) => row.operationName || `工序${row.seq}`

async function taskAct(row: any, action: string) {
  await ElMessageBox.confirm(`确认${action === 'dispatch' ? '派工' : action === 'start' ? '开工' : '完工'}该工序吗？`, '提示', { type: 'warning' })
  if (action === 'dispatch') {
    await taskApi.dispatch(row.id, {})
  } else {
    await (taskApi as any)[action](row.id)
  }
  ElMessage.success('操作成功')
  await loadTasks()
  await load(pageNum.value)
}

function openReport(row: any) {
  reportTaskId.value = row.id
  Object.assign(reportForm, { qualifiedQty: Math.max(0, Number(row.planQty) - Number(row.qualifiedQty) - Number(row.scrapQty)), scrapQty: 0, workMinutes: 0, clientRef: '' })
  reportVisible.value = true
}

async function submitReport() {
  if (!reportTaskId.value) return
  await taskApi.report(reportTaskId.value, { ...reportForm })
  ElMessage.success('报工成功')
  reportVisible.value = false
  await loadTasks()
  await load(pageNum.value)
}

async function createException() {
  if (!currentOrder.value) return
  if (!exceptionForm.description) {
    ElMessage.warning('异常描述必填')
    return
  }
  const ex: any = await exceptionApi.create({
    workOrderId: currentOrder.value.id, ...exceptionForm
  })
  currentExceptionId.value = ex.id
  await workOrderApi.hold(currentOrder.value.id, ex.id)
  ElMessage.success('异常已登记，工单已挂起')
  await load(pageNum.value)
  currentOrder.value = records.value.find(r => r.id === currentOrder.value?.id) || currentOrder.value
}

async function resolveAndResume() {
  if (!currentOrder.value || !currentExceptionId.value) return
  if (!resolution.value) {
    ElMessage.warning('处理结果必填')
    return
  }
  await exceptionApi.process(currentExceptionId.value)
  await exceptionApi.close(currentExceptionId.value, resolution.value)
  await workOrderApi.resume(currentOrder.value.id, currentExceptionId.value)
  ElMessage.success('异常已关闭，工单已恢复')
  resolution.value = ''
  currentExceptionId.value = null
  await load(pageNum.value)
  await loadTasks()
}

onMounted(async () => {
  await load()
  try {
    routings.value = await routingApi.list({ pageNum: 1, pageSize: 200 }) as unknown as any[]
  } catch { /* 路由加载失败不阻塞页面 */ }
})
</script>

.plan-time { line-height: 1.5; }
.plan-time .sub { color: var(--el-text-color-secondary); font-size: 12px; }

<style scoped>
.cost-gap-head {
  margin-bottom: 10px;
  line-height: 1.7;
}

.plan-tip {
  color: var(--el-color-warning);
}
.cost-summary {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 6px;
  margin: 8px 0;
  padding: 8px 12px;
  border-radius: 4px;
  background: var(--el-fill-color-light);
  font-size: 13px;
}

.cost-summary b {
  color: var(--el-text-color-primary);
}

.cost-summary .cost-over {
  color: var(--el-color-danger);
}

.cost-summary .cost-note {
  color: var(--el-text-color-placeholder);
  font-size: 12px;
}

.cost-sep {
  color: var(--el-text-color-placeholder);
}

.cost-sub {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.cost-missing {
  color: var(--el-text-color-placeholder);
}

.toolbar { display: flex; align-items: center; margin-bottom: 12px; }
.pager { margin-top: 12px; justify-content: flex-end; }
.drawer-tip { margin-bottom: 12px; }
.variance-box { margin-bottom: 8px; }
/* M22-B：成品入库成本归集状态（已归集 / 暂估待重估） */
.finished-cost { display: flex; align-items: center; gap: 8px; margin: 6px 0 10px; font-size: 13px; }
.finished-cost .tip-sub { color: var(--el-text-color-secondary); }
.variance-tip { display: flex; gap: 12px; align-items: baseline; margin-bottom: 8px; font-size: 13px; }
.variance-tip .tip-sub { color: var(--el-text-color-secondary); }
.subcontract-actions { display: flex; gap: 10px; align-items: center; margin-bottom: 8px; }
.component-chips { display: flex; flex-wrap: wrap; gap: 4px; }
.reason-summary { display: flex; align-items: center; gap: 6px; margin-bottom: 8px; font-size: 13px; color: var(--el-text-color-secondary); }
.reason-summary .reason-tag { margin-right: 2px; }
.reason-cell { border-bottom: 1px dashed var(--el-border-color); cursor: help; }
.tooltip-note { margin-top: 4px; color: var(--el-text-color-secondary); font-size: 12px; }
.exception-box { margin-top: 20px; }
.hold-tip { display: flex; align-items: center; gap: 8px; color: #f56c6c; margin-top: 8px; }
.check-summary {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 10px;
}
.check-meta {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.check-meta.warn {
  color: var(--el-color-warning);
}
.check-table {
  margin-top: 6px;
}
.short-line {
  color: var(--el-color-danger);
  font-weight: 600;
}
.serial-box { margin-top: 8px; }
.serial-chips { display: flex; flex-wrap: wrap; gap: 6px; }
.serial-chip { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
</style>
