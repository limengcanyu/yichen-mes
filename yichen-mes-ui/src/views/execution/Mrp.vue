<template>
  <el-card>
    <div class="toolbar">
      <el-radio-group v-model="mode" class="mode" @change="load">
        <el-radio-button label="gross">毛需求</el-radio-button>
        <el-radio-button label="net">净需求</el-radio-button>
      </el-radio-group>
      <el-date-picker v-model="range" type="daterange" unlink-panels value-format="YYYY-MM-DD"
        start-placeholder="交期起" end-placeholder="交期止" style="width: 260px; margin-left: 12px" @change="load" />
      <el-button type="primary" style="margin-left: 12px" :loading="loading" @click="load">
        {{ mode === 'net' ? '计算净需求' : '计算毛需求' }}
      </el-button>
      <el-button style="margin-left: 8px" :disabled="!allLines.length" @click="exportCsv">导出 CSV</el-button>
      <el-checkbox v-if="mode === 'net'" v-model="onlyShortage" style="margin-left: 12px">只看缺口</el-checkbox>
      <span v-if="mode === 'net'" class="fence">
        <span class="fence-label">落单围栏</span>
        <el-input-number v-model="fenceDays" :min="0" :max="365" size="small" controls-position="right"
          style="width: 100px" @change="onFenceChange" />
        <span class="fence-unit">天</span>
        <el-tooltip content="只落需求日 ≤ 今天 + 围栏天数的缺口；0 = 不限。远期缺口照常显示，只是本次不落单"
          placement="top">
          <span class="fence-hint">0 天 = 不限</span>
        </el-tooltip>
      </span>
      <el-button v-if="mode === 'net'" type="danger" style="margin-left: 12px"
        :disabled="!result.releaseableCount" :loading="releasing" @click="confirmRelease">
        落单{{ result.releaseableCount ? `（${result.releaseableCount}）` : '' }}
      </el-button>
      <el-button style="margin-left: 8px" @click="openReleases">落单记录</el-button>
    </div>

    <el-alert v-if="result.erpMissing" type="error" :closable="false" show-icon class="tip"
      title="ERP 未配置或暂时不可用，销售需求未知">
      <div class="tip-line">{{ result.message }}。这不是「没有需求」，请先确认开放平台连通性与 sales:read 权限。</div>
    </el-alert>

    <el-alert v-if="mode === 'net' && result.stockUnknown" type="error" :closable="false" show-icon class="tip"
      title="库存未知：净需求无法计算">
      <div class="tip-line">
        ERP 库存查询失败（超时/签名/权限），所有行的净需求显示为「—」而不是 0。
        库存未知时当 0 抵减会导致重复采购，请先排查开放平台连通性再刷新。
      </div>
    </el-alert>

    <el-alert v-if="mode === 'net' && result.inTransitUnknown && !result.stockUnknown" type="error"
      :closable="false" show-icon class="tip" title="采购在途未知：采购件净需求无法计算">
      <div class="tip-line">
        在途查询失败，采购件的净需求显示为「—」；自制件不受影响，照常抵减库存与在制。
      </div>
    </el-alert>

    <el-alert v-if="mode === 'net' && !result.inTransitDated && !result.inTransitUnknown && !result.stockUnknown"
      type="warning" :closable="false" show-icon class="tip"
      title="采购在途没有交期：全部按「随时可用」抵减">
      <div class="tip-line">
        分档接口不可用，已回落为汇总在途。此时最早一行的缺口会被「其实下周才到」的在途填掉，
        净需求可能偏小；排查 ERP /purchase/in-transit/dated 的连通与 purchase:read 权限后刷新即可。
      </div>
    </el-alert>

    <el-alert v-if="mode === 'gross'" type="warning" :closable="false" show-icon class="tip"
      title="这里出的是毛需求：不减库存、不减在途、不减在制">
      <div class="tip-line">
        毛需求 = 待交销售订单行按 BOM 逐层展开的需求量（含各层损耗）。请切换到「净需求」再做下单决策，
        否则仓里已有的货会被重复采购。
      </div>
    </el-alert>

    <el-alert v-else type="warning" :closable="false" show-icon class="tip"
      title="净需求：已抵减现库存 + 采购在途 / 在制余量，供给按需求日分档">
      <div class="tip-line">
        自制件 = 库存 + 在制余量（只算已下达工单：下达/生产中/暂停）+ 已计划（草稿/已排程工单），
        采购件 = 库存 + 采购在途。质检/冻结库存不算可用。
        <b>供给按需求日分档</b>：逐行从早到晚消耗，完工日/交期晚于本行的工单不会抵本行缺口；
        采购在途按采购订单/请购单行上的<b>到货日</b>分档（没填到货日的历史单据才按「随时可用」），
        晚于本行到货的量记在「可用供给」的「后」那一行，只提示不抵减——否则会漏下单。
        同一物料多行时，库存/在制/已计划显示的是<b>轮到这一行还能用多少</b>（会逐行递减），不是该物料的总量。
        <b>安全库存</b>来自物料同步（ERP 是唯一权威），只加在该物料最早一行；净需求 = 毛需求 + 安全库存 − 供给。
        <b>需求源</b> = 待交销售订单 + 未被冲销的预测 + 独立需求（需求池维护）：销售订单优先冲销同物料窗口内的预测，
        冲销后剩余才进入需求；独立需求不参与冲销。
      </div>
    </el-alert>

    <div class="stats">
      <div class="stat">
        <div class="stat-title">交期区间</div>
        <div class="range-text">{{ result.from || '—' }} ~ {{ result.to || '—' }}</div>
      </div>
      <el-statistic title="涉及订单" :value="result.orderCount" />
      <el-statistic title="需求行" :value="result.demandLineCount" />
      <el-statistic title="预测（行）" :value="result.forecastLineCount" />
      <el-statistic title="独立需求（行）" :value="result.independentLineCount" />
      <el-statistic title="自制件（行）" :value="result.makeCount" />
      <el-statistic title="采购件（行）" :value="result.buyCount" />
      <template v-if="mode === 'net'">
        <el-statistic title="有缺口（行）" :value="result.shortageCount" />
        <el-statistic title="已满足（行）" :value="result.satisfiedCount" />
        <el-statistic title="未知（行）" :value="result.unknownCount" />
        <el-statistic title="可落单（行）" :value="result.releaseableCount" />
        <el-statistic v-if="fenceDays > 0" title="围栏外（行）" :value="result.fencedCount" />
        <el-statistic title="已过下单日（行）" :value="result.lateOrderCount" />
        <el-statistic title="预测已冲销" :value="Number(result.forecastConsumedQty || 0)" />
      </template>
    </div>

    <el-alert v-if="mode === 'net' && Number(result.forecastConsumedQty || 0) > 0" type="info" :closable="false"
      show-icon class="tip"
      :title="`预测已被销售订单冲销 ${fmt(result.forecastConsumedQty)}，剩余 ${fmt(result.forecastRemainingQty)} 进入需求`">
      <div class="tip-line">
        冲销按「同一物料、需求日 ± 冲销窗口（默认 7 天）」实时计算、不落库，销售退单或改交期后刷新即恢复。
        逐单核对请到「需求池 → 冲销明细」。
      </div>
    </el-alert>

    <el-alert v-if="mode === 'net' && result.leadTimeMissingCount > 0" type="warning" :closable="false"
      show-icon class="tip" :title="`${result.leadTimeMissingCount} 行采购件未维护采购提前期`">
      <div class="tip-line">
        这些行算不出建议下单日（显示「—」）。请到 ERP 物料页补「采购提前期（天）」——
        0 表示未维护，要表达当天到货请填 1。
      </div>
    </el-alert>

    <el-alert v-if="result.notes.length || result.skipped.length" type="warning" :closable="false"
      show-icon class="tip" :title="`${result.skipped.length} 个物料未计入需求`">
      <div v-for="(s, i) in result.skipped" :key="`s${i}`" class="tip-line">
        {{ s.materialCode }}：{{ s.message }}
      </div>
      <div v-for="(n, i) in result.notes" :key="`n${i}`" class="tip-line">{{ n }}</div>
    </el-alert>

    <el-divider content-position="left">{{ mode === 'net' ? '自制件净需求（需要开工）' : '自制件毛需求（需要开工）' }}</el-divider>
    <el-alert v-if="mode === 'net' && Number(result.makeLotRoundedCount) > 0" type="info" :closable="false" show-icon
      class="tip" title="有行按生产批量取整：净需求没变，建议开工量更大">
      {{ result.makeLotRoundedCount }} 行按物料的「最小生产量 / 生产舍入倍数」向上取整（先按倍数、再抬到最小生产量），
      合计比净需求多产 <b>{{ fmt(result.makeLotExcessTotal) }}</b>。落单按<b>建议开工量</b>生成工单。
    </el-alert>
    <el-table :data="makeRows" :row-key="rowKey" v-loading="loading" border size="small" empty-text="没有自制件需求">
      <el-table-column label="物料" min-width="190">
        <template #default="{ row }">
          <div class="mat-code">{{ row.materialCode }}</div>
          <div class="mat-name" :title="row.materialName">{{ row.materialName }}</div>
        </template>
      </el-table-column>
      <el-table-column label="需求日" width="100">
        <template #default="{ row }">
          <span :class="row.earliestDate ? '' : 'due-missing'">{{ row.earliestDate || '未指定' }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="unit" label="单位" width="52" />
      <el-table-column label="毛需求" width="88" align="right">
        <template #default="{ row }"><span class="qty">{{ fmt(row.demandQty) }}</span></template>
      </el-table-column>
      <template v-if="mode === 'net'">
        <el-table-column label="安全库存" width="84" align="right">
          <template #default="{ row }">
            <span :class="Number(row.safetyStockQty) ? 'safety' : 'supply'">
              {{ Number(row.safetyStockQty) ? fmt(row.safetyStockQty) : '—' }}
            </span>
          </template>
        </el-table-column>
        <!-- M116：库存 / 在制 / 已计划 三列合成一格，都是「本行能用的量」，差别只在从哪来 -->
        <el-table-column label="可用供给" width="140" align="right">
          <template #default="{ row }">
            <el-tooltip placement="top" :content="supplyTip(row, 'make')">
              <div class="sup-cell">
                <div><span class="sup-key">库</span><span class="supply">{{ fmt(row.stockQty) }}</span></div>
                <div><span class="sup-key">制</span><span class="supply">{{ fmt(row.wipQty) }}</span></div>
                <div><span class="sup-key">划</span><span class="supply">{{ fmt(row.plannedQty) }}</span></div>
              </div>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column label="净需求" width="92" align="right">
          <template #default="{ row }">
            <span class="qty net">{{ fmt(row.netQty) }}</span>
            <!-- M117：自制件的建议开工量单独一行（按最小生产量/舍入倍数取整），与采购侧同构 -->
            <el-tooltip v-if="row.lotSizeRounded" placement="top" :content="makeLotTip(row)">
              <div class="lot-line">建议 {{ fmt(row.lotSizingQty) }}</div>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="72" align="center">
          <template #default="{ row }">
            <el-tag v-if="row.netQty === null || row.netQty === undefined" type="warning" size="small">未知</el-tag>
            <el-tag v-else-if="Number(row.netQty) > 0" type="danger" size="small">缺口</el-tag>
            <el-tag v-else type="success" size="small">满足</el-tag>
          </template>
        </el-table-column>
      </template>
      <el-table-column v-if="mode === 'gross'" label="层级" width="70" align="center">
        <template #default="{ row }">{{ row.minLevel }}</template>
      </el-table-column>
      <el-table-column label="来源订单" min-width="130" show-overflow-tooltip>
        <template #default="{ row }">{{ (row.orderNos || []).join('、') || '—' }}</template>
      </el-table-column>
      <el-table-column v-if="mode === 'gross'" label="展开路径" min-width="220" show-overflow-tooltip>
        <template #default="{ row }">{{ (row.paths || []).join('；') || '—' }}</template>
      </el-table-column>
    </el-table>


    <el-divider content-position="left">{{ mode === 'net' ? '采购件净需求（需要买料）' : '采购件毛需求（需要买料）' }}</el-divider>
    <el-alert v-if="mode === 'net' && Number(result.lotRoundedCount) > 0" type="info" :closable="false" show-icon
      class="tip" title="有行按采购批量取整：净需求没变，建议下单量更大">
      {{ result.lotRoundedCount }} 行按物料的「最小起订量 / 整箱倍数」向上取整（先按倍数、再抬到起订量），
      合计比净需求多下 <b>{{ fmt(result.lotExcessTotal) }}</b>。落单按<b>建议下单量</b>生成请购单。
    </el-alert>
    <el-table :data="buyRows" :row-key="rowKey" v-loading="loading" border size="small" empty-text="没有采购件需求">
      <el-table-column label="物料" min-width="190">
        <template #default="{ row }">
          <div class="mat-code">{{ row.materialCode }}</div>
          <div class="mat-name" :title="row.materialName">{{ row.materialName }}</div>
        </template>
      </el-table-column>
      <el-table-column label="需求日" width="100">
        <template #default="{ row }">
          <span :class="row.earliestDate ? '' : 'due-missing'">{{ row.earliestDate || '未指定' }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="unit" label="单位" width="52" />
      <el-table-column label="毛需求" width="88" align="right">
        <template #default="{ row }"><span class="qty">{{ fmt(row.demandQty) }}</span></template>
      </el-table-column>
      <template v-if="mode === 'net'">
        <el-table-column label="安全库存" width="84" align="right">
          <template #default="{ row }">
            <span :class="Number(row.safetyStockQty) ? 'safety' : 'supply'">
              {{ Number(row.safetyStockQty) ? fmt(row.safetyStockQty) : '—' }}
            </span>
          </template>
        </el-table-column>
        <!-- M116：可用库存 / 可用在途 / 后续到货 合成一格——同一件事（能用的量）的三个时点 -->
        <el-table-column label="可用供给" width="140" align="right">
          <template #default="{ row }">
            <el-tooltip placement="top" :content="supplyTip(row, 'buy')">
              <div class="sup-cell">
                <div><span class="sup-key">库</span><span class="supply">{{ fmt(row.stockQty) }}</span></div>
                <div><span class="sup-key">途</span><span class="supply">{{ fmt(row.inTransitQty) }}</span></div>
                <div>
                  <span class="sup-key">后</span>
                  <span :class="Number(row.laterSupplyQty) ? 'later' : 'supply'">{{ fmt(row.laterSupplyQty) }}</span>
                </div>
              </div>
            </el-tooltip>
          </template>
        </el-table-column>
        <!-- M116：提前期只服务「建议下单日」这一个数，并进同一格第二行 -->
        <el-table-column label="建议下单" width="140">
          <template #default="{ row }">
            <!-- M116：日期独占一行（nowrap，日期折成两行等于看不出是哪天），告警与提前期在第二行 -->
            <div v-if="row.suggestedOrderDate" class="date-line" :class="orderDateClass(row.orderDateState)"
              :title="orderDateTip(row)">{{ row.suggestedOrderDate }}</div>
            <div v-else class="date-line due-missing"
              :title="row.earliestDate ? '未维护采购提前期' : '缺需求日，算不出建议下单日'">—</div>
            <div class="aux-line">
              <el-tag v-if="row.orderDateState === 'OVERDUE'" type="danger" size="small" class="order-tag">已过</el-tag>
              <el-tag v-else-if="row.orderDateState === 'SOON'" type="warning" size="small" class="order-tag">临近</el-tag>
              <span :class="row.leadTimeDays ? 'lead-text' : 'lead-text due-missing'"
                :title="row.leadTimeDays ? '来自 ERP 物料主数据的采购提前期' : 'ERP 物料未维护采购提前期，算不出建议下单日'">
                {{ row.leadTimeDays ? '提前期 ' + row.leadTimeDays + ' 天' : '无提前期' }}
              </span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="净需求" width="92" align="right">
          <template #default="{ row }">
            <span class="qty net">{{ fmt(row.netQty) }}</span>
            <!-- M115：净需求只增不减的「缺口事实」，取整后的下单量单独一行，避免把两个口径合成一个数 -->
            <el-tooltip v-if="row.lotSizeRounded" placement="top" :content="lotTip(row)">
              <div class="lot-line">建议 {{ fmt(row.lotSizingQty) }}</div>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="72" align="center">
          <template #default="{ row }">
            <el-tag v-if="row.netQty === null || row.netQty === undefined" type="warning" size="small">未知</el-tag>
            <el-tag v-else-if="Number(row.netQty) > 0" type="danger" size="small">缺口</el-tag>
            <el-tag v-else type="success" size="small">满足</el-tag>
          </template>
        </el-table-column>
      </template>
      <el-table-column v-if="mode === 'gross'" label="层级" width="70" align="center">
        <template #default="{ row }">{{ row.minLevel }}</template>
      </el-table-column>
      <el-table-column label="来源订单" min-width="130" show-overflow-tooltip>
        <template #default="{ row }">{{ (row.orderNos || []).join('、') || '—' }}</template>
      </el-table-column>
      <el-table-column v-if="mode === 'gross'" label="展开路径" min-width="220" show-overflow-tooltip>
        <template #default="{ row }">{{ (row.paths || []).join('；') || '—' }}</template>
      </el-table-column>
    </el-table>


    <div class="hint">
      口径：需求源 = ERP 已审核销售订单里未交完的行（按交期窗口筛选）；同一物料的<b>同一交期</b>合并成一行，
      不同交期各成一行（这样围栏与供给才能按交期精确判断）。
      展开一律走制造 BOM 多级展开（损耗逐层累乘），「有生效 BOM = 自制，无 = 采购」；
      无 BOM 的顶层物料按采购处理，并在上方提示里点名。
      <template v-if="mode === 'net'">
        净需求 = max(0, 毛需求 + 安全库存 − 供给)；供给未知时净需求留空（「—」），不会按 0 抵减。
        落单围栏只决定「哪些缺口本次动手」，不改变净需求数值（远期缺口照常显示）。
        「已计划」= 草稿/已排程工单的剩余量（写在「可用供给」的「划」那一行）：落单后本行缺口立刻被抵掉，不会重复落单；工单取消或删除后缺口自动恢复。
        同一物料的两张工单只对冲各自交期及之后的需求，不会把远期缺口也算成已满足。
        建议下单日 = 需求日 − 采购提前期（来自 ERP 物料主数据），只对<b>有缺口的采购件</b>标「已过 / 临近」；
        已满足的行仍显示日期，但不标色——不买就没有「该动手」的意义。
        自制件不给建议开工日：开工时机由排程页倒排计算，MRP 只负责算缺多少。
        建议下单/开工量 = 净需求按批量参数向上取整（采购件认「最小起订量/整箱倍数」，自制件认「最小生产量/生产舍入倍数」），
        净需求<b>不改写</b>——取整只进建议量，多买/多产的部分单独展示。
      </template>
    </div>

    <el-dialog v-model="resultDialog" title="落单结果" width="720px">
      <div v-if="releaseResult">
        <el-alert :type="releaseResult.status === 'SUCCESS' ? 'success' : 'warning'" :closable="false" show-icon
          :title="`批次 ${releaseResult.docNo}：${statusText(releaseResult.status)}`">
          <div class="tip-line">{{ releaseResult.message || '全部可落单行已生成单据' }}</div>
          <div v-if="Number(releaseResult.fenceDays) > 0" class="tip-line">
            本次只落需求日 ≤ {{ fenceEnd(releaseResult.fenceDays) }} 的缺口（围栏 {{ releaseResult.fenceDays }} 天）
          </div>
        </el-alert>
        <el-table :data="releaseResult.makeOrders || []" size="small" border style="margin-top: 12px"
          empty-text="没有生成工单">
          <el-table-column prop="materialCode" label="物料编码" min-width="120" />
          <el-table-column prop="materialName" label="物料名称" min-width="140" show-overflow-tooltip />
          <el-table-column prop="workOrderNo" label="工单号" min-width="170" />
          <el-table-column label="需求日" width="110">
            <template #default="{ row }">{{ row.dueDate || '未指定' }}</template>
          </el-table-column>
          <el-table-column label="数量" width="100" align="right">
            <template #default="{ row }">{{ fmt(row.quantity) }}</template>
          </el-table-column>
        </el-table>
        <div v-if="releaseResult.requisitionNo" class="tip-line" style="margin-top: 10px">
          请购单：<b>{{ releaseResult.requisitionNo }}</b>
          （{{ releaseResult.buyCount }} 行，共 {{ fmt(releaseResult.buyQty) }}）
        </div>
        <div v-if="(releaseResult.skipped || []).length" style="margin-top: 12px">
          <div class="tip-line"><b>未落单的行（{{ releaseResult.skipped.length }}）</b></div>
          <div v-for="(s, i) in releaseResult.skipped" :key="`rs${i}`" class="tip-line"
            :class="s.reasonCode === 'FENCED' ? 'skip-fenced' : 'skip-bad'">
            {{ s.materialCode }}（{{ s.kind === 'MAKE' ? '自制' : '采购' }}）{{ reasonLabel(s.reasonCode) }}：{{ s.reason }}
          </div>
        </div>
      </div>
      <template #footer>
        <el-button @click="resultDialog = false">关闭</el-button>
        <el-button type="primary" @click="goWorkOrders">去工单页</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="releaseDialog" title="落单记录（最近 10 批）" width="880px">
      <el-table :data="releaseList" v-loading="releasesLoading" size="small" border empty-text="还没有落单记录">
        <el-table-column prop="docNo" label="批次号" width="150" />
        <el-table-column label="状态" width="90" align="center">
          <template #default="{ row }">
            <el-tag :type="row.status === 'SUCCESS' ? 'success' : row.status === 'PARTIAL' ? 'warning' : 'danger'"
              size="small">{{ statusText(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="createdTime" label="时间" width="170">
          <template #default="{ row }">{{ formatDateTime(row.createdTime) }}</template>
        </el-table-column>
        <el-table-column label="工单" width="70" align="right">
          <template #default="{ row }">{{ row.makeCount || 0 }}</template>
        </el-table-column>
        <el-table-column label="围栏" width="70" align="right">
          <template #default="{ row }">{{ Number(row.fenceDays) ? `${row.fenceDays} 天` : '不限' }}</template>
        </el-table-column>
        <el-table-column label="请购单" width="140">
          <template #default="{ row }">{{ row.requisitionNo || '—' }}</template>
        </el-table-column>
        <el-table-column label="失败原因" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">{{ row.errorMsg || '—' }}</template>
        </el-table-column>
        <el-table-column label="操作" width="80" align="center">
          <template #default="{ row }">
            <el-button v-if="row.status !== 'SUCCESS'" link type="primary" :loading="releasing"
              @click="retryRelease(row.docNo)">重试</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { formatDateTime } from '@/utils/datetime'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { mrpApi } from '@/api/execution'
import { downloadCsv } from '@/utils/csv'

// 默认进「净需求」：直接给可下单的数；要看需求构成再切毛需求
const mode = ref<'gross' | 'net'>('net')
const onlyShortage = ref(true)
const range = ref<[string, string] | null>(null)
const loading = ref(false)
const router = useRouter()
const route = useRoute()

// ---------------- 落单围栏（M24-D） ----------------
// 0 = 不限（默认）：向后兼容 M24-C，不改变任何既有行为
const fenceDays = ref<number>(Number(route.query.fenceDays) > 0 ? Number(route.query.fenceDays) : 0)

/** 围栏进 URL query：刷新/分享后口径不丢 */
function onFenceChange() {
  const query: Record<string, any> = { ...route.query }
  delete query.fenceDays
  if (fenceDays.value > 0) query.fenceDays = String(fenceDays.value)
  router.replace({ query })
  load()
}

/** 围栏终点：服务端按自己的 LocalDate.now() 算，前端只做文案提示 */
function fenceEnd(days: number) {
  const d = new Date()
  d.setDate(d.getDate() + Number(days))
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

const reasonLabel = (code: string) => ({
  FENCED: '［围栏外］',
  MISSING_DUE_DATE: '［缺需求日］',
  MISSING_ROUTING: '［缺路线］',
  MISSING_BOM: '［缺 BOM］',
  UNKNOWN: '［供给未知］'
} as Record<string, string>)[code] || ''

// ---------------- 落单（M24-C） ----------------
const releasing = ref(false)
const resultDialog = ref(false)
const releaseDialog = ref(false)
const releasesLoading = ref(false)
const releaseResult = ref<any>(null)
const releaseList = ref<any[]>([])

const statusText = (status: string) => ({
  SUCCESS: '全部成功',
  PARTIAL: '部分成功（有行被跳过）',
  FAILED: '失败，可重试',
  PENDING: '执行中'
} as Record<string, string>)[status] || status

const result = reactive<any>({
  from: '',
  to: '',
  erpMissing: false,
  message: '',
  netMode: false,
  stockUnknown: false,
  inTransitUnknown: false,
  orderCount: 0,
  demandLineCount: 0,
  materialCount: 0,
  makeCount: 0,
  buyCount: 0,
  shortageCount: 0,
  satisfiedCount: 0,
  unknownCount: 0,
  plannedCount: 0,
  releaseableCount: 0,
  fenceDays: 0,
  fencedCount: 0,
  lateOrderCount: 0,
  leadTimeMissingCount: 0,
  forecastLineCount: 0,
  independentLineCount: 0,
  forecastConsumedQty: 0,
  forecastRemainingQty: 0,
  makeLines: [] as any[],
  buyLines: [] as any[],
  skipped: [] as any[],
  notes: [] as string[]
})

const fmt = (value: number | string | null) => {
  if (value === null || value === undefined) return '—'
  const num = Number(value)
  if (!Number.isFinite(num)) return String(value)
  return String(Number(num.toFixed(4)))
}

/** 只看缺口：未知行必须留着（它同样需要人去核实），只有「满足」被隐藏 */
const filterRows = (rows: any[]) => {
  if (mode.value !== 'net' || !onlyShortage.value) return rows
  return rows.filter((r) => r.netQty === null || r.netQty === undefined || Number(r.netQty) > 0)
}

/** 建议下单日的颜色：只有「有缺口」的行才带状态，后端已判好，前端只管颜色 */
const orderDateClass = (state: string | null) => {
  if (state === 'OVERDUE') return 'order-date overdue'
  if (state === 'SOON') return 'order-date soon'
  return 'order-date'
}

const orderDateTip = (row: any) => {
  const base = `需求日 ${row.earliestDate} − 采购提前期 ${row.leadTimeDays} 天`
  if (row.orderDateState === 'OVERDUE') return `${base}：已过下单日，现在下单也会晚于需求日`
  if (row.orderDateState === 'SOON') return `${base}：3 天内该下单了`
  if (!row.orderDateState) return `${base}（本行已满足，仅作参考）`
  return base
}

/** 供给三行合并后的读法提示：口径必须写在这里，否则「库/途/后」三个字没人看得懂（M116） */
const supplyTip = (row: any, kind: 'make' | 'buy') => {
  if (kind === 'make') {
    return `可用库存 ${fmt(row.stockQty)}，可用在制 ${fmt(row.wipQty)}，可用已计划 ${fmt(row.plannedQty)}`
      + '（草稿/已排程工单的剩余量；供给未知时显示「—」，不按 0 抵减）'
  }
  return `可用库存 ${fmt(row.stockQty)}，可用在途 ${fmt(row.inTransitQty)}，`
    + `后续到货 ${fmt(row.laterSupplyQty)}（晚于本行需求日才到，只提示不抵减）`
}

/** 取整提示：把「净需求 / 起订 / 倍数 / 建议」四件事一次说清，避免以为需求涨了 */
const lotTip = (row: any) => {
  const parts = [`净需求 ${fmt(row.netQty)}`]
  if (Number(row.minOrderQty)) parts.push(`起订 ${fmt(row.minOrderQty)}`)
  if (Number(row.orderMultiple)) parts.push(`倍数 ${fmt(row.orderMultiple)}`)
  parts.push(`按批量取整为 ${fmt(row.lotSizingQty)}`)
  if (Number(row.lotExcessQty) > 0) parts.push(`多下 ${fmt(row.lotExcessQty)}`)
  return parts.join('，')
}

/** 生产批量取整提示（M117）：与采购侧同构，但参数换成「最小生产量 / 舍入倍数」 */
const makeLotTip = (row: any) => {
  const parts = [`净需求 ${fmt(row.netQty)}`]
  if (Number(row.minProductionQty)) parts.push(`最小生产 ${fmt(row.minProductionQty)}`)
  if (Number(row.productionRounding)) parts.push(`舍入 ${fmt(row.productionRounding)}`)
  parts.push(`按生产批量取整为 ${fmt(row.lotSizingQty)}`)
  if (Number(row.lotExcessQty) > 0) parts.push(`多产 ${fmt(row.lotExcessQty)}`)
  return parts.join('，')
}

/** 同一物料按交期拆行后 materialId 会重复：复合 key，否则 Element Plus 会复用错行 */
const rowKey = (row: any) => `${row.materialId}@${row.earliestDate || ''}`

const makeRows = computed(() => filterRows(result.makeLines || []))
const buyRows = computed(() => filterRows(result.buyLines || []))

const allLines = computed(() =>
  [...(result.makeLines || []).map((r: any) => ({ ...r, kind: '自制' })),
   ...(result.buyLines || []).map((r: any) => ({ ...r, kind: '采购' }))])

async function load() {
  loading.value = true
  try {
    const data = mode.value === 'net'
      ? await mrpApi.netDemand({
          from: range.value?.[0] || undefined,
          to: range.value?.[1] || undefined,
          // 只用来算「围栏外」统计，不影响任何数量
          fenceDays: fenceDays.value > 0 ? fenceDays.value : undefined
        })
      : await mrpApi.salesDemand({
          from: range.value?.[0] || undefined,
          to: range.value?.[1] || undefined
        })
    Object.assign(result, data)
  } catch (e: any) {
    ElMessage.error(e?.message || '计算失败')
  } finally {
    loading.value = false
  }
}

function exportCsv() {
  const net = mode.value === 'net'
  const header = net
    // M116：页面把供给三列与提前期并进一格，导出必须反过来拆细——导出是分析入口，
    // 「哪天该下单、还有多少没到」在页面上只能靠 tooltip 看，落到 CSV 里得有独立列。
    ? ['类型', '物料编码', '物料名称', '需求日', '单位', '毛需求', '安全库存', '可用库存', '可用已计划',
       '可用在途/在制', '后续到货', '净需求', '建议下单/开工量', '多下', '建议下单日', '提前期(天)', '状态', '来源订单']
    : ['类型', '物料编码', '物料名称', '单位', '毛需求', '层级', '需求日', '来源订单', '展开路径']
  const rows = allLines.value.map((row: any) => {
    if (!net) {
      return [row.kind, row.materialCode, row.materialName, row.unit, row.demandQty, row.minLevel,
        row.earliestDate || '', (row.orderNos || []).join('、'), (row.paths || []).join('；')]
    }
    const isMake = row.kind === '自制'
    const supply = isMake ? row.wipQty : row.inTransitQty
    const planned = isMake ? row.plannedQty : ''
    // 自制件没有「后续到货 / 采购提前期 / 建议下单日」这三件事，留空而不是填 0
    const later = isMake ? '' : row.laterSupplyQty ?? ''
    const orderDate = isMake ? '' : row.suggestedOrderDate ?? ''
    const lead = isMake ? '' : row.leadTimeDays ?? ''
    const state = row.netQty === null || row.netQty === undefined ? '未知'
      : Number(row.netQty) > 0 ? '缺口' : '满足'
    return [row.kind, row.materialCode, row.materialName, row.unit, row.demandQty,
      row.safetyStockQty ?? 0, row.stockQty ?? '', planned ?? '', supply ?? '', later, row.netQty ?? '',
      // M117：自制件也填建议开工量，两类件都用 lotSizingQty（语义统一为「本次动手的量」）
      row.lotSizingQty ?? '', row.lotSizeRounded ? row.lotExcessQty ?? '' : '',
      orderDate, lead, state,
      row.earliestDate || '', (row.orderNos || []).join('、')]
  })
  const stamp = new Date().toISOString().slice(0, 10)
  downloadCsv(`MRP${net ? '净需求' : '毛需求'}-${stamp}.csv`, header, rows)
}

/** 落单：只按当前净需求生成，未知行/已满足行不会被落 */
async function confirmRelease() {
  const makeCount = (result.makeLines || [])
    .filter((r: any) => r.netQty !== null && r.netQty !== undefined && Number(r.netQty) > 0).length
  const buyCount = (result.buyLines || [])
    .filter((r: any) => r.netQty !== null && r.netQty !== undefined && Number(r.netQty) > 0).length
  const fenceText = fenceDays.value > 0
    ? `本次只落需求日 ≤ ${fenceEnd(fenceDays.value)} 的缺口（围栏 ${fenceDays.value} 天），`
      + `另有 ${result.fencedCount || 0} 行在围栏外不落。`
    : ''
  try {
    await ElMessageBox.confirm(
      fenceText
      + `将生成 ${makeCount} 张工单草稿`
      + (buyCount ? `、1 张请购单（${buyCount} 行，采购件按建议下单量）` : '')
      + '（自制工单按建议开工量，采购按建议下单量）'
      + '。工单只到草稿态，下达与排程请到工单页处理。',
      '确认落单', { type: 'warning', confirmButtonText: '落单', cancelButtonText: '取消' })
  } catch {
    return
  }
  releasing.value = true
  try {
    const data = await mrpApi.release({
      from: range.value?.[0] || undefined,
      to: range.value?.[1] || undefined,
      fenceDays: fenceDays.value > 0 ? fenceDays.value : undefined
    }) as any
    releaseResult.value = data
    resultDialog.value = true
    ElMessage.success(`批次 ${data.docNo} 落单完成`)
    await load()
  } catch (e: any) {
    ElMessage.error(e?.message || '落单失败')
  } finally {
    releasing.value = false
  }
}

async function openReleases() {
  releaseDialog.value = true
  releasesLoading.value = true
  try {
    releaseList.value = (await mrpApi.releases(10)) as any
  } catch {
    releaseList.value = []
  } finally {
    releasesLoading.value = false
  }
}

/** 失败批次重试：服务端复用批次号与请购单幂等键，不会重复建单 */
async function retryRelease(docNo: string) {
  releasing.value = true
  try {
    const data = await mrpApi.release({ releaseNo: docNo }) as any
    releaseResult.value = data
    resultDialog.value = true
    ElMessage.success(`批次 ${data.docNo} 重试完成`)
    await openReleases()
    await load()
  } catch (e: any) {
    ElMessage.error(e?.message || '重试失败')
  } finally {
    releasing.value = false
  }
}

function goWorkOrders() {
  resultDialog.value = false
  router.push('/execution/wo')
}

onMounted(() => {
  load()
})
</script>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  row-gap: 8px;
}

.tip {
  margin-top: 12px;
}

.tip-line {
  line-height: 1.7;
}

.stats {
  display: flex;
  gap: 32px;
  margin: 16px 0;
  flex-wrap: wrap;
}

.stat-title {
  color: var(--el-text-color-regular);
  font-size: 12px;
  margin-bottom: 6px;
}

.range-text {
  font-size: 15px;
  line-height: 1;
  color: var(--el-color-primary);
  font-weight: 600;
}

.qty {
  font-weight: 600;
}

/* M116 列合并后的排版：一格多行靠小字号与缩进区分主次，不靠加列 */
.mat-code {
  font-family: var(--el-font-family-mono, ui-monospace, SFMono-Regular, Menlo, monospace);
  font-size: 12px;
  line-height: 1.25;
  color: var(--el-text-color-primary);
}

.mat-name {
  font-size: 12px;
  line-height: 1.25;
  color: var(--el-text-color-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.sup-cell {
  font-size: 12px;
  line-height: 1.25;
}

.sup-key {
  display: inline-block;
  width: 14px;
  margin-right: 4px;
  color: var(--el-text-color-placeholder);
}

.date-line {
  font-size: 12px;
  line-height: 1.3;
  white-space: nowrap;
  text-align: right;
}

.aux-line {
  display: flex;
  align-items: center;
  gap: 4px;
  justify-content: flex-end;
  line-height: 1.3;
}

.lead-text {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  white-space: nowrap;
}

.qty.net {
  color: var(--el-color-danger);
}

/* 批量取整后的建议下单量：与净需求同格第二行，免得再多一列把右边挤掉 */
.lot-line {
  font-size: 12px;
  line-height: 1.2;
  color: var(--el-color-warning);
  font-weight: 600;
}

.supply {
  color: var(--el-text-color-secondary);
}

.safety {
  color: var(--el-color-warning);
  font-weight: 600;
}

/* 后续到货：只是提示「买了没到」，不能当本行供给 */
.later {
  color: var(--el-color-warning);
  font-style: italic;
}

/* 需求日缺失：这行仍要落单，但必须让人看见它是「按空交期」处理的 */
.due-missing {
  color: var(--el-color-warning);
}

/* 建议下单日（M24-G）：颜色只由后端三态决定，前端不做第二套判断 */
.order-date.overdue {
  color: var(--el-color-danger);
  font-weight: 600;
}

.order-date.soon {
  color: var(--el-color-warning);
  font-weight: 600;
}

.order-tag {
  margin-left: 4px;
  transform: scale(0.85);
}

.fence {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  margin-left: 16px;
}

.fence-label {
  font-size: 13px;
  color: var(--el-text-color-regular);
}

.fence-unit {
  font-size: 13px;
  color: var(--el-text-color-regular);
}

.fence-hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  border-bottom: 1px dashed var(--el-border-color);
  cursor: help;
}

.skip-fenced {
  color: var(--el-color-warning);
}

.skip-bad {
  color: var(--el-color-danger);
}

.hint {
  margin-top: 16px;
  padding: 12px;
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.7;
}
</style>
