package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.base.dto.BomLineView;
import com.yichen.mes.base.entity.Bom;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.base.support.BomQty;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MaterialVarianceView;
import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.entity.MaterialIssueLine;
import com.yichen.mes.execution.entity.MaterialReturn;
import com.yichen.mes.execution.entity.MaterialReturnLine;
import com.yichen.mes.execution.entity.MaterialScrap;
import com.yichen.mes.execution.entity.MaterialScrapLine;
import com.yichen.mes.execution.entity.ReturnReasons;
import com.yichen.mes.execution.entity.ScrapReasons;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.MaterialIssueLineMapper;
import com.yichen.mes.execution.mapper.MaterialIssueMapper;
import com.yichen.mes.execution.mapper.MaterialReturnLineMapper;
import com.yichen.mes.execution.mapper.MaterialReturnMapper;
import com.yichen.mes.execution.mapper.MaterialScrapLineMapper;
import com.yichen.mes.execution.mapper.MaterialScrapMapper;
import com.yichen.mes.execution.service.MaterialVarianceService;
import com.yichen.mes.execution.service.WorkOrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 工单用料差异实现。
 * <p>
 * 只统计 {@code ISSUED} 的领料单（含倒冲生成的 MB 单），红冲/取消的整单不计；
 * 每行取 issueQty 与 returned_qty，净耗 = 已发 − 已退，差异 = 净耗 − 标准需求。
 * 部分退料不会改变「已倒冲量」口径（见 docs/material-variance-design.md 第 2 节）。
 */
@Service
@RequiredArgsConstructor
public class MaterialVarianceServiceImpl implements MaterialVarianceService {

    private static final String ISSUED = "ISSUED";
    private static final String SCRAPPED = "SCRAPPED";
    private static final String ACTIVE = "ACTIVE";
    private static final BigDecimal ZERO = BigDecimal.ZERO;

    private final WorkOrderService workOrderService;
    private final BomService bomService;
    private final MaterialIssueMapper issueMapper;
    private final MaterialIssueLineMapper issueLineMapper;
    private final MaterialReturnMapper returnMapper;
    private final MaterialReturnLineMapper returnLineMapper;
    private final MaterialScrapMapper scrapMapper;
    private final MaterialScrapLineMapper scrapLineMapper;

    @Override
    public MaterialVarianceView byWorkOrder(Long workOrderId) {
        WorkOrder order = workOrderId == null ? null : workOrderService.getById(workOrderId);
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        MaterialVarianceView view = new MaterialVarianceView();
        view.setOrderId(order.getId());
        view.setOrderDocNo(order.getDocNo());
        view.setPlanQty(order.getPlanQty());

        // 已发料 / 退料共用同一批 ISSUED 领料单，避免重复查询
        List<MaterialIssue> docs = issuedDocs(order.getId());
        Map<Long, Agg> actual = actualByMaterial(docs);
        // M19：退料按原因拆分（行级 + 整单级共用一次聚合结果）
        Map<Long, Map<String, BigDecimal>> reasonSums = returnedByReason(docs);
        view.setReturnedByReason(sumAllReasons(reasonSums));
        // M20：报废按原因拆分（报废不动净耗，只单独呈现"损失了多少"）
        Map<Long, Map<String, BigDecimal>> scrapSums = scrappedByReason(docs);
        view.setScrappedByReason(toScrapReasonList(sumAllScrapReasons(scrapSums)));
        Set<Long> planned = new HashSet<>();

        Bom bom = resolveBom(order);
        if (bom != null) {
            view.setBomCode(bom.getCode());
            view.setBomVersion(bom.getBomVersion());
            BigDecimal planQty = order.getPlanQty() == null ? ZERO : order.getPlanQty();
            for (BomLineView line : bomService.detail(bom.getId()).getLines()) {
                if (!ACTIVE.equals(line.getStatus())) {
                    continue;
                }
                planned.add(line.getComponentMaterialId());
                MaterialVarianceView.Line row = new MaterialVarianceView.Line();
                row.setMaterialId(line.getComponentMaterialId());
                row.setMaterialCode(line.getMaterialCode());
                BigDecimal demand = BomQty.demand(line.getQtyPer(), line.getLossRate(), planQty, bom.getBaseQty());
                Agg agg = actual.getOrDefault(line.getComponentMaterialId(), new Agg());
                BigDecimal net = agg.issued.subtract(agg.returned);
                BigDecimal variance = net.subtract(demand);
                row.setDemandQty(demand);
                row.setIssuedQty(agg.issued);
                row.setReturnedQty(agg.returned);
                row.setReturnedByReason(toReasonList(reasonSums.get(line.getComponentMaterialId())));
                row.setScrappedQty(agg.scrapped);
                row.setScrappedByReason(toScrapReasonList(scrapSums.get(line.getComponentMaterialId())));
                row.setNetQty(net);
                row.setVariance(variance);
                applyCost(row, agg, variance);
                row.setBackflush(Boolean.TRUE.equals(line.getBackflush()));
                row.setVerdict(variance.compareTo(ZERO) > 0 ? "OVER"
                        : variance.compareTo(ZERO) < 0 ? "UNDER" : "MATCH");
                view.getLines().add(row);
            }
        }

        // BOM 外领料：只列出来，不参与差异判断（计划外用料本身就是要人去关注的）
        for (Map.Entry<Long, Agg> entry : actual.entrySet()) {
            if (planned.contains(entry.getKey())) {
                continue;
            }
            Agg agg = entry.getValue();
            MaterialVarianceView.Extra extra = new MaterialVarianceView.Extra();
            extra.setMaterialId(entry.getKey());
            extra.setMaterialCode(agg.materialCode);
            extra.setIssuedQty(agg.issued);
            extra.setReturnedQty(agg.returned);
            extra.setScrappedQty(agg.scrapped);
            extra.setNetQty(agg.issued.subtract(agg.returned));
            extra.setIssuedCostAmount(agg.issuedCost);
            extra.setReturnedCostAmount(agg.returnedCost);
            extra.setNetCostAmount(agg.issuedCost.subtract(agg.returnedCost));
            view.getExtraLines().add(extra);
        }
        summarizeCost(view);
        return view;
    }

    /**
     * 整单成本汇总（M21-B）。口径：
     *   - 已发/已退/净耗成本取 ERP 回传真值；
     *   - 差异金额与报废损失是**估算**（数量 × 行单位成本），UI 必须标"估算"；
     *   - costed=false 表示有领料但没成本（历史单未回填），此时金额整体不可信，界面显示"未回填"。
     */
    private void summarizeCost(MaterialVarianceView view) {
        BigDecimal issuedCost = ZERO;
        BigDecimal returnedCost = ZERO;
        BigDecimal varianceCost = ZERO;
        BigDecimal scrappedCost = ZERO;
        boolean costed = true;
        for (MaterialVarianceView.Line row : view.getLines()) {
            issuedCost = issuedCost.add(nullSafe(row.getIssuedCostAmount()));
            returnedCost = returnedCost.add(nullSafe(row.getReturnedCostAmount()));
            varianceCost = varianceCost.add(nullSafe(row.getVarianceCostAmount()));
            scrappedCost = scrappedCost.add(nullSafe(row.getScrappedCostAmount()));
            if (hasIssueWithoutCost(row.getIssuedQty(), row.getIssuedCostAmount())) {
                costed = false;
            }
        }
        for (MaterialVarianceView.Extra extra : view.getExtraLines()) {
            issuedCost = issuedCost.add(nullSafe(extra.getIssuedCostAmount()));
            returnedCost = returnedCost.add(nullSafe(extra.getReturnedCostAmount()));
            if (hasIssueWithoutCost(extra.getIssuedQty(), extra.getIssuedCostAmount())) {
                costed = false;
            }
        }
        view.setCosted(costed);
        view.setTotalIssuedCost(issuedCost);
        view.setTotalReturnedCost(returnedCost);
        view.setTotalNetCost(issuedCost.subtract(returnedCost));
        view.setTotalVarianceCost(varianceCost);
        view.setTotalScrappedCost(scrappedCost);
    }

    /** 有领料却没有成本 → 未回填（金额 0 与「没花钱」必须区分开） */
    private boolean hasIssueWithoutCost(BigDecimal issuedQty, BigDecimal issuedCost) {
        return issuedQty != null && issuedQty.signum() > 0
                && (issuedCost == null || issuedCost.signum() == 0);
    }

    /**
     * 行级成本：已发/已退是 ERP 真值，净耗成本是差额；
     * 单位成本 = 已发成本 / 已发数量（数量 0 或未回填给 null）；
     * 差异金额、报废损失按单位成本折算，属**估算**。
     */
    private void applyCost(MaterialVarianceView.Line row, Agg agg, BigDecimal variance) {
        row.setIssuedCostAmount(agg.issuedCost);
        row.setReturnedCostAmount(agg.returnedCost);
        row.setNetCostAmount(agg.issuedCost.subtract(agg.returnedCost));
        if (agg.issued.signum() > 0 && agg.issuedCost.signum() > 0) {
            BigDecimal unit = agg.issuedCost.divide(agg.issued, 6, RoundingMode.HALF_UP);
            row.setUnitCost(unit);
            row.setVarianceCostAmount(variance.multiply(unit).setScale(4, RoundingMode.HALF_UP));
            row.setScrappedCostAmount(agg.scrapped.multiply(unit).setScale(4, RoundingMode.HALF_UP));
        }
    }

    /** 工单已发料行按物料汇总（红冲/取消的单据整单不计，与倒冲累计口径一致） */
    private Map<Long, Agg> actualByMaterial(List<MaterialIssue> docs) {
        if (docs.isEmpty()) {
            return new HashMap<>();
        }
        Set<Long> ids = new HashSet<>();
        docs.forEach(doc -> ids.add(doc.getId()));
        List<MaterialIssueLine> lines = issueLineMapper.selectList(Wrappers.<MaterialIssueLine>lambdaQuery()
                .in(MaterialIssueLine::getIssueId, ids)
                .orderByAsc(MaterialIssueLine::getLineNo));
        Map<Long, Agg> sums = new LinkedHashMap<>();
        for (MaterialIssueLine line : lines) {
            Agg agg = sums.computeIfAbsent(line.getMaterialId(), key -> new Agg());
            agg.materialCode = line.getMaterialCode();
            agg.issued = agg.issued.add(nullSafe(line.getIssueQty()));
            agg.returned = agg.returned.add(nullSafe(line.getReturnedQty()));
            agg.scrapped = agg.scrapped.add(nullSafe(line.getScrappedQty()));
            agg.issuedCost = agg.issuedCost.add(nullSafe(line.getIssuedCostAmount()));
            agg.returnedCost = agg.returnedCost.add(nullSafe(line.getReturnedCostAmount()));
        }
        return sums;
    }

    /**
     * 工单退料按 (物料, 原因) 汇总（M19）。
     * <p>
     * 两次 in 查询而不是按物料循环：先按 issue_id 取出退料单 id，再取全部退料行。
     * 一张工单的退料单是个位数，不需要 join 的自定义 SQL。
     * 只统计 ISSUED 领料单名下的退料 —— 有退料记录的领料单本来就不允许整单红冲，两者天然互斥。
     */
    private Map<Long, Map<String, BigDecimal>> returnedByReason(List<MaterialIssue> docs) {
        if (docs.isEmpty()) {
            return new HashMap<>();
        }
        Set<Long> issueIds = new HashSet<>();
        docs.forEach(doc -> issueIds.add(doc.getId()));
        List<MaterialReturn> returns = returnMapper.selectList(Wrappers.<MaterialReturn>lambdaQuery()
                .in(MaterialReturn::getIssueId, issueIds));
        if (returns.isEmpty()) {
            return new HashMap<>();
        }
        Set<Long> returnIds = new HashSet<>();
        returns.forEach(r -> returnIds.add(r.getId()));
        List<MaterialReturnLine> lines = returnLineMapper.selectList(Wrappers.<MaterialReturnLine>lambdaQuery()
                .in(MaterialReturnLine::getReturnId, returnIds));
        Map<Long, Map<String, BigDecimal>> sums = new LinkedHashMap<>();
        for (MaterialReturnLine line : lines) {
            String reason = line.getReturnReason() == null ? ReturnReasons.OTHER : line.getReturnReason();
            sums.computeIfAbsent(line.getMaterialId(), key -> new LinkedHashMap<>())
                    .merge(reason, nullSafe(line.getQty()), BigDecimal::add);
        }
        return sums;
    }

    /** 整单级：把各物料的按原因汇总再合并一次 */
    private List<MaterialVarianceView.ReasonQty> sumAllReasons(Map<Long, Map<String, BigDecimal>> reasonSums) {
        Map<String, BigDecimal> total = new LinkedHashMap<>();
        reasonSums.values().forEach(byReason ->
                byReason.forEach((reason, qty) -> total.merge(reason, qty, BigDecimal::add)));
        return toReasonList(total);
    }

    /**
     * 工单报废按 (物料, 原因) 汇总（M20）：只看 SCRAPPED 的报废单，冲销单不计。
     * 与退料同样两次 in 查询，不写 join。
     */
    private Map<Long, Map<String, BigDecimal>> scrappedByReason(List<MaterialIssue> docs) {
        if (docs.isEmpty()) {
            return new HashMap<>();
        }
        Set<Long> issueIds = new HashSet<>();
        docs.forEach(doc -> issueIds.add(doc.getId()));
        List<MaterialScrap> scraps = scrapMapper.selectList(Wrappers.<MaterialScrap>lambdaQuery()
                .in(MaterialScrap::getIssueId, issueIds)
                .eq(MaterialScrap::getStatus, SCRAPPED));
        if (scraps.isEmpty()) {
            return new HashMap<>();
        }
        Set<Long> scrapIds = new HashSet<>();
        scraps.forEach(s -> scrapIds.add(s.getId()));
        List<MaterialScrapLine> lines = scrapLineMapper.selectList(Wrappers.<MaterialScrapLine>lambdaQuery()
                .in(MaterialScrapLine::getScrapId, scrapIds));
        Map<Long, Map<String, BigDecimal>> sums = new LinkedHashMap<>();
        for (MaterialScrapLine line : lines) {
            String reason = line.getScrapReason() == null ? ScrapReasons.OTHER : line.getScrapReason();
            sums.computeIfAbsent(line.getMaterialId(), key -> new LinkedHashMap<>())
                    .merge(reason, nullSafe(line.getQty()), BigDecimal::add);
        }
        return sums;
    }

    private Map<String, BigDecimal> sumAllScrapReasons(Map<Long, Map<String, BigDecimal>> reasonSums) {
        Map<String, BigDecimal> total = new LinkedHashMap<>();
        reasonSums.values().forEach(byReason ->
                byReason.forEach((reason, qty) -> total.merge(reason, qty, BigDecimal::add)));
        return total;
    }

    /** 报废按 ScrapReasons 顺序输出（来料不良 → 加工损坏 → 试验消耗 → 其他） */
    private List<MaterialVarianceView.ReasonQty> toScrapReasonList(Map<String, BigDecimal> byReason) {
        List<MaterialVarianceView.ReasonQty> rows = new ArrayList<>();
        if (byReason == null || byReason.isEmpty()) {
            return rows;
        }
        for (String code : ScrapReasons.codes()) {
            BigDecimal qty = byReason.get(code);
            if (qty == null || qty.compareTo(ZERO) == 0) {
                continue;
            }
            MaterialVarianceView.ReasonQty row = new MaterialVarianceView.ReasonQty();
            row.setReason(code);
            row.setReasonLabel(ScrapReasons.label(code));
            row.setQty(qty);
            rows.add(row);
        }
        return rows;
    }

    /** 按字典顺序输出（料废 → 工艺变更 → 超领退回 → 其他），让「损失」永远排前面 */
    private List<MaterialVarianceView.ReasonQty> toReasonList(Map<String, BigDecimal> byReason) {
        List<MaterialVarianceView.ReasonQty> rows = new ArrayList<>();
        if (byReason == null || byReason.isEmpty()) {
            return rows;
        }
        for (String code : ReturnReasons.codes()) {
            BigDecimal qty = byReason.get(code);
            if (qty == null || qty.compareTo(ZERO) == 0) {
                continue;
            }
            MaterialVarianceView.ReasonQty row = new MaterialVarianceView.ReasonQty();
            row.setReason(code);
            row.setReasonLabel(ReturnReasons.label(code));
            row.setQty(qty);
            rows.add(row);
        }
        return rows;
    }

    /** 本工单已发料（ISSUED）的领料单 */
    private List<MaterialIssue> issuedDocs(Long workOrderId) {
        return issueMapper.selectList(Wrappers.<MaterialIssue>lambdaQuery()
                .eq(MaterialIssue::getWorkOrderId, workOrderId)
                .eq(MaterialIssue::getStatus, ISSUED));
    }

    private Bom resolveBom(WorkOrder order) {
        if (order.getBomId() != null) {
            return bomService.getById(order.getBomId());
        }
        return order.getProductMaterialId() == null
                ? null : bomService.findActiveByProduct(order.getProductMaterialId());
    }

    private BigDecimal nullSafe(BigDecimal value) {
        return value == null ? ZERO : value;
    }

    private static class Agg {

        private String materialCode;

        private BigDecimal issued = ZERO;

        private BigDecimal returned = ZERO;

        private BigDecimal scrapped = ZERO;

        /** M21-B：已发成本 / 已退成本（ERP 回传，历史单为 0） */
        private BigDecimal issuedCost = ZERO;

        private BigDecimal returnedCost = ZERO;
    }
}
