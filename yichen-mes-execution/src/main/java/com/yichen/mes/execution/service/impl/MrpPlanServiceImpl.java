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
import com.yichen.mes.execution.entity.MrpDemand;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.MrpDemandMapper;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.execution.service.ForecastConsumeCalculator;
import com.yichen.mes.execution.service.MrpConsumeSettings;
import com.yichen.mes.execution.service.MrpPlanService;
import com.yichen.mes.execution.stock.MaterialInTransitDatedPort;
import com.yichen.mes.execution.stock.MaterialInTransitPort;
import com.yichen.mes.execution.stock.MaterialStockSummaryPort;
import com.yichen.mes.execution.stock.SalesDemandLine;
import com.yichen.mes.execution.stock.SalesDemandPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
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

    /** 建议下单日的「临近」窗口（天，含今天）：沿用 ERP 采购订单 DUE_SOON 的 3 天，不新引入数字（M24-G） */
    private static final int ORDER_SOON_DAYS = 3;

    private static final String ORDER_OVERDUE = "OVERDUE";

    private static final String ORDER_SOON = "SOON";

    private static final String ORDER_NORMAL = "NORMAL";

    /** 在制只算已下达工单：CREATED/SCHEDULED 未下达、COMPLETED/CLOSED/CANCELED 不再产出 */
    private static final List<String> WIP_STATUSES = List.of("RELEASED", "IN_PROGRESS", "ON_HOLD");

    /** 已计划工单状态（M24-C）：与 WIP_STATUSES 互斥，落单生成的草稿落在这一边 */
    private static final List<String> PLANNED_STATUSES = List.of("CREATED", "SCHEDULED");

    private static final String UNKNOWN_STOCK = "STOCK";

    private static final String UNKNOWN_IN_TRANSIT = "IN_TRANSIT";

    private final SalesDemandPort salesDemandPort;
    private final MaterialStockSummaryPort stockSummaryPort;
    private final MaterialInTransitPort inTransitPort;

    /** 分档在途（M24-F）：可选注入，未接 ERP 的环境没有 bean，自动走汇总口径 */
    private final ObjectProvider<MaterialInTransitDatedPort> inTransitDatedPortProvider;
    private final BomService bomService;
    private final BomMapper bomMapper;
    private final WorkOrderMapper workOrderMapper;
    private final MaterialMapper materialMapper;

    /** 本地需求池（M25）：预测与独立需求 */
    private final MrpDemandMapper demandMapper;
    private final MrpConsumeSettings consumeSettings;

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

        // 1.1) 本地需求池（M25）：预测 + 独立需求。销售订单优先冲销窗口内的预测，
        //      冲销结果不落库（每次计算实时算，销售退单/改交期自然反映）。
        List<MrpDemand> localDemands = demandMapper.selectList(Wrappers.<MrpDemand>lambdaQuery()
                .eq(MrpDemand::getStatus, MrpDemand.STATUS_ACTIVE)
                .between(MrpDemand::getDemandDate, start, end)
                .in(MrpDemand::getDemandType,
                        MrpDemand.TYPE_FORECAST, MrpDemand.TYPE_INDEPENDENT));
        List<MrpDemand> forecasts = new ArrayList<>();
        List<MrpDemand> independents = new ArrayList<>();
        for (MrpDemand d : localDemands) {
            if (MrpDemand.TYPE_FORECAST.equals(d.getDemandType())) {
                forecasts.add(d);
            } else {
                independents.add(d);
            }
        }
        List<ForecastConsumeCalculator.Forecast> forecastLines = new ArrayList<>(forecasts.size());
        for (MrpDemand d : forecasts) {
            forecastLines.add(new ForecastConsumeCalculator.Forecast(
                    d.getId(), d.getMaterialId(), d.getDemandDate(), d.getQuantity()));
        }
        List<ForecastConsumeCalculator.Sale> saleLines = new ArrayList<>(demands.size());
        for (SalesDemandLine line : demands) {
            saleLines.add(new ForecastConsumeCalculator.Sale(
                    line.getOrderNo(), line.getMaterialId(), line.getDeliveryDate(), line.getOpenQty()));
        }
        Map<Long, ForecastConsumeCalculator.Consumed> consumed = ForecastConsumeCalculator.consume(
                forecastLines, saleLines, consumeSettings.getConsumeDays());

        result.setForecastLineCount(forecasts.size());
        result.setIndependentLineCount(independents.size());
        result.setForecastConsumedQty(ForecastConsumeCalculator.sumConsumed(consumed));
        result.setForecastRemainingQty(ForecastConsumeCalculator.sumRemaining(consumed));

        // 预测剩余 + 独立需求按 (物料, 需求日) 与销售行合并；单号落 FC…/IR…，
        // 「来源订单」列直接可见，不需要新列。
        Map<Long, Material> localMaterials = loadMaterialInfo(localDemands);
        for (MrpDemand d : forecasts) {
            ForecastConsumeCalculator.Consumed own = consumed.get(d.getId());
            if (own == null || own.remaining().signum() <= 0) {
                continue;
            }
            mergeLocalDemand(tops, d, own.remaining(), localMaterials.get(d.getMaterialId()));
        }
        for (MrpDemand d : independents) {
            mergeLocalDemand(tops, d, d.getQuantity(), localMaterials.get(d.getMaterialId()));
        }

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

    /** 本地需求行的物料展示字段（一次 in 批量查，不做 N+1；查不到时由页面显示 #id） */
    private Map<Long, Material> loadMaterialInfo(List<MrpDemand> demands) {
        List<Long> ids = demands.stream().map(MrpDemand::getMaterialId)
                .filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<Material> rows = materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                .in(Material::getErpMaterialId, ids)
                .select(Material::getErpMaterialId, Material::getCode, Material::getName, Material::getUnit));
        Map<Long, Material> map = new HashMap<>();
        for (Material m : rows) {
            if (m.getErpMaterialId() != null) {
                map.put(m.getErpMaterialId(), m);
            }
        }
        return map;
    }

    /**
     * 把一条本地需求（预测剩余 / 独立需求）并进顶层需求。
     *
     * <p>与销售行按 {@code (物料, 需求日)} 合并——同一交期的销售与预测本就该一起展开，
     * 单号全部保留在 {@code orderNos}（{@code FC…} / {@code IR…} 与 {@code SO…} 并列）。
     */
    private static void mergeLocalDemand(Map<LineKey, TopDemand> tops, MrpDemand demand,
                                         BigDecimal qty, Material material) {
        LineKey key = new LineKey(demand.getMaterialId(), demand.getDemandDate());
        TopDemand top = tops.computeIfAbsent(key,
                k -> TopDemand.of(demand.getMaterialId(), demand.getDemandDate()));
        top.qty = top.qty.add(qty);
        if (StringUtils.hasText(demand.getDocNo())) {
            top.orderNos.add(demand.getDocNo());
        }
        if (top.code == null && material != null) {
            top.code = material.getCode();
        }
        if (top.name == null && material != null) {
            top.name = material.getName();
        }
        if (top.unit == null && material != null) {
            top.unit = material.getUnit();
        }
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

        // 0.1) 采购提前期（M24-G）：物料同步镜像，0 = 未维护（不推算建议下单日）
        Map<Long, Integer> leadTimes = queryLeadTimes(materialIds);

        // 0.2) 批量参数（M115）：最小起订量 / 整箱倍数，同样是物料同步镜像，0 = 不设
        Map<Long, LotParam> lotParams = queryLotParams(materialIds);
        LocalDate today = LocalDate.now();

        // 1) 现库存（跨仓汇总）：null = 未知。库存是「无日期供给」，抵减所有行
        Map<Long, BigDecimal> stock = stockSummaryPort.availableByMaterials(materialIds);
        if (stock == null) {
            result.setStockUnknown(true);
        }

        // 2) 采购在途：只有存在采购件才查（自制件与在途无关，避免无谓请求）。
        //    M24-F 起优先按到货日分档（ERP /purchase/in-transit/dated），
        //    分档不可用时回落汇总口径并置 inTransitDated=false（偏乐观，必须显式提示）。
        TransitSplit transitSplit = TransitSplit.EMPTY;
        if (!buys.isEmpty()) {
            List<Long> buyIds = buys.stream().map(MrpLine::getMaterialId)
                    .filter(Objects::nonNull).distinct().toList();
            List<MaterialInTransitDatedPort.InTransitBucket> dated = null;
            MaterialInTransitDatedPort datedPort = inTransitDatedPortProvider.getIfAvailable();
            if (datedPort != null) {
                try {
                    dated = datedPort.inTransitBuckets(buyIds);
                    result.setInTransitDated(true);
                } catch (RuntimeException e) {
                    log.warn("在途分档不可用，回落汇总在途（采购件净需求可能偏乐观）：{}", e.getMessage());
                }
            }
            // 分档「成功但一个桶都没回」有两种可能：真的没有在途，或契约漂移（老 ERP / 空 body）。
            // 前者无害，后者会把在途静默清零导致重复下单 —— 用汇总口径交叉校验一次，
            // 汇总有量就按汇总回落并显式降级（宁可偏乐观并提示，也不能假装没有）。
            if (dated != null && dated.isEmpty()) {
                Map<Long, BigDecimal> probe = null;
                try {
                    probe = inTransitPort.inTransit(buyIds);
                } catch (RuntimeException e) {
                    log.warn("在途分档返回空、汇总口径不可用：{}", e.getMessage());
                }
                if (probe != null && probe.values().stream()
                        .anyMatch(q -> q != null && q.signum() > 0)) {
                    log.warn("在途分档返回空但汇总口径有量，按汇总回落（采购件净需求偏乐观）");
                    dated = null;
                    result.setInTransitDated(false);
                    transitSplit = new TransitSplit(probe, Map.of());
                }
            }
            if (dated != null) {
                transitSplit = splitTransitBuckets(dated);
            } else {
                try {
                    Map<Long, BigDecimal> fetched = inTransitPort.inTransit(buyIds);
                    if (fetched != null) {
                        transitSplit = new TransitSplit(fetched, Map.of());
                    }
                } catch (RuntimeException e) {
                    // 在途查不到只影响采购件；自制件照常算，不能整页拖成未知
                    log.warn("MRP 查询采购在途失败，采购件净需求按未知处理：{}", e.getMessage());
                    result.setInTransitUnknown(true);
                }
            }
        }

        // 3) 在制余量 + 已计划量：只有自制件才查（本地库，失败直接抛，不静默）
        //    两者状态集互斥：CREATED/SCHEDULED 算已计划，RELEASED/IN_PROGRESS/ON_HOLD 算在制；
        //    取消/关闭两边都不算 —— 否则取消了工单缺口也不会重新暴露。
        //    M24-E 起带上可用日（plan_end_time → due_time），按需求日分档抵减
        Map<Long, List<SupplyBucket>> wip = queryBuckets(makes, WIP_STATUSES, SupplyKind.WIP);
        Map<Long, List<SupplyBucket>> planned = queryBuckets(makes, PLANNED_STATUSES, SupplyKind.PLANNED);

        int shortage = 0;
        int satisfied = 0;
        int unknown = 0;
        int lateOrder = 0;
        int leadTimeMissing = 0;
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
                fillRow(row, pool, safetyAdd, false, false);
                // 自制件用生产两参取整（M117）；采购两参不参与，两者的字段各管一边
                applyLotSizing(row, lotParams.get(materialId), true);
                if (row.getNetQty().signum() > 0) {
                    shortage++;
                } else {
                    satisfied++;
                }
            }
        }

        // 采购件：库存 + 在途（M24-F 起在途也按到货日分档：有日期的只抵它之后的需求）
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
            BigDecimal transit = result.isInTransitUnknown() ? null : nz(transitSplit.undated().get(materialId));
            if (transit == null) {
                for (MrpLine row : rows) {
                    row.setUnknownReason(UNKNOWN_IN_TRANSIT);
                    unknown++;
                }
                continue;
            }
            SupplyPool pool = new SupplyPool(totalStock, transit,
                    transitSplit.dated().getOrDefault(materialId, List.of()));
            BigDecimal safe = nz(safety.get(materialId));
            // 采购提前期（M24-G）：只认 > 0；0 / 空 / 负数 = 未维护，回 null 让页面显示「—」
            Integer lead = leadTimes.get(materialId);
            // 批量参数（M115）：只对采购件生效
            LotParam lot = lotParams.get(materialId);
            for (int i = 0; i < rows.size(); i++) {
                MrpLine row = rows.get(i);
                BigDecimal safetyAdd = i == 0 ? safe : BigDecimal.ZERO;
                row.setSafetyStockQty(safetyAdd);
                fillRow(row, pool, safetyAdd, true, result.isInTransitDated());
                applyLotSizing(row, lot, false);

                row.setLeadTimeDays(lead);
                // 建议下单日照算照显示；三态只在「真的有缺口」时才判定（已满足的行标红没有行动意义）
                if (lead != null && row.getEarliestDate() != null) {
                    LocalDate suggested = row.getEarliestDate().minusDays(lead);
                    row.setSuggestedOrderDate(suggested);
                    if (row.getNetQty().signum() > 0) {
                        String state = orderDateState(suggested, today);
                        row.setOrderDateState(state);
                        if (ORDER_OVERDUE.equals(state)) {
                            lateOrder++;
                        }
                    }
                } else if (row.getNetQty().signum() > 0) {
                    // lead 为 null 时缺的可能是提前期；需求日为空是另一回事（建议日同样算不出）
                    if (lead == null) {
                        leadTimeMissing++;
                    }
                }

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
        result.setLateOrderCount(lateOrder);
        result.setLeadTimeMissingCount(leadTimeMissing);
        // 批量取整：只统计「真的被取整」的行，且采购/自制分开计（M117）——
        // 采购多买量与自制多产量语义不同，页面是两段文案，合并成一个数就没法说清
        int lotRounded = 0;
        BigDecimal lotExcess = BigDecimal.ZERO;
        for (MrpLine line : buys) {
            if (!Boolean.TRUE.equals(line.getLotSizeRounded())) {
                continue;
            }
            lotRounded++;
            if (line.getLotExcessQty() != null) {
                lotExcess = lotExcess.add(line.getLotExcessQty());
            }
        }
        result.setLotRoundedCount(lotRounded);
        result.setLotExcessTotal(lotExcess);
        int makeRounded = 0;
        BigDecimal makeExcess = BigDecimal.ZERO;
        for (MrpLine line : makes) {
            if (!Boolean.TRUE.equals(line.getLotSizeRounded())) {
                continue;
            }
            makeRounded++;
            if (line.getLotExcessQty() != null) {
                makeExcess = makeExcess.add(line.getLotExcessQty());
            }
        }
        result.setMakeLotRoundedCount(makeRounded);
        result.setMakeLotExcessTotal(makeExcess);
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
    private void fillRow(MrpLine row, SupplyPool pool, BigDecimal safetyAdd, boolean buy, boolean datedTransit) {
        SupplyPool.Snapshot snap = pool.snapshot(row.getEarliestDate());
        row.setStockQty(snap.stock());
        if (buy) {
            // 「可用在途」必须是无日期 + 有日期之和：只取无日期会让分档部分在页面上凭空消失
            row.setInTransitQty(snap.transit().add(snap.datedTransit()));
            // 降级时没有分档信息，晚到量给 null（不是 0——0 会被读成「确认没有晚到货」）
            if (datedTransit) {
                row.setLaterSupplyQty(pool.laterTransit(row.getEarliestDate()));
            }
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

    /**
     * 批量取整（M115 采购 / M117 自制）：算建议下单/开工量 {@code lotSizingQty}，<b>不动</b> {@code netQty}。
     *
     * <p>{@code make=true} 时用 {@code minProductionQty/productionRounding}（产线最小批量），
     * {@code false} 时用 {@code minOrderQty/orderMultiple}（供应商起订/整箱）——两套字段不复用。
     *
     * <p>取整顺序：<b>先按倍数向上取整，再抬到最小起订量</b>——
     * 需求 37、MOQ 500、倍数 300 → 300 → 500；反序会得 600（比供应商要求的还多）。
     *
     * <p>三条边界：① {@code netQty=null}（供给未知）不给建议；② 净需求 0 时建议量也是 0，
     * <b>不能因为 MOQ 500 就把「已满足」的行报成 500</b>；③ {@code param=null}（自制件）建议量 = 净需求。
     */
    private void applyLotSizing(MrpLine row, LotParam param, boolean make) {
        BigDecimal net = row.getNetQty();
        if (net == null) {
            return;
        }
        if (param == null || net.signum() <= 0) {
            row.setLotSizingQty(net);
            row.setLotSizeRounded(false);
            row.setLotExcessQty(BigDecimal.ZERO);
            return;
        }
        // 只取本类件的那一对参数：采购认 minOrderQty/orderMultiple，自制认 minProductionQty/productionRounding
        BigDecimal floor = make ? param.minProductionQty() : param.minOrderQty();
        BigDecimal multiple = make ? param.productionRounding() : param.orderMultiple();
        BigDecimal qty = net;
        if (multiple != null && multiple.signum() > 0) {
            qty = qty.divide(multiple, 0, RoundingMode.CEILING).multiply(multiple);
        }
        if (floor != null && floor.signum() > 0 && qty.compareTo(floor) < 0) {
            qty = floor;
        }
        // 原样回显：0 视为未设置，回 null 让页面显示「—」而不是「起订 0」
        if (make) {
            row.setMinProductionQty(floor != null && floor.signum() > 0 ? floor : null);
            row.setProductionRounding(multiple != null && multiple.signum() > 0 ? multiple : null);
        } else {
            row.setMinOrderQty(floor != null && floor.signum() > 0 ? floor : null);
            row.setOrderMultiple(multiple != null && multiple.signum() > 0 ? multiple : null);
        }
        row.setLotSizingQty(qty);
        row.setLotSizeRounded(qty.compareTo(net) != 0);
        row.setLotExcessQty(qty.subtract(net));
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

    /** 供给类型（M24-F 三类）：在制 / 已计划归自制件，在途归采购件，不能互相串列 */
    private enum SupplyKind {
        /** 已下达工单的剩余量 */
        WIP,
        /** 草稿 / 已排程工单（M24-C 落单生成） */
        PLANNED,
        /** 采购在途（M24-F，按 PO / PR 交期分档） */
        TRANSIT
    }

    /**
     * 采购在途拆成两半：无日期（抵所有行）+ 有日期（只抵它之后的需求）。
     *
     * <p>分档接口不可用时 {@code dated} 为空、全部在 {@code undated} 里——那是「降级」，
     * 由 {@code MrpResult.inTransitDated=false} 对外明示，不是这里能判断的。
     */
    private record TransitSplit(Map<Long, BigDecimal> undated, Map<Long, List<SupplyBucket>> dated) {

        private static final TransitSplit EMPTY = new TransitSplit(Map.of(), Map.of());
    }

    private static TransitSplit splitTransitBuckets(List<MaterialInTransitDatedPort.InTransitBucket> buckets) {
        Map<Long, BigDecimal> undated = new LinkedHashMap<>();
        Map<Long, List<SupplyBucket>> dated = new LinkedHashMap<>();
        for (MaterialInTransitDatedPort.InTransitBucket bucket : buckets) {
            if (bucket == null || bucket.materialId() == null
                    || bucket.qty() == null || bucket.qty().signum() <= 0) {
                continue;
            }
            if (bucket.dueDate() == null) {
                undated.merge(bucket.materialId(), bucket.qty(), BigDecimal::add);
            } else {
                dated.computeIfAbsent(bucket.materialId(), k -> new ArrayList<>())
                        .add(new SupplyBucket(bucket.dueDate(), SupplyKind.TRANSIT, bucket.qty()));
            }
        }
        return new TransitSplit(undated, dated);
    }

    /** 供给池：无日期（库存 / 在途）+ 有日期（在制 / 已计划 / 在途），按需求日逐行消耗，每笔只消耗一次 */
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
                    .thenComparing(SupplyBucket::kind, Comparator.reverseOrder()));
        }

        /** 该笔供给对本行是否可用：库存/无日期在途恒可用；有日期的看可用日是否不晚于需求日 */
        private static boolean usable(SupplyBucket bucket, LocalDate due) {
            return due == null || bucket.date() == null || !bucket.date().isAfter(due);
        }

        Snapshot snapshot(LocalDate due) {
            BigDecimal wip = BigDecimal.ZERO;
            BigDecimal planned = BigDecimal.ZERO;
            BigDecimal datedTransit = BigDecimal.ZERO;
            for (SupplyBucket bucket : buckets) {
                if (!usable(bucket, due)) {
                    continue;
                }
                switch (bucket.kind()) {
                    case WIP -> wip = wip.add(bucket.qty());
                    case PLANNED -> planned = planned.add(bucket.qty());
                    case TRANSIT -> datedTransit = datedTransit.add(bucket.qty());
                }
            }
            return new Snapshot(stock, transit, wip, planned, datedTransit);
        }

        /**
         * 严格晚于本行需求日的有日期在途余额（M24-F「后续到货」列）。
         *
         * <p>行按需求日升序处理、更早的桶已被前面的行消耗，所以直接求和就是「晚到的剩余量」，
         * 不需要额外记账。降级时没有 TRANSIT 桶，调用方据此显示 null 而不是 0。
         */
        BigDecimal laterTransit(LocalDate due) {
            BigDecimal later = BigDecimal.ZERO;
            for (SupplyBucket bucket : buckets) {
                if (bucket.kind() != SupplyKind.TRANSIT || bucket.date() == null) {
                    continue;
                }
                if (due == null || bucket.date().isAfter(due)) {
                    later = later.add(bucket.qty());
                }
            }
            return later;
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

        record Snapshot(BigDecimal stock, BigDecimal transit, BigDecimal wip, BigDecimal planned,
                        BigDecimal datedTransit) {

            BigDecimal total() {
                return stock.add(transit).add(wip).add(planned).add(datedTransit);
            }
        }
    }

    /** 一笔有可用日的供给（在制 / 已计划 / 在途）。qty 会随消耗递减，所以是普通类而不是 record */
    private static final class SupplyBucket {

        private final LocalDate date;

        private final SupplyKind kind;

        private BigDecimal qty;

        private SupplyBucket(LocalDate date, SupplyKind kind, BigDecimal qty) {
            this.date = date;
            this.kind = kind;
            this.qty = qty;
        }

        private LocalDate date() {
            return date;
        }

        private SupplyKind kind() {
            return kind;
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

    /**
     * 物料采购提前期（M24-G）：只收 {@code > 0} 的值。
     *
     * <p>0 / 空 / 负数一律当「未维护」不进 map——ERP 侧该字段注释即「0 = 未维护」，
     * 当 0 天用会算出一个看着合理的「建议日 = 需求日」，把主数据缺失伪装成「今天就该下单」。
     * 不在 map 里 → 行上 {@code leadTimeDays=null} → 页面显示「—」并计入 {@code leadTimeMissingCount}。
     */
    private Map<Long, Integer> queryLeadTimes(List<Long> materialIds) {
        if (materialIds.isEmpty()) {
            return Map.of();
        }
        List<Material> rows = materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                .in(Material::getErpMaterialId, materialIds)
                .select(Material::getErpMaterialId, Material::getLeadTimeDays));
        Map<Long, Integer> map = new HashMap<>();
        for (Material m : rows) {
            if (m.getErpMaterialId() != null && m.getLeadTimeDays() != null && m.getLeadTimeDays() > 0) {
                map.put(m.getErpMaterialId(), m.getLeadTimeDays());
            }
        }
        return map;
    }

    /**
     * 批量参数（M115 采购两参 + M117 生产两参）：同步镜像，<b>0 表示不设</b>（不回 null 进 map，
     * 否则「0 与未同步」分不清；四项都不设时 map 里没有该物料，取整直接跳过）。
     *
     * <p>一次查齐四列：采购行只读前两项、自制行只读后两项，省一次查询也不给调用方选错的机会。
     */
    private Map<Long, LotParam> queryLotParams(List<Long> materialIds) {
        if (materialIds.isEmpty()) {
            return Map.of();
        }
        List<Material> rows = materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                .in(Material::getErpMaterialId, materialIds)
                .select(Material::getErpMaterialId, Material::getMinOrderQty, Material::getOrderMultiple,
                        Material::getMinProductionQty, Material::getProductionRounding));
        Map<Long, LotParam> map = new HashMap<>();
        for (Material m : rows) {
            if (m.getErpMaterialId() == null) {
                continue;
            }
            BigDecimal moq = m.getMinOrderQty() == null ? BigDecimal.ZERO : m.getMinOrderQty();
            BigDecimal multiple = m.getOrderMultiple() == null ? BigDecimal.ZERO : m.getOrderMultiple();
            BigDecimal minMake = m.getMinProductionQty() == null ? BigDecimal.ZERO : m.getMinProductionQty();
            BigDecimal rounding = m.getProductionRounding() == null ? BigDecimal.ZERO : m.getProductionRounding();
            if (moq.signum() > 0 || multiple.signum() > 0 || minMake.signum() > 0 || rounding.signum() > 0) {
                map.put(m.getErpMaterialId(), new LotParam(moq, multiple, minMake, rounding));
            }
        }
        return map;
    }

    /**
     * 批量参数（M115 采购 / M117 生产）：四项都 {@code 0 = 不设}；
     * 四项全不设时 map 里根本没有该物料（{@code param=null} → 建议量 = 净需求）。
     */
    private record LotParam(BigDecimal minOrderQty, BigDecimal orderMultiple,
                            BigDecimal minProductionQty, BigDecimal productionRounding) {
    }

    /**
     * 下单时点三态（M24-G）：与 ERP 采购订单 {@code deliveryStatus}（M12-D）同构，阈值也沿用它的 3 天。
     *
     * <ul>
     *   <li>{@code OVERDUE}：建议下单日 &lt; 今天（已经该下单了）</li>
     *   <li>{@code SOON}：今天 ~ 今天 + {@value #ORDER_SOON_DAYS}（含端点）</li>
     *   <li>{@code NORMAL}：更晚</li>
     * </ul>
     */
    private static String orderDateState(LocalDate suggested, LocalDate today) {
        if (suggested.isBefore(today)) {
            return ORDER_OVERDUE;
        }
        if (!suggested.isAfter(today.plusDays(ORDER_SOON_DAYS))) {
            return ORDER_SOON;
        }
        return ORDER_NORMAL;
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
                                                       SupplyKind kind) {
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
                    .add(new SupplyBucket(date, kind, remain));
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

        private TopDemand(Long materialId, LocalDate date) {
            this.materialId = materialId;
            this.date = date;
        }

        private static TopDemand of(Long materialId, LocalDate date) {
            return new TopDemand(materialId, date);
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
