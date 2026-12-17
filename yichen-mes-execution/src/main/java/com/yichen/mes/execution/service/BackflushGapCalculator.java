package com.yichen.mes.execution.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.base.dto.BomLineView;
import com.yichen.mes.base.entity.Bom;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.base.support.BomQty;
import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.entity.MaterialIssueLine;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.MaterialIssueLineMapper;
import com.yichen.mes.execution.mapper.MaterialIssueMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 倒冲净投料与缺口的唯一实现（M18）。
 * <p>
 * 口径：净投料 = Σ(issue_qty − returned_qty)，只统计本工单「BACKFLUSH 且 ISSUED」的领料行。
 * 缺口 = BOM 标准需求 − 净投料，>0 才有缺口。
 * <p>
 * 为什么单独成类而不是放进 {@code BackflushServiceImpl}：那边已经注入 {@code WorkOrderService}（算末工序），
 * 工单完工校验再回头注入倒冲服务会形成构造器循环依赖；本类只依赖 BOM 与领料数据，两边都能安全注入。
 * <p>
 * 为什么退料要减少净投料：倒冲的语义是「把 BOM 标准需求投满」，不是「历史上一共扣过多少」。
 * 退了料说明没投进产品，后续报工应当补齐；若不减，缺口永远为 0，「缺口」这个指标就失去意义。
 */
@Component
@RequiredArgsConstructor
public class BackflushGapCalculator {

    private static final String BACKFLUSH = "BACKFLUSH";
    private static final String ISSUED = "ISSUED";
    private static final String ACTIVE = "ACTIVE";

    private final MaterialIssueMapper issueMapper;
    private final MaterialIssueLineMapper issueLineMapper;
    private final BomService bomService;

    /** 净投料：本工单所有已发料的倒冲领料行，按物料求 Σ(issue − returned) */
    public Map<Long, BigDecimal> netBackflushIssued(Long workOrderId) {
        if (workOrderId == null) {
            return Map.of();
        }
        List<MaterialIssue> docs = issueMapper.selectList(Wrappers.<MaterialIssue>lambdaQuery()
                .eq(MaterialIssue::getWorkOrderId, workOrderId)
                .eq(MaterialIssue::getIssueType, BACKFLUSH)
                .eq(MaterialIssue::getStatus, ISSUED));
        if (docs.isEmpty()) {
            return Map.of();
        }
        Set<Long> ids = docs.stream().map(MaterialIssue::getId).collect(Collectors.toSet());
        List<MaterialIssueLine> lines = issueLineMapper.selectList(Wrappers.<MaterialIssueLine>lambdaQuery()
                .in(MaterialIssueLine::getIssueId, ids));
        Map<Long, BigDecimal> sums = new HashMap<>();
        for (MaterialIssueLine line : lines) {
            BigDecimal net = nz(line.getIssueQty()).subtract(nz(line.getReturnedQty()));
            sums.merge(line.getMaterialId(), net, BigDecimal::add);
        }
        return new LinkedHashMap<>(sums);
    }

    /**
     * 整单缺口：只算生效 BOM 里开了倒冲的组件。
     * 不分工序——完工校验看的是整单总账，组件挂在中间工序且该工序报废未完工，缺口照样要算。
     * 无 BOM 或 BOM 非生效时返回空（没有标准需求就无所谓缺口）。
     */
    public List<Gap> gaps(WorkOrder order) {
        Bom bom = resolveBom(order);
        if (bom == null || !ACTIVE.equals(bom.getStatus())) {
            return List.of();
        }
        Map<Long, BigDecimal> net = netBackflushIssued(order.getId());
        List<Gap> gaps = new ArrayList<>();
        for (BomLineView line : bomService.detail(bom.getId()).getLines()) {
            if (!ACTIVE.equals(line.getStatus()) || !Boolean.TRUE.equals(line.getBackflush())) {
                continue;
            }
            BigDecimal demand = BomQty.demand(line.getQtyPer(), line.getLossRate(),
                    order.getPlanQty(), bom.getBaseQty());
            BigDecimal issued = net.getOrDefault(line.getComponentMaterialId(), BigDecimal.ZERO);
            BigDecimal gap = demand.subtract(issued);
            if (gap.compareTo(BigDecimal.ZERO) > 0) {
                gaps.add(new Gap(line.getComponentMaterialId(), line.getMaterialCode(), demand, issued, gap));
            }
        }
        return gaps;
    }

    /** 缺口的可读描述：「MAT-002 缺 2、MAT-003 缺 1.5」，空则返回空串 */
    public String describe(List<Gap> gaps) {
        return gaps.stream()
                .map(g -> (g.materialCode() == null ? String.valueOf(g.materialId()) : g.materialCode())
                        + " 缺 " + plain(g.gap()))
                .collect(Collectors.joining("、"));
    }

    public Bom resolveBom(WorkOrder order) {
        if (order == null) {
            return null;
        }
        if (order.getBomId() != null) {
            return bomService.getById(order.getBomId());
        }
        return order.getProductMaterialId() == null
                ? null : bomService.findActiveByProduct(order.getProductMaterialId());
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    /** 一个组件的缺口：需求、净投料、还缺多少 */
    public record Gap(Long materialId, String materialCode, BigDecimal demand, BigDecimal net, BigDecimal gap) {
    }
}
