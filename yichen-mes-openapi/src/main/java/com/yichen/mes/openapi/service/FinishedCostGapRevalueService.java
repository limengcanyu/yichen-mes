package com.yichen.mes.openapi.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.CostGapRevalueRequest;
import com.yichen.mes.openapi.dto.CostGapRevalueResult;
import com.yichen.mes.openapi.dto.CostGapRevalueRow;
import com.yichen.mes.openapi.dto.ErpReceiptBreakdown;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 完工成本收口（M125）：把「ERP 完工入库流水没拆出材料/人工/费用」的工单批量补一次重估。
 *
 * <p>为什么需要独立入口而不是扩大自动重估：
 * <ul>
 *   <li>自动重估（{@code tryAutoRevalue}）在金额一致时跳过——它不能为了「补分项」反复刷
 *       {@code COST_ADJUST}，那是噪音；</li>
 *   <li>而「补分项」必须发请求才能触发：ERP 在「目标金额一致（SKIPPED）」分支里才会回填三列，
 *       只改金额、不改分项。</li>
 * </ul>
 *
 * <p>所以这里做成「一次运维动作」：先问 ERP 哪些工单缺分项（一次性，最多 100 个一批），
 * 只对它们推重估；{@code dryRun} 只出计划。**金额一致时 ERP 走 SKIPPED，账一分不动**，
 * 因此这轮不会改变 {@code wipDiff}——真机验收就拿它当反向证明。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FinishedCostGapRevalueService {

    private static final String STATUS_COMPLETED = "COMPLETED";
    /** 与 client 的分批上限一致：一次问 100 个工单号 */
    private static final int BREAKDOWNS_BATCH = 100;

    /** 与 ERP InvCostAdjustService.MIN_DIFF 同口径：差额小于 1 分钱视为「金额已一致」 */
    private static final BigDecimal AMOUNT_TOLERANCE = new BigDecimal("0.01");

    private final WorkOrderMapper workOrderMapper;
    private final FinishedCostRevaluator revaluator;
    private final ErpOpenApiClient client;
    private final ErpIntegrationProperties properties;

    public CostGapRevalueResult run(CostGapRevalueRequest request) {
        CostGapRevalueResult result = new CostGapRevalueResult();
        result.setDryRun(request != null && request.isDryRun());
        List<WorkOrder> orders = orders(request == null ? null : request.getDocNos());
        result.setScanned(orders.size());

        List<String> docNos = orders.stream().map(WorkOrder::getDocNo).filter(StringUtils::hasText).toList();
        Map<String, ErpReceiptBreakdown> before = breakdowns(docNos);
        long unsplitBefore = 0L;
        BigDecimal unsplitAmountBefore = BigDecimal.ZERO;
        for (ErpReceiptBreakdown row : before.values()) {
            unsplitBefore += row.getUnsplitCount();
            unsplitAmountBefore = unsplitAmountBefore.add(
                    row.getUnsplitAmount() == null ? BigDecimal.ZERO : row.getUnsplitAmount());
        }
        result.setUnsplitBefore(unsplitBefore);
        result.setUnsplitAmountBefore(unsplitAmountBefore);

        List<CostGapRevalueRow> rows = new ArrayList<>();
        int revalued = 0;
        int skipped = 0;
        int failed = 0;
        Set<String> revaluedDocs = new LinkedHashSet<>();
        for (WorkOrder order : orders) {
            CostGapRevalueRow row = new CostGapRevalueRow();
            row.setDocNo(order.getDocNo());
            row.setFinishedCostAmount(order.getFinishedCostAmount());
            ErpReceiptBreakdown breakdown = before.get(order.getDocNo());
            row.setUnsplitCount(breakdown == null ? 0 : breakdown.getUnsplitCount());
            row.setUnsplitAmount(breakdown == null ? BigDecimal.ZERO : breakdown.getUnsplitAmount());

            if (!STATUS_COMPLETED.equals(order.getStatus())) {
                row.setAction("SKIP");
                row.setReason("工单未完工，没有完工入库成本可重估");
                skipped++;
                rows.add(row);
                continue;
            }
            BigDecimal target = revaluator.targetAmount(order);
            if (target == null) {
                row.setAction("SKIP");
                row.setReason("材料成本未归集（有领料行成本仍为 0，或净额为 0 / 已全额退回）");
                skipped++;
                rows.add(row);
                continue;
            }
            row.setAmount(target);
            // 预检：ERP 侧压根没有这张单的完工入库流水（事件没送到 / 已撤回）时，重估必然 10004。
            // 用只读清单先行判掉，dryRun 的计划才和实跑结论一致（否则会「计划重估 2 张、执行 0 张」），
            // 也省掉一次注定失败的写调用。
            if (breakdown == null || breakdown.getReceiptCount() <= 0) {
                row.setAction("SKIP");
                row.setReason("ERP 侧没有这张单的完工入库流水（完工事件可能未送达或已撤回），本单无可补分项");
                skipped++;
                rows.add(row);
                continue;
            }
            // 容差取 0.01，与 ERP 的 MIN_DIFF 同口径：差几分钱以内 ERP 会判 SKIPPED（不动账），
            // 若这里按精确比较标成「将重估」，用户会看到「计划 2 张、执行 0 张」的自相矛盾
            boolean amountDiffers = order.getFinishedCostAmount() == null
                    || order.getFinishedCostAmount().subtract(target).abs().compareTo(AMOUNT_TOLERANCE) >= 0;
            boolean unsplit = row.getUnsplitCount() > 0;
            if (!amountDiffers && !unsplit) {
                row.setAction("SKIP");
                row.setReason("金额已一致且分项齐全，无需处理");
                skipped++;
                rows.add(row);
                continue;
            }
            row.setReason(amountDiffers
                    ? "按当前归集重估（目标 " + target.stripTrailingZeros().toPlainString() + "）"
                    : "金额已一致，但 ERP 入库缺分项：推一次 SKIPPED 重估以回填三列");
            if (result.isDryRun()) {
                row.setAction("REVALUE");
                revalued++;
                rows.add(row);
                continue;
            }
            try {
                FinishedCostRevaluator.Result pushed = revaluator.push(order);
                if (pushed.revalued()) {
                    row.setAction("REVALUE");
                    revalued++;
                    revaluedDocs.add(order.getDocNo());
                } else {
                    row.setAction("SKIP");
                    row.setReason(pushed.message());
                    skipped++;
                }
            } catch (RuntimeException e) {
                // ERP 侧根本查不到这张单的完工入库流水（NOT_FOUND）：不是我方算错，而是完工事件没送到 /
                // 被撤回，用户该去看 outbox 死信而不是在这条链路上重试。归 SKIP 并点明去向，
                // 否则「失败 2」会让人以为重试几次就能好。
                if (e instanceof BusinessException be
                        && be.getCode() == ErrorCode.ERP_DATA_NOT_FOUND.getCode()) {
                    row.setAction("SKIP");
                    row.setReason("ERP 侧没有这张单的完工入库流水（完工事件可能未送达或已撤回），本单无可补分项");
                    skipped++;
                } else {
                    row.setAction("FAIL");
                    row.setReason(e.getMessage());
                    failed++;
                    log.warn("工单 {} 成本收口失败：{}", order.getDocNo(), e.getMessage());
                }
            }
            rows.add(row);
        }

        result.setRows(rows);
        result.setRevalued(revalued);
        result.setSkipped(skipped);
        result.setFailed(failed);

        // 实跑后再问一次：只有真的推过的那几张才有变化，其余直接用 before 的值
        Map<String, ErpReceiptBreakdown> after = result.isDryRun() || revaluedDocs.isEmpty()
                ? Map.of() : breakdowns(new ArrayList<>(revaluedDocs));
        long unsplitAfter = unsplitBefore;
        BigDecimal unsplitAmountAfter = unsplitAmountBefore;
        if (!after.isEmpty()) {
            unsplitAfter = 0L;
            unsplitAmountAfter = BigDecimal.ZERO;
            for (Map.Entry<String, ErpReceiptBreakdown> entry : before.entrySet()) {
                ErpReceiptBreakdown latest = after.getOrDefault(entry.getKey(), entry.getValue());
                unsplitAfter += latest.getUnsplitCount();
                unsplitAmountAfter = unsplitAmountAfter.add(
                        latest.getUnsplitAmount() == null ? BigDecimal.ZERO : latest.getUnsplitAmount());
            }
        }
        result.setUnsplitAfter(unsplitAfter);
        result.setUnsplitAmountAfter(unsplitAmountAfter);
        return result;
    }

    private List<WorkOrder> orders(List<String> docNos) {
        List<String> wanted = docNos == null ? List.of() : docNos.stream()
                .filter(StringUtils::hasText).map(String::trim).distinct().toList();
        var query = Wrappers.<WorkOrder>lambdaQuery();
        if (wanted.isEmpty()) {
            // 不点名 = 扫全部已完成工单（未完工的没有「完工入库成本」可收口，不必进清单）
            query.eq(WorkOrder::getStatus, STATUS_COMPLETED);
        } else {
            // 点了名就如实返回：未完工的也要出现在结果里并给出 SKIP 原因，
            // 否则用户点了一张没完工的单、清单里却没有它，会以为接口没生效
            query.in(WorkOrder::getDocNo, wanted);
        }
        return workOrderMapper.selectList(query);
    }

    private Map<String, ErpReceiptBreakdown> breakdowns(List<String> docNos) {
        Map<String, ErpReceiptBreakdown> map = new HashMap<>();
        if (docNos == null || docNos.isEmpty() || !properties.isEnabled()) {
            return map;
        }
        for (int i = 0; i < docNos.size(); i += BREAKDOWNS_BATCH) {
            List<String> batch = docNos.subList(i, Math.min(i + BREAKDOWNS_BATCH, docNos.size()));
            for (ErpReceiptBreakdown row : client.fetchReceiptBreakdowns(batch)) {
                if (row.getWorkOrderNo() != null) {
                    map.put(row.getWorkOrderNo(), row);
                }
            }
        }
        return map;
    }
}
