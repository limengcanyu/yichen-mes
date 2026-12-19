package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.base.dto.BomExplodeLine;
import com.yichen.mes.base.dto.BomExplodeResult;
import com.yichen.mes.base.entity.Bom;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.mapper.BomMapper;
import com.yichen.mes.base.mapper.MaterialMapper;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MrpLine;
import com.yichen.mes.execution.dto.MrpResult;
import com.yichen.mes.execution.dto.MrpSkip;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.execution.service.MrpPlanService;
import com.yichen.mes.execution.stock.MaterialInTransitPort;
import com.yichen.mes.execution.stock.MaterialStockSummaryPort;
import com.yichen.mes.execution.stock.SalesDemandLine;
import com.yichen.mes.execution.stock.SalesDemandPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * MRP：销售订单待交行 → 按物料合并 → 逐层 BOM 展开 → 自制件 / 采购件两张清单。
 *
 * <p><b>毛需求（M24-A）</b>：不减任何供给。展开一律走 {@link BomService#explode}，本类不重写用量公式。
 *
 * <p><b>净需求（M24-B/D）</b>：{@code 净需求 = max(0, 毛需求 + 安全库存 − 供给)}，供给抵减三类——
 * 安全库存是需求侧加项（不是从供给里扣），页面上能一眼核对；时间围栏只影响落单，不影响这里的数值。
 * 现库存（ERP 跨仓可用量，MAKE/BUY 都抵）、采购在途（仅 BUY）、在制余量（仅 MAKE）。
 * 未知（库存/在途查不到）时 {@code netQty=null}，<b>绝不能当 0 抵减</b>（会重复采购），
 * 也不能用毛需求顶替（会被读成「库存为 0」）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MrpPlanServiceImpl implements MrpPlanService {

    private static final int DEFAULT_WINDOW_DAYS = 30;

    private static final int MAX_WINDOW_DAYS = 180;

    private static final int MAX_PATHS = 3;

    /** 落单围栏上限（天）：再长就没意义了，越界当参数错误 */
    private static final int MAX_FENCE_DAYS = 365;

    /** 在制只算已下达工单：CREATED/SCHEDULED 未下达、COMPLETED/CLOSED/CANCELED 不再产出 */
    private static final List<String> WIP_STATUSES = List.of("RELEASED", "IN_PROGRESS", "ON_HOLD");

    /** 已计划工单状态（M24-C）：与 WIP_STATUSES 互斥，落单生成的草稿落在这一边 */
    private static final List<String> PLANNED_STATUSES = List.of("CREATED", "SCHEDULED");

    private static final String UNKNOWN_STOCK = "STOCK";

    private static final String UNKNOWN_IN_TRANSIT = "IN_TRANSIT";

    private final SalesDemandPort salesDemandPort;
    private final MaterialStockSummaryPort stockSummaryPort;
    private final MaterialInTransitPort inTransitPort;
    private final BomService bomService;
    private final BomMapper bomMapper;
    private final WorkOrderMapper workOrderMapper;
    private final MaterialMapper materialMapper;

    @Override
    public MrpResult salesDemand(LocalDate from, LocalDate to) {
        return expand(from, to);
    }

    @Override
    public MrpResult netDemand(LocalDate from, LocalDate to, Integer fenceDays) {
        MrpResult result = expand(from, to);
        result.setNetMode(true);
        int fence = normalizeFence(fenceDays);
        result.setFenceDays(fence);
        // 需求本身未知时没有可抵减的对象，直接返回（erpMissing 已置）
        if (result.isErpMissing()) {
            return result;
        }
        applySupply(result, fence);
        return result;
    }

    /** 围栏只接受 0..MAX_FENCE_DAYS，越界按参数错误处理（不能静默当 0，否则人会以为围栏生效了） */
    private int normalizeFence(Integer fenceDays) {
        if (fenceDays == null) {
            return 0;
        }
        if (fenceDays < 0 || fenceDays > MAX_FENCE_DAYS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "落单围栏天数必须在 0–" + MAX_FENCE_DAYS + " 之间");
        }
        return fenceDays;
    }

    // ---------------- 展开（毛需求，M24-A） ----------------

    private MrpResult expand(LocalDate from, LocalDate to) {
        LocalDate start = from != null ? from : LocalDate.now();
        LocalDate end = to != null ? to : start.plusDays(DEFAULT_WINDOW_DAYS);
        if (end.isBefore(start)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "结束日期不能早于开始日期");
        }
        if (start.plusDays(MAX_WINDOW_DAYS).isBefore(end)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "查询区间最长 " + MAX_WINDOW_DAYS + " 天，请缩小区间");
        }

        MrpResult result = new MrpResult();
        result.setFrom(start);
        result.setTo(end);

        List<SalesDemandLine> demands = salesDemandPort.openSalesItems(start, end);
        if (demands == null) {
            result.setErpMissing(true);
            result.setMessage("ERP 未配置或暂时不可用，销售需求未知");
            return result;
        }
        result.setDemandLineCount(demands.size());

        // 1) 顶层按物料合并：数量相加、交期取最早、订单号全部保留
        Map<Long, TopDemand> tops = new LinkedHashMap<>();
        Set<String> orderNos = new LinkedHashSet<>();
        for (SalesDemandLine line : demands) {
            if (line.getMaterialId() == null || line.getOpenQty() == null
                    || line.getOpenQty().signum() <= 0) {
                continue;
            }
            TopDemand top = tops.computeIfAbsent(line.getMaterialId(), id -> new TopDemand(line));
            top.qty = top.qty.add(line.getOpenQty());
            if (line.getDeliveryDate() != null
                    && (top.earliest == null || line.getDeliveryDate().isBefore(top.earliest))) {
                top.earliest = line.getDeliveryDate();
            }
            if (StringUtils.hasText(line.getOrderNo())) {
                top.orderNos.add(line.getOrderNo());
                orderNos.add(line.getOrderNo());
            }
            if (top.code == null && line.getMaterialCode() != null) {
                top.code = line.getMaterialCode();
            }
            if (top.name == null && line.getMaterialName() != null) {
                top.name = line.getMaterialName();
            }
            if (top.unit == null && line.getUnit() != null) {
                top.unit = line.getUnit();
            }
        }
        result.setOrderCount(orderNos.size());

        // 2) 每个顶层物料各自展开（BOM 的 MAKE/BUY 判定与 explode 一致：有 ACTIVE BOM = MAKE）
        Map<Long, MrpLine> makeMap = new LinkedHashMap<>();
        Map<Long, MrpLine> buyMap = new LinkedHashMap<>();
        for (Map.Entry<Long, TopDemand> entry : tops.entrySet()) {
            Long materialId = entry.getKey();
            TopDemand top = entry.getValue();
            Bom bom = activeBom(materialId);
            if (bom == null) {
                // 没有 BOM：按采购处理（买来就卖），但必须留痕，不能静默当作「系统认为这是采购件」
                MrpLine buy = newLine(materialId, top);
                buy.setMinLevel(0);
                mergeLine(buyMap, buy, null);
                result.getNotes().add("物料 " + displayCode(top) + " 无生效 BOM，按采购处理；若为自制件请先建 BOM");
                continue;
            }
            List<BomExplodeLine> exploded;
            try {
                BomExplodeResult explode = bomService.explode(bom.getId(), top.qty);
                exploded = explode.getLines();
            } catch (BusinessException e) {
                result.getSkipped().add(new MrpSkip(displayCode(top), "BOM_ERROR",
                        "BOM 展开失败，未计入需求：" + e.getMessage()));
                continue;
            } catch (RuntimeException e) {
                log.warn("MRP 展开 BOM 失败：materialId={}, bomId={}", materialId, bom.getId(), e);
                result.getSkipped().add(new MrpSkip(displayCode(top), "BOM_ERROR",
                        "BOM 展开异常，未计入需求：" + e.getMessage()));
                continue;
            }
            // 顶层本身是自制件：需求 = 未交量（展开成功才落行，展开失败整体进 skipped）
            MrpLine root = newLine(materialId, top);
            root.setMinLevel(0);
            root.setBomId(bom.getId());
            root.setRoutingId(bom.getRoutingId());
            mergeLine(makeMap, root, null);

            for (BomExplodeLine line : exploded) {
                MrpLine row = new MrpLine();
                row.setMaterialId(line.getMaterialId());
                row.setMaterialCode(line.getMaterialCode());
                row.setMaterialName(line.getMaterialName());
                row.setUnit(line.getUnit());
                row.setDemandQty(line.getDemandQty());
                row.setMinLevel(line.getLevel());
                row.setEarliestDate(top.earliest);
                row.setOrderNos(new ArrayList<>(top.orderNos));
                row.setBomId(line.getBomId());
                row.setRoutingId(line.getRoutingId());
                if (line.getPath() != null) {
                    row.getPaths().add(line.getPath());
                }
                boolean make = "MAKE".equals(line.getMakeOrBuy());
                mergeLine(make ? makeMap : buyMap, row, top.earliest);
            }
        }

        List<MrpLine> makes = new ArrayList<>(makeMap.values());
        List<MrpLine> buys = new ArrayList<>(buyMap.values());
        makes.sort(Comparator.comparing(MrpLine::getMinLevel, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(l -> l.getMaterialCode() == null ? "" : l.getMaterialCode()));
        buys.sort(Comparator.comparing(l -> l.getMaterialCode() == null ? "" : l.getMaterialCode()));

        result.setMakeLines(makes);
        result.setBuyLines(buys);
        result.setMakeCount(makes.size());
        result.setBuyCount(buys.size());
        result.setMaterialCount(makes.size() + buys.size());
        return result;
    }

    // ---------------- 抵减（净需求，M24-B） ----------------

    /**
     * 供给抵减。顺序与口径见 docs/mrp-net-demand-design.md §3：
     * 自制件 = 库存 + 在制，采购件 = 库存 + 在途；未知置 null 而不是 0。
     */
    private void applySupply(MrpResult result, int fenceDays) {
        List<MrpLine> makes = result.getMakeLines();
        List<MrpLine> buys = result.getBuyLines();
        if (makes.isEmpty() && buys.isEmpty()) {
            return;
        }
        List<Long> allIds = new ArrayList<>(makes.size() + buys.size());
        for (MrpLine line : makes) {
            allIds.add(line.getMaterialId());
        }
        for (MrpLine line : buys) {
            allIds.add(line.getMaterialId());
        }
        List<Long> materialIds = allIds.stream().filter(Objects::nonNull).distinct().toList();

        // 0) 安全库存（M24-D）：物料同步镜像，恒为数值；物料没同步过来时 BOM 都展不开，不存在「未知」
        Map<Long, BigDecimal> safety = querySafetyStock(materialIds);

        // 1) 现库存（跨仓汇总）：null = 未知
        Map<Long, BigDecimal> stock = stockSummaryPort.availableByMaterials(materialIds);
        if (stock == null) {
            result.setStockUnknown(true);
        }

        // 2) 采购在途：只有存在采购件才查（自制件与在途无关，避免无谓请求）
        Map<Long, BigDecimal> inTransit = Map.of();
        if (!buys.isEmpty()) {
            List<Long> buyIds = buys.stream().map(MrpLine::getMaterialId)
                    .filter(Objects::nonNull).distinct().toList();
            try {
                Map<Long, BigDecimal> fetched = inTransitPort.inTransit(buyIds);
                if (fetched != null) {
                    inTransit = fetched;
                }
            } catch (RuntimeException e) {
                // 在途查不到只影响采购件；自制件照常算，不能整页拖成未知
                log.warn("MRP 查询采购在途失败，采购件净需求按未知处理：{}", e.getMessage());
                result.setInTransitUnknown(true);
            }
        }

        // 3) 在制余量 + 已计划量：只有自制件才查（本地库，失败直接抛，不静默）
        //    两者状态集互斥：CREATED/SCHEDULED 算已计划，RELEASED/IN_PROGRESS/ON_HOLD 算在制；
        //    取消/关闭两边都不算 —— 否则取消了工单缺口也不会重新暴露。
        Map<Long, BigDecimal> wip = queryWip(makes);
        Map<Long, BigDecimal> planned = queryPlanned(makes);

        int shortage = 0;
        int satisfied = 0;
        int unknown = 0;
        int plannedCount = 0;
        for (MrpLine line : makes) {
            BigDecimal stockQty = stock == null ? null : nz(stock.get(line.getMaterialId()));
            line.setStockQty(stockQty);
            line.setWipQty(nz(wip.get(line.getMaterialId())));
            line.setPlannedQty(nz(planned.get(line.getMaterialId())));
            if (line.getPlannedQty().signum() > 0) {
                plannedCount++;
            }
            if (stockQty == null) {
                line.setUnknownReason(UNKNOWN_STOCK);
                unknown++;
                continue;
            }
            BigDecimal safetyQty = nz(safety.get(line.getMaterialId()));
            line.setSafetyStockQty(safetyQty);
            BigDecimal supply = stockQty.add(line.getWipQty()).add(line.getPlannedQty());
            line.setSupplyQty(supply);
            line.setNetQty(nonNegative(line.getDemandQty().add(safetyQty).subtract(supply)));
            if (line.getNetQty().signum() > 0) {
                shortage++;
            } else {
                satisfied++;
            }
        }
        for (MrpLine line : buys) {
            BigDecimal stockQty = stock == null ? null : nz(stock.get(line.getMaterialId()));
            line.setStockQty(stockQty);
            BigDecimal transitQty = result.isInTransitUnknown() ? null
                    : nz(inTransit.get(line.getMaterialId()));
            line.setInTransitQty(transitQty);
            if (stockQty == null) {
                // 库存未知更基础：即使有在途也说不清净需求
                line.setUnknownReason(UNKNOWN_STOCK);
                unknown++;
                continue;
            }
            if (transitQty == null) {
                line.setUnknownReason(UNKNOWN_IN_TRANSIT);
                unknown++;
                continue;
            }
            BigDecimal safetyQty = nz(safety.get(line.getMaterialId()));
            line.setSafetyStockQty(safetyQty);
            BigDecimal supply = stockQty.add(transitQty);
            line.setSupplyQty(supply);
            line.setNetQty(nonNegative(line.getDemandQty().add(safetyQty).subtract(supply)));
            if (line.getNetQty().signum() > 0) {
                shortage++;
            } else {
                satisfied++;
            }
        }
        result.setShortageCount(shortage);
        result.setSatisfiedCount(satisfied);
        result.setUnknownCount(unknown);
        result.setPlannedCount(plannedCount);
        // 围栏只做统计：净需求数值不受影响（远期缺口照常显示），围栏在落单入口生效
        LocalDate fenceEnd = fenceDays > 0 ? LocalDate.now().plusDays(fenceDays) : null;
        int fenced = 0;
        int releaseable = 0;
        for (MrpLine line : concat(makes, buys)) {
            if (line.getNetQty() == null || line.getNetQty().signum() <= 0) {
                continue;
            }
            boolean outside = fenceEnd != null && line.getEarliestDate() != null
                    && line.getEarliestDate().isAfter(fenceEnd);
            if (outside) {
                fenced++;
            } else {
                // 可落单 = 有缺口 + 供给已知 + 在围栏内（缺需求日的行仍算可落单，落单时会单独跳过）
                releaseable++;
            }
        }
        result.setFencedCount(fenced);
        // 可落单 = 有缺口且供给已知：未知行禁止落单（否则可能与既有供给重复）
        result.setReleaseableCount(releaseable);
    }

    /** 安全库存：从物料同步镜像批量取（erpMaterialId → safetyStock），查不到按 0 */
    private Map<Long, BigDecimal> querySafetyStock(List<Long> materialIds) {
        if (materialIds.isEmpty()) {
            return Map.of();
        }
        List<Material> rows = materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                .in(Material::getErpMaterialId, materialIds)
                .select(Material::getErpMaterialId, Material::getSafetyStock));
        Map<Long, BigDecimal> map = new HashMap<>();
        for (Material m : rows) {
            if (m.getErpMaterialId() != null && m.getSafetyStock() != null) {
                map.put(m.getErpMaterialId(), m.getSafetyStock());
            }
        }
        return map;
    }

    private static List<MrpLine> concat(List<MrpLine> a, List<MrpLine> b) {
        List<MrpLine> all = new ArrayList<>(a.size() + b.size());
        all.addAll(a);
        all.addAll(b);
        return all;
    }

    /** 在制余量：已下达工单 plan − 完工 − 报废，下限 0；同一物料多张工单相加 */
    private Map<Long, BigDecimal> queryWip(List<MrpLine> makes) {
        return remainByStatus(makes, WIP_STATUSES);
    }

    /** 已计划量（M24-C）：草稿/已排程工单的剩余量，与在制状态集互斥，避免重复落单 */
    private Map<Long, BigDecimal> queryPlanned(List<MrpLine> makes) {
        return remainByStatus(makes, PLANNED_STATUSES);
    }

    /** 按状态集汇总工单余量 plan − 完工 − 报废（下限 0） */
    private Map<Long, BigDecimal> remainByStatus(List<MrpLine> makes, List<String> statuses) {
        List<Long> ids = makes.stream().map(MrpLine::getMaterialId)
                .filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<WorkOrder> orders = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                .in(WorkOrder::getProductMaterialId, ids)
                .in(WorkOrder::getStatus, statuses)
                .select(WorkOrder::getProductMaterialId, WorkOrder::getPlanQty,
                        WorkOrder::getProducedQty, WorkOrder::getScrapQty));
        Map<Long, BigDecimal> map = new HashMap<>();
        for (WorkOrder order : orders) {
            BigDecimal remain = nz(order.getPlanQty())
                    .subtract(nz(order.getProducedQty()))
                    .subtract(nz(order.getScrapQty()));
            if (remain.signum() > 0) {
                map.merge(order.getProductMaterialId(), remain, BigDecimal::add);
            }
        }
        return map;
    }

    // ---------------- 私有方法 ----------------

    /** 同一物料在展开树里出现多次要合并：数量相加、层级取最浅、路径去重留 3 条 */
    private void mergeLine(Map<Long, MrpLine> target, MrpLine row, LocalDate earliest) {
        MrpLine exist = target.get(row.getMaterialId());
        if (exist == null) {
            row.setEarliestDate(earliest != null ? earliest : row.getEarliestDate());
            target.put(row.getMaterialId(), row);
            return;
        }
        exist.setDemandQty(exist.getDemandQty().add(row.getDemandQty()));
        if (row.getMinLevel() != null
                && (exist.getMinLevel() == null || row.getMinLevel() < exist.getMinLevel())) {
            exist.setMinLevel(row.getMinLevel());
        }
        if (exist.getEarliestDate() == null
                || (row.getEarliestDate() != null && row.getEarliestDate().isBefore(exist.getEarliestDate()))) {
            exist.setEarliestDate(row.getEarliestDate());
        }
        if (exist.getBomId() == null) {
            exist.setBomId(row.getBomId());
        }
        if (exist.getRoutingId() == null) {
            exist.setRoutingId(row.getRoutingId());
        }
        for (String orderNo : row.getOrderNos()) {
            if (!exist.getOrderNos().contains(orderNo)) {
                exist.getOrderNos().add(orderNo);
            }
        }
        for (String path : row.getPaths()) {
            if (exist.getPaths().size() >= MAX_PATHS) {
                break;
            }
            if (!exist.getPaths().contains(path)) {
                exist.getPaths().add(path);
            }
        }
    }

    private MrpLine newLine(Long materialId, TopDemand top) {
        MrpLine line = new MrpLine();
        line.setMaterialId(materialId);
        line.setMaterialCode(top.code);
        line.setMaterialName(top.name);
        line.setUnit(top.unit);
        line.setDemandQty(top.qty);
        line.setEarliestDate(top.earliest);
        line.setOrderNos(new ArrayList<>(top.orderNos));
        return line;
    }

    /** 生效 BOM：同一产品库层只允许一个 ACTIVE，仍按 id 取最新兜历史脏数据 */
    private Bom activeBom(Long materialId) {
        List<Bom> list = bomMapper.selectList(Wrappers.<Bom>lambdaQuery()
                .eq(Bom::getProductMaterialId, materialId)
                .eq(Bom::getStatus, "ACTIVE")
                .orderByDesc(Bom::getId)
                .last("LIMIT 1"));
        return list.isEmpty() ? null : list.get(0);
    }

    private String displayCode(TopDemand top) {
        return top.code != null ? top.code : String.valueOf(top.materialId);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal nonNegative(BigDecimal v) {
        return v.signum() < 0 ? BigDecimal.ZERO : v;
    }

    /** 顶层需求（按物料合并后的销售需求） */
    private static class TopDemand {
        private BigDecimal qty = BigDecimal.ZERO;
        private LocalDate earliest;
        private final Set<String> orderNos = new LinkedHashSet<>();
        private String code;
        private String name;
        private String unit;
        private final Long materialId;

        private TopDemand(SalesDemandLine line) {
            this.materialId = line.getMaterialId();
        }
    }
}
