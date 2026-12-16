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
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.MaterialIssueLineMapper;
import com.yichen.mes.execution.mapper.MaterialIssueMapper;
import com.yichen.mes.execution.service.MaterialVarianceService;
import com.yichen.mes.execution.service.WorkOrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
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
    private static final String ACTIVE = "ACTIVE";
    private static final BigDecimal ZERO = BigDecimal.ZERO;

    private final WorkOrderService workOrderService;
    private final BomService bomService;
    private final MaterialIssueMapper issueMapper;
    private final MaterialIssueLineMapper issueLineMapper;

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

        Map<Long, Agg> actual = actualByMaterial(order.getId());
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
                row.setNetQty(net);
                row.setVariance(variance);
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
            extra.setNetQty(agg.issued.subtract(agg.returned));
            view.getExtraLines().add(extra);
        }
        return view;
    }

    /** 工单已发料行按物料汇总（红冲/取消的单据整单不计，与倒冲累计口径一致） */
    private Map<Long, Agg> actualByMaterial(Long workOrderId) {
        List<MaterialIssue> docs = issueMapper.selectList(Wrappers.<MaterialIssue>lambdaQuery()
                .eq(MaterialIssue::getWorkOrderId, workOrderId)
                .eq(MaterialIssue::getStatus, ISSUED));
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
        }
        return sums;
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
    }
}
