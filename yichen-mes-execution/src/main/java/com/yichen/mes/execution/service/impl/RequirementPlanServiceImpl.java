package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.base.dto.BomExplodeLine;
import com.yichen.mes.base.entity.Bom;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.mapper.MaterialMapper;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.execution.dto.RequirementLine;
import com.yichen.mes.execution.dto.RequirementResult;
import com.yichen.mes.execution.dto.RequirementSkip;
import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.entity.MaterialIssueLine;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.MaterialIssueLineMapper;
import com.yichen.mes.execution.mapper.MaterialIssueMapper;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.execution.service.RequirementPlanService;
import com.yichen.mes.execution.stock.MaterialInTransitPort;
import com.yichen.mes.execution.stock.MaterialStockPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 净需求汇总（MRP 最小闭环）：需求只来自未完工工单的多级 BOM 展开，只对采购件下建议。
 *
 * <p>口径唯一：需求一律调 {@link BomService#explode}（内部走 BomQty.demand 逐层累乘），
 * 本类不重新乘数量，避免与 BOM 展开页/领料建议/齐套校验出现第二套公式。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RequirementPlanServiceImpl implements RequirementPlanService {

    /** 未完工状态 = 还会产生需求 */
    private static final List<String> OPEN_STATUSES =
            List.of("CREATED", "SCHEDULED", "RELEASED", "IN_PROGRESS", "ON_HOLD");

    private static final int SCALE = 4;

    private final WorkOrderMapper workOrderMapper;
    private final MaterialIssueMapper issueMapper;
    private final MaterialIssueLineMapper issueLineMapper;
    private final MaterialMapper materialMapper;
    private final BomService bomService;
    private final MaterialStockPort stockPort;
    private final MaterialInTransitPort inTransitPort;

    @Override
    public RequirementResult plan(List<String> statuses, LocalDateTime from, LocalDateTime to,
                                  boolean onlyShortage) {
        List<String> pool = (statuses == null || statuses.isEmpty()) ? OPEN_STATUSES : statuses;
        RequirementResult result = new RequirementResult();

        List<WorkOrder> orders = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                .in(WorkOrder::getStatus, pool)
                .ge(from != null, WorkOrder::getPlanStartTime, from)
                .le(to != null, WorkOrder::getPlanStartTime, to)
                .orderByAsc(WorkOrder::getPlanStartTime)
                .orderByAsc(WorkOrder::getId));
        result.setOrderCount(orders.size());
        if (orders.isEmpty()) {
            return result;
        }

        Map<Long, Agg> byMaterial = new LinkedHashMap<>();
        Map<Long, String> makeComponents = new LinkedHashMap<>();
        for (WorkOrder order : orders) {
            Bom bom = resolveBom(order);
            if (bom == null) {
                result.getSkipped().add(new RequirementSkip(order.getId(), order.getDocNo(), null, "NO_BOM",
                        "工单未配置 BOM，未计入需求"));
                continue;
            }
            List<BomExplodeLine> lines;
            try {
                // 工单引用的是下达时的 BOM 快照：即使它后来被归档，也照常按它展开
                lines = bomService.explode(bom.getId(), order.getPlanQty()).getLines();
            } catch (BusinessException e) {
                result.getSkipped().add(new RequirementSkip(order.getId(), order.getDocNo(), null, "BOM_ERROR",
                        "展开 BOM 失败：" + e.getMessage()));
                continue;
            }
            for (BomExplodeLine line : lines) {
                if (line.getMaterialId() == null || line.getMakeOrBuy() == null) {
                    continue;
                }
                if ("MAKE".equals(line.getMakeOrBuy())) {
                    makeComponents.putIfAbsent(line.getMaterialId(), line.getMaterialCode());
                    continue;
                }
                // 只认「挂在成品下的直接采购件」：更深层的采购件挂在自制半成品下，
                // 由那个半成品自己的工单负责，否则同一份需求会被父子两张单算两遍
                if (line.getLevel() == null || line.getLevel() != 1) {
                    continue;
                }
                Agg agg = byMaterial.computeIfAbsent(line.getMaterialId(), key -> new Agg(line));
                agg.demand = agg.demand.add(nz(line.getDemandQty()));
                agg.orderIds.add(order.getId());
            }
        }

        warnUncoveredMake(makeComponents, result);
        if (byMaterial.isEmpty()) {
            return result;
        }

        applyIssued(orders, byMaterial);
        Map<Long, Material> materials = loadMaterials(byMaterial.keySet());
        // 在途查不到 ≠ 没有在途：失败时打标记，别当 0 算（会重复下采购单）
        boolean inTransitUnknown = false;
        Map<Long, BigDecimal> inTransit = new HashMap<>();
        try {
            inTransit = inTransitPort.inTransit(new ArrayList<>(byMaterial.keySet()));
        } catch (RuntimeException e) {
            inTransitUnknown = true;
            log.warn("查询 ERP 采购在途失败，建议采购量暂不可用, err={}", e.getMessage());
        }

        List<RequirementLine> lines = new ArrayList<>();
        Set<String> unknownCodes = new HashSet<>();
        for (Map.Entry<Long, Agg> entry : byMaterial.entrySet()) {
            Agg agg = entry.getValue();
            Material material = materials.get(entry.getKey());

            BigDecimal demand = agg.demand.setScale(SCALE, RoundingMode.HALF_UP);
            BigDecimal issued = agg.issued.setScale(SCALE, RoundingMode.HALF_UP);
            BigDecimal open = demand.subtract(issued).max(BigDecimal.ZERO).setScale(SCALE, RoundingMode.HALF_UP);
            BigDecimal onHand = stockPort.onHandQty(entry.getKey());
            BigDecimal transit = inTransit.getOrDefault(entry.getKey(), BigDecimal.ZERO)
                    .setScale(SCALE, RoundingMode.HALF_UP);
            BigDecimal net = null;
            if (onHand != null && !inTransitUnknown) {
                onHand = onHand.setScale(SCALE, RoundingMode.HALF_UP);
                net = open.subtract(onHand).subtract(transit).max(BigDecimal.ZERO)
                        .setScale(SCALE, RoundingMode.HALF_UP);
            }
            BigDecimal price = material == null ? null : material.getPurchasePrice();
            BigDecimal amount = (net == null || price == null)
                    ? null : net.multiply(price).setScale(2, RoundingMode.HALF_UP);

            RequirementLine row = new RequirementLine();
            row.setMaterialId(entry.getKey());
            row.setMaterialCode(material == null ? agg.materialCode : material.getCode());
            row.setMaterialName(material == null ? agg.materialName : material.getName());
            row.setUnit(material == null ? agg.unit : material.getUnit());
            row.setDemandQty(demand);
            row.setIssuedQty(issued);
            row.setOnHandQty(onHand);
            row.setOpenDemandQty(open);
            row.setInTransitQty(transit);
            row.setInTransitUnknown(inTransitUnknown);
            row.setNetQty(net);
            row.setPurchasePrice(price);
            row.setAmount(amount);
            row.setOrderCount(agg.orderIds.size());
            row.setUnknown(onHand == null);
            if (onHand == null && row.getMaterialCode() != null) {
                unknownCodes.add(row.getMaterialCode());
            }
            if (onlyShortage && (net == null || net.compareTo(BigDecimal.ZERO) <= 0)) {
                continue;
            }
            lines.add(row);
        }

        lines.sort(Comparator
                .comparing(RequirementLine::getNetQty, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(row -> Objects.toString(row.getMaterialCode(), "")));
        BigDecimal amountTotal = lines.stream().map(RequirementLine::getAmount).filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2, RoundingMode.HALF_UP);

        result.setLines(lines);
        result.setLineCount(lines.size());
        result.setShortageCount((int) lines.stream()
                .filter(row -> row.getNetQty() != null && row.getNetQty().compareTo(BigDecimal.ZERO) > 0)
                .count());
        result.setUnknownCount((int) lines.stream().filter(row -> Boolean.TRUE.equals(row.getUnknown()))
                .count());
        result.setInTransitUnknownCount((int) lines.stream()
                .filter(row -> Boolean.TRUE.equals(row.getInTransitUnknown())).count());
        result.setAmountTotal(amountTotal);
        if (!unknownCodes.isEmpty()) {
            // 库存未知不是缺料，但必须让人看见"有几行没查到底"
            log.info("净需求：{} 个物料结存未知（ERP 不可用或未同步）", unknownCodes.size());
        }
        return result;
    }

    /** 自制半成品若还没有任何未完工工单，它下面的采购件需求无处归属，必须点名让人去展开子工单 */
    private void warnUncoveredMake(Map<Long, String> makeComponents, RequirementResult result) {
        if (makeComponents.isEmpty()) {
            return;
        }
        Set<Long> covered = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                        .in(WorkOrder::getStatus, OPEN_STATUSES)
                        .select(WorkOrder::getProductMaterialId))
                .stream().map(WorkOrder::getProductMaterialId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        makeComponents.forEach((materialId, code) -> {
            if (!covered.contains(materialId)) {
                result.getSkipped().add(new RequirementSkip(null, null, code, "MAKE_NO_ORDER",
                        "自制件 " + code + " 还没有未完工工单，其下的采购件需求未计入（先在工单页「展开子工单」）"));
            }
        });
    }

    /** 已发料净额：只认头与行都 ISSUED 的领料单，红冲/取消/草稿都不算 */
    private void applyIssued(List<WorkOrder> orders, Map<Long, Agg> byMaterial) {
        Set<Long> orderIds = orders.stream().map(WorkOrder::getId).collect(Collectors.toSet());
        List<MaterialIssue> issues = issueMapper.selectList(Wrappers.<MaterialIssue>lambdaQuery()
                .in(MaterialIssue::getWorkOrderId, orderIds)
                .eq(MaterialIssue::getStatus, "ISSUED"));
        if (issues.isEmpty()) {
            return;
        }
        Set<Long> issueIds = issues.stream().map(MaterialIssue::getId).collect(Collectors.toSet());
        for (MaterialIssueLine line : issueLineMapper.selectList(Wrappers.<MaterialIssueLine>lambdaQuery()
                .in(MaterialIssueLine::getIssueId, issueIds)
                .eq(MaterialIssueLine::getStatus, "ISSUED"))) {
            Agg agg = line.getMaterialId() == null ? null : byMaterial.get(line.getMaterialId());
            if (agg == null) {
                continue;
            }
            agg.issued = agg.issued.add(nz(line.getIssueQty()).subtract(nz(line.getReturnedQty())));
        }
    }

    private Map<Long, Material> loadMaterials(Set<Long> erpMaterialIds) {
        if (erpMaterialIds.isEmpty()) {
            return new HashMap<>();
        }
        return materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                        .in(Material::getErpMaterialId, erpMaterialIds))
                .stream().collect(Collectors.toMap(Material::getErpMaterialId, Function.identity(),
                        (a, b) -> a));
    }

    private Bom resolveBom(WorkOrder order) {
        if (order.getBomId() != null) {
            return bomService.getById(order.getBomId());
        }
        return order.getProductMaterialId() == null
                ? null : bomService.findActiveByProduct(order.getProductMaterialId());
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /** 物料维度的累加器（只在本类内部用） */
    private static final class Agg {

        private final String materialCode;
        private final String materialName;
        private final String unit;
        private BigDecimal demand = BigDecimal.ZERO;
        private BigDecimal issued = BigDecimal.ZERO;
        private final Set<Long> orderIds = new HashSet<>();

        private Agg(BomExplodeLine line) {
            this.materialCode = line.getMaterialCode();
            this.materialName = line.getMaterialName();
            this.unit = line.getUnit();
        }
    }
}
