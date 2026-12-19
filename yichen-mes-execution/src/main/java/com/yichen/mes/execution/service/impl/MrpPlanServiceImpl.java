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
import java.util.HashSet;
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

    // ---------------- 展开（毛需求，M24-A；M24-E 按 (物料, 交期) 拆行） ----------------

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

        // 1) 顶层按 (物料, 交期) 合并：数量相加、单号全部保留（同一交期的多张订单合成一行）
        Map<LineKey, TopDemand> tops = new LinkedHashMap<>();
        Set<String> orderNos = new LinkedHashSet<>();
        for (SalesDemandLine line : demands) {
            if (line.getMaterialId() == null || line.getOpenQty() == null
                    || line.getOpenQty().signum() <= 0) {
                continue;
            }
            LineKey key = new LineKey(line.getMaterialId(), line.getDeliveryDate());
            TopDemand top = tops.computeIfAbsent(key, k -> new TopDemand(line));
            top.qty = top.qty.add(line.getOpenQty());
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

        // 2) 每组 (物料, 交期) 各自展开：BOM 的 MAKE/BUY 判定仍由 explode 决定，本类不重写用量公式。
        //    合并成一行再展开会让「一组展开失败」拖累整个物料，这里按组隔离。
        Map<LineKey, MrpLine> makeMap = new LinkedHashMap<>();
        Map<LineKey, MrpLine> buyMap = new LinkedHashMap<>();
        Set<String> notes = new LinkedHashSet<>();
        for (Map.Entry<LineKey, TopDemand> entry : sortTops(tops).entrySet()) {
            LineKey key = entry.getKey();
            Long materialId = key.materialId();
            TopDemand top = entry.getValue();
            Bom bom = activeBom(materialId);
            if (bom == null) {
                // 没有 BOM：按采购处理（买来就卖），但必须留痕，不能静默当作「系统认为这是采购件」
                MrpLine buy = newLine(key, top);
                buy.setMinLevel(0);
                mergeLine(buyMap, buy);
                // 同一物料多个交期都会命中，按物料去重，否则页面上刷出 N 条一样的提示
                notes.add("物料 " + displayCode(top) + " 无生效 BOM，按采购处理；若为自制件请先建 BOM");
                continue;
            }
            List<BomExplodeLine> exploded;
            try {
                BomExplodeResult explode = bomService.explode(bom.getId(), top.qty);
                exploded = explode.getLines();
            } catch (BusinessException e) {
                // 物料编码保持纯编码（前端按它展示），需求日放进原因文案，多交期时能看出是哪一组
                result.getSkipped().add(new MrpSkip(displayCode(top), "BOM_ERROR",
                        "BOM 展开失败，未计入需求" + dueLabel(key) + "：" + e.getMessage()));
                continue;
            } catch (RuntimeException e) {
                log.warn("MRP 展开 BOM 失败：materialId={}, bomId={}, due={}", materialId, bom.getId(), key.date(), e);
                result.getSkipped().add(new MrpSkip(displayCode(top), "BOM_ERROR",
                        "BOM 展开异常，未计入需求" + dueLabel(key) + "：" + e.getMessage()));
                continue;
            }
            // 顶层本身是自制件：需求 = 未交量（展开成功才落行，展开失败只跳过这一组）
            MrpLine root = newLine(key, top);
            root.setMinLevel(0);
            root.setBomId(bom.getId());
            root.setRoutingId(bom.getRoutingId());
            mergeLine(makeMap, root);

            for (BomExplodeLine line : exploded) {
                MrpLine row = new MrpLine();
                row.setMaterialId(line.getMaterialId());
                row.setMaterialCode(line.getMaterialCode());
                row.setMaterialName(line.getMaterialName());
                row.setUnit(line.getUnit());
                row.setDemandQty(line.getDemandQty());
                row.setMinLevel(line.getLevel());
                // 组件继承「这一组」的交期，不是该物料的最早交期
                row.setEarliestDate(key.date());
                row.setOrderNos(new ArrayList<>(top.orderNos));
                row.setBomId(line.getBomId());
                row.setRoutingId(line.getRoutingId());
                if (line.getPath() != null) {
                    row.getPaths().add(line.getPath());
                }
                boolean make = "MAKE".equals(line.getMakeOrBuy());
                mergeLine(make ? makeMap : buyMap, row);
            }
        }

        List<MrpLine> makes = new ArrayList<>(makeMap.values());
        List<MrpLine> buys = new ArrayList<>(buyMap.values());
        makes.sort(Comparator.comparing(MrpLine::getMinLevel, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(l -> l.getMaterialCode() == null ? "" : l.getMaterialCode())
                .thenComparing(MrpLine::getEarliestDate, Comparator.nullsLast(Comparator.naturalOrder())));
        buys.sort(Comparator.comparing((MrpLine l) -> l.getMaterialCode() == null ? "" : l.getMaterialCode())
                .thenComparing(MrpLine::getEarliestDate, Comparator.nullsLast(Comparator.naturalOrder())));

        result.setMakeLines(makes);
        result.setBuyLines(buys);
        result.setMakeCount(makes.size());
        result.setBuyCount(buys.size());
        result.setLineCount(makes.size() + buys.size());
        result.setMaterialCount((int) java.util.stream.Stream.concat(makes.stream(), buys.stream())
                .map(MrpLine::getMaterialId).distinct().count());
        result.getNotes().addAll(notes);
        return result;
    }

    /** 顶层需求按「物料升序 + 交期升序（null 最后）」排好，保证结果稳定可断言 */
    private Map<LineKey, TopDemand> sortTops(Map<LineKey, TopDemand> tops) {
        Map<LineKey, TopDemand> sorted = new LinkedHashMap<>();
        tops.entrySet().stream()
                .sorted(Map.Entry.<LineKey, TopDemand>comparingByKey())
                .forEach(e -> sorted.put(e.getKey(), e.getValue()));
        return sorted;
    }

    private static String dueLabel(LineKey key) {
        return key.date() == null ? "" : "（需求日 " + key.date() + "）";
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

        // 1) 现库存（跨仓汇总）：null = 未知。库存是「无日期供给」，抵减所有行
        Map<Long, BigDecimal> stock = stockSummaryPort.availableByMaterials(materialIds);
        if (stock == null) {
            result.setStockUnknown(true);
        }

        // 2) 采购在途：只有存在采购件才查（自制件与在途无关，避免无谓请求）。
        //    ERP 只回数量汇总、无交期，按「无日期供给」处理（见设计文档 §4.1）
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
        //    M24-E 起带上可用日（plan_end_time → due_time），按需求日分档抵减
        Map<Long, List<SupplyBucket>> wip = queryBuckets(makes, WIP_STATUSES, true);
        Map<Long, List<SupplyBucket>> planned = queryBuckets(makes, PLANNED_STATUSES, false);

        int shortage = 0;
        int satisfied = 0;
        int unknown = 0;
        Set<Long> plannedMaterials = new HashSet<>();

        // 自制件：库存 + 在制 + 已计划
        for (Map.Entry<Long, List<MrpLine>> entry : groupByMaterial(makes).entrySet()) {
            Long materialId = entry.getKey();
            List<MrpLine> rows = sortByDueDate(entry.getValue());
            BigDecimal totalStock = stock == null ? null : nz(stock.get(materialId));
            if (totalStock == null) {
                for (MrpLine row : rows) {
                    row.setUnknownReason(UNKNOWN_STOCK);
                    unknown++;
                }
                continue;
            }
            List<SupplyBucket> buckets = new ArrayList<>();
            buckets.addAll(wip.getOrDefault(materialId, List.of()));
            buckets.addAll(planned.getOrDefault(materialId, List.of()));
            BigDecimal plannedTotal = planned.getOrDefault(materialId, List.of()).stream()
                    .map(SupplyBucket::qty).reduce(BigDecimal.ZERO, BigDecimal::add);
            if (plannedTotal.signum() > 0) {
                plannedMaterials.add(materialId);
            }
            SupplyPool pool = new SupplyPool(totalStock, BigDecimal.ZERO, buckets);
            BigDecimal safe = nz(safety.get(materialId));
            // 安全库存只在最早一行加一次：每行都加会放大 N 倍
            for (int i = 0; i < rows.size(); i++) {
                MrpLine row = rows.get(i);
                BigDecimal safetyAdd = i == 0 ? safe : BigDecimal.ZERO;
                row.setSafetyStockQty(safetyAdd);
                fillRow(row, pool, safetyAdd, false);
                if (row.getNetQty().signum() > 0) {
                    shortage++;
                } else {
                    satisfied++;
                }
            }
        }

        // 采购件：库存 + 在途（都是无日期供给，不参与分档）
        for (Map.Entry<Long, List<MrpLine>> entry : groupByMaterial(buys).entrySet()) {
            Long materialId = entry.getKey();
            List<MrpLine> rows = sortByDueDate(entry.getValue());
            BigDecimal totalStock = stock == null ? null : nz(stock.get(materialId));
            if (totalStock == null) {
                // 库存未知更基础：即使有在途也说不清净需求
                for (MrpLine row : rows) {
                    row.setUnknownReason(UNKNOWN_STOCK);
                    unknown++;
                }
                continue;
            }
            BigDecimal transit = result.isInTransitUnknown() ? null : nz(inTransit.get(materialId));
            if (transit == null) {
                for (MrpLine row : rows) {
                    row.setUnknownReason(UNKNOWN_IN_TRANSIT);
                    unknown++;
                }
                continue;
            }
            SupplyPool pool = new SupplyPool(totalStock, transit, List.of());
            BigDecimal safe = nz(safety.get(materialId));
            for (int i = 0; i < rows.size(); i++) {
                MrpLine row = rows.get(i);
                BigDecimal safetyAdd = i == 0 ? safe : BigDecimal.ZERO;
                row.setSafetyStockQty(safetyAdd);
                fillRow(row, pool, safetyAdd, true);
                if (row.getNetQty().signum() > 0) {
                    shortage++;
                } else {
                    satisfied++;
                }
            }
        }

        result.setShortageCount(shortage);
        result.setSatisfiedCount(satisfied);
        result.setUnknownCount(unknown);
        result.setPlannedCount(plannedMaterials.size());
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
        result.setReleaseableCount(releaseable);
    }

    /** 填一行的净需求并把用掉的部分从供给池扣掉（只扣真正用掉的，余量留给后续行） */
    private void fillRow(MrpLine row, SupplyPool pool, BigDecimal safetyAdd, boolean buy) {
        SupplyPool.Snapshot snap = pool.snapshot(row.getEarliestDate());
        row.setStockQty(snap.stock());
        if (buy) {
            row.setInTransitQty(snap.transit());
        } else {
            row.setWipQty(snap.wip());
            row.setPlannedQty(snap.planned());
        }
        BigDecimal supply = snap.total();
        row.setSupplyQty(supply);
        BigDecimal need = row.getDemandQty().add(safetyAdd);
        row.setNetQty(nonNegative(need.subtract(supply)));
        pool.consume(row.getEarliestDate(), need.min(supply));
    }

    /** 同一物料的多行按需求日升序（null 最后）：池子只能从早往晚扣 */
    private static List<MrpLine> sortByDueDate(List<MrpLine> rows) {
        return rows.stream()
                .sorted(Comparator.comparing(MrpLine::getEarliestDate,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    private static Map<Long, List<MrpLine>> groupByMaterial(List<MrpLine> lines) {
        Map<Long, List<MrpLine>> map = new LinkedHashMap<>();
        for (MrpLine line : lines) {
            if (line.getMaterialId() == null) {
                continue;
            }
            map.computeIfAbsent(line.getMaterialId(), k -> new ArrayList<>()).add(line);
        }
        return map;
    }

    /** 供给池：无日期（库存 / 在途）+ 有日期（在制 / 已计划），按需求日逐行消耗，每笔只消耗一次 */
    private static final class SupplyPool {

        private BigDecimal stock;

        private BigDecimal transit;

        /** 按可用日升序排好（无可用日的排最后，但它对所有行都可用） */
        private final List<SupplyBucket> buckets = new ArrayList<>();

        SupplyPool(BigDecimal stock, BigDecimal transit, List<SupplyBucket> buckets) {
            this.stock = nz(stock);
            this.transit = nz(transit);
            this.buckets.addAll(buckets);
            this.buckets.sort(Comparator.comparing(SupplyBucket::date,
                            Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(SupplyBucket::wip, Comparator.reverseOrder()));
        }

        /** 该笔供给对本行是否可用：库存/在途恒可用；在制/已计划看可用日是否不晚于需求日 */
        private static boolean usable(SupplyBucket bucket, LocalDate due) {
            return due == null || bucket.date() == null || !bucket.date().isAfter(due);
        }

        Snapshot snapshot(LocalDate due) {
            BigDecimal wip = BigDecimal.ZERO;
            BigDecimal planned = BigDecimal.ZERO;
            for (SupplyBucket bucket : buckets) {
                if (!usable(bucket, due)) {
                    continue;
                }
                if (bucket.wip()) {
                    wip = wip.add(bucket.qty());
                } else {
                    planned = planned.add(bucket.qty());
                }
            }
            return new Snapshot(stock, transit, wip, planned);
        }

        void consume(LocalDate due, BigDecimal need) {
            BigDecimal remain = need;
            BigDecimal used = remain.min(stock);
            stock = stock.subtract(used);
            remain = remain.subtract(used);

            used = remain.min(transit);
            transit = transit.subtract(used);
            remain = remain.subtract(used);

            for (SupplyBucket bucket : buckets) {
                if (remain.signum() <= 0) {
                    return;
                }
                if (!usable(bucket, due)) {
                    continue;
                }
                used = remain.min(bucket.qty());
                bucket.subtract(used);
                remain = remain.subtract(used);
            }
        }

        record Snapshot(BigDecimal stock, BigDecimal transit, BigDecimal wip, BigDecimal planned) {

            BigDecimal total() {
                return stock.add(transit).add(wip).add(planned);
            }
        }
    }

    /** 一笔有可用日的供给（在制或已计划）。qty 会随消耗递减，所以是普通类而不是 record */
    private static final class SupplyBucket {

        private final LocalDate date;

        private final boolean wip;

        private BigDecimal qty;

        private SupplyBucket(LocalDate date, boolean wip, BigDecimal qty) {
            this.date = date;
            this.wip = wip;
            this.qty = qty;
        }

        private LocalDate date() {
            return date;
        }

        private boolean wip() {
            return wip;
        }

        private BigDecimal qty() {
            return qty;
        }

        private void subtract(BigDecimal used) {
            qty = qty.subtract(used);
        }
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

    /**
     * 在制 / 已计划的供给明细（M24-E）：按工单一条，带可用日。
     *
     * <p>可用日取 {@code plan_end_time → due_time → null}：供给要「做完才能用」，取开始日会早估。
     * 都为空时归「无日期供给」（抵所有行）——当成无限远忽略会让计划员对已在做的工单重复下单。
     */
    private Map<Long, List<SupplyBucket>> queryBuckets(List<MrpLine> makes, List<String> statuses,
                                                       boolean wip) {
        List<Long> ids = makes.stream().map(MrpLine::getMaterialId)
                .filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<WorkOrder> orders = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                .in(WorkOrder::getProductMaterialId, ids)
                .in(WorkOrder::getStatus, statuses)
                .select(WorkOrder::getProductMaterialId, WorkOrder::getPlanQty,
                        WorkOrder::getProducedQty, WorkOrder::getScrapQty,
                        WorkOrder::getDueTime, WorkOrder::getPlanEndTime));
        Map<Long, List<SupplyBucket>> map = new LinkedHashMap<>();
        for (WorkOrder order : orders) {
            BigDecimal remain = nz(order.getPlanQty())
                    .subtract(nz(order.getProducedQty()))
                    .subtract(nz(order.getScrapQty()));
            if (remain.signum() <= 0) {
                continue;
            }
            LocalDate date = order.getPlanEndTime() != null ? order.getPlanEndTime().toLocalDate()
                    : order.getDueTime() != null ? order.getDueTime().toLocalDate() : null;
            map.computeIfAbsent(order.getProductMaterialId(), k -> new ArrayList<>())
                    .add(new SupplyBucket(date, wip, remain));
        }
        return map;
    }

    // ---------------- 私有方法 ----------------

    /** 同一 (物料, 需求日) 在展开树里出现多次要合并：数量相加、层级取最浅、路径去重留 3 条 */
    private void mergeLine(Map<LineKey, MrpLine> target, MrpLine row) {
        LineKey key = new LineKey(row.getMaterialId(), row.getEarliestDate());
        MrpLine exist = target.get(key);
        if (exist == null) {
            target.put(key, row);
            return;
        }
        exist.setDemandQty(exist.getDemandQty().add(row.getDemandQty()));
        if (row.getMinLevel() != null
                && (exist.getMinLevel() == null || row.getMinLevel() < exist.getMinLevel())) {
            exist.setMinLevel(row.getMinLevel());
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

    private MrpLine newLine(LineKey key, TopDemand top) {
        MrpLine line = new MrpLine();
        line.setMaterialId(key.materialId());
        line.setMaterialCode(top.code);
        line.setMaterialName(top.name);
        line.setUnit(top.unit);
        line.setDemandQty(top.qty);
        line.setEarliestDate(key.date());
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

    /** 顶层需求：同一 (物料, 交期) 的未交销售行合并后的结果 */
    private static class TopDemand {
        private BigDecimal qty = BigDecimal.ZERO;
        private final Set<String> orderNos = new LinkedHashSet<>();
        private String code;
        private String name;
        private String unit;
        private final Long materialId;
        private final LocalDate date;

        private TopDemand(SalesDemandLine line) {
            this.materialId = line.getMaterialId();
            this.date = line.getDeliveryDate();
        }
    }

    /** 行键：同一物料的同一交期合并成一行（M24-E）。要作排序键，所以实现 Comparable */
    private record LineKey(Long materialId, LocalDate date) implements Comparable<LineKey> {

        @Override
        public int compareTo(LineKey other) {
            int byMaterial = Long.compare(materialId == null ? 0L : materialId,
                    other.materialId == null ? 0L : other.materialId);
            if (byMaterial != 0) {
                return byMaterial;
            }
            if (date == null && other.date == null) {
                return 0;
            }
            if (date == null) {
                return 1;
            }
            if (other.date == null) {
                return -1;
            }
            return date.compareTo(other.date);
        }
    }
}
