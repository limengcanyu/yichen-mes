package com.yichen.mes.execution.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.base.entity.Bom;
import com.yichen.mes.base.entity.BomLine;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.entity.Operation;
import com.yichen.mes.base.mapper.BomLineMapper;
import com.yichen.mes.base.mapper.BomMapper;
import com.yichen.mes.base.mapper.MaterialMapper;
import com.yichen.mes.base.mapper.OperationMapper;
import com.yichen.mes.base.support.BomQty;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.atp.AtpProjector;
import com.yichen.mes.execution.atp.AtpProjector.Item;
import com.yichen.mes.execution.dto.AtpCheckLine;
import com.yichen.mes.execution.dto.AtpCheckRequest;
import com.yichen.mes.execution.dto.AtpCheckResult;
import com.yichen.mes.execution.dto.AtpDetail;
import com.yichen.mes.execution.dto.AtpHorizon;
import com.yichen.mes.execution.dto.AtpLineResult;
import com.yichen.mes.execution.dto.AtpProjectionPoint;
import com.yichen.mes.execution.dto.CtpDetail;
import com.yichen.mes.execution.dto.CtpMaterial;
import com.yichen.mes.execution.dto.CtpSlice;
import com.yichen.mes.execution.dto.CtpStep;
import com.yichen.mes.execution.dto.CtpUnassigned;
import com.yichen.mes.execution.dto.UndatedSupply;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.execution.rcp.CapacityProfile;
import com.yichen.mes.execution.rcp.RcpPlanner;
import com.yichen.mes.execution.service.AtpCheckService;
import com.yichen.mes.execution.service.RoughCutService;
import com.yichen.mes.execution.stock.MaterialInTransitDatedPort;
import com.yichen.mes.execution.stock.MaterialStockSummaryPort;
import com.yichen.mes.execution.stock.SalesDemandLine;
import com.yichen.mes.execution.stock.SalesDemandPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 交期承诺实现。
 *
 * <p>五条硬口径（改动前先读 {@code docs/atp-ctp-design.md}）：
 * <ol>
 *   <li><b>先 ATP 后 CTP</b>：ATP 便宜且几乎必然可行，达标就结束；CTP 只在「ATP 给不出、或给出但晚于期望」时才跑；</li>
 *   <li><b>供给 / 需求都按日期投影</b>，逾期未兑现的归到起点（不能凭空消失）；</li>
 *   <li><b>无日期的供给不参与承诺</b>，只单列点名（给日期就是假承诺）；</li>
 *   <li><b>CTP 的产能基线只含 B 源</b>（已落单未排程），不含 MRP 净需求——否则同一批需求压两次；</li>
 *   <li><b>材料不齐不出假日期</b>：子件算不出到位日时整单判不可行并点名，不拿「今天」凑数。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AtpCheckServiceImpl implements AtpCheckService {

    /** 工单终态：与 RCCP 同一判据，结束的工单不再供货 */
    private static final Set<String> ENDED_ORDER = Set.of("COMPLETED", "CLOSED", "CANCELED");
    private static final int MAX_LINES = 20;
    /** 逾期未交的销售行也要算占用：往前兜一年，避免「上月就该交」的单从投影里消失 */
    private static final int DEMAND_LOOKBACK_DAYS = 365;

    private final MaterialMapper materialMapper;
    private final BomMapper bomMapper;
    private final BomLineMapper bomLineMapper;
    private final OperationMapper operationMapper;
    private final WorkOrderMapper workOrderMapper;
    private final SalesDemandPort salesDemandPort;
    private final MaterialStockSummaryPort stockSummaryPort;
    private final MaterialInTransitDatedPort inTransitPort;
    private final RoughCutService roughCutService;

    /** 与排程/RCCP 同一兜底：工序没填标准工时时按这个分钟数折算 */
    @Value("${yichen.mes.aps.default-operation-minutes:60}")
    private long defaultOperationMinutes;

    @Value("${yichen.mes.atp.atp-days:90}")
    private int atpDays;

    @Value("${yichen.mes.atp.ctp-days:365}")
    private int ctpDays;

    @Override
    public AtpCheckResult check(AtpCheckRequest request) {
        String mode = normalizeMode(request == null ? null : request.getMode());
        List<AtpCheckLine> lines = request == null || request.getLines() == null
                ? List.of() : request.getLines();
        if (lines.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请至少填写一行待承诺需求");
        }
        if (lines.size() > MAX_LINES) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "一次最多查询 " + MAX_LINES + " 行，当前 " + lines.size() + " 行");
        }
        for (AtpCheckLine line : lines) {
            if (line.getMaterialId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "物料不能为空");
            }
            if (line.getQty() == null || line.getQty().signum() <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "数量必须大于 0");
            }
        }

        LocalDate today = LocalDate.now();
        LocalDate atpEnd = today.plusDays(atpDays - 1L);
        LocalDate ctpEnd = today.plusDays(ctpDays - 1L);

        AtpCheckResult result = new AtpCheckResult();
        result.setMode(mode);
        AtpHorizon horizon = new AtpHorizon();
        horizon.setAtpDays(atpDays);
        horizon.setCtpDays(ctpDays);
        result.setHorizon(horizon);

        // ---------- 一次性取数：本行物料 + CTP 需要展开的子件 ----------
        List<Long> rootIds = lines.stream().map(AtpCheckLine::getMaterialId).distinct().toList();
        Map<Long, Material> materials = loadMaterials(rootIds);
        Map<Long, Bom> bomByProduct = "ATP_ONLY".equals(mode)
                ? Map.of() : loadActiveBoms(rootIds);
        Map<Long, List<BomLine>> linesByBom = loadBomLines(bomByProduct.values());

        Set<Long> allIds = new HashSet<>(rootIds);
        bomByProduct.forEach((product, bom) -> linesByBom.getOrDefault(bom.getId(), List.of())
                .forEach(l -> {
                    if (l.getComponentMaterialId() != null) {
                        allIds.add(l.getComponentMaterialId());
                    }
                }));
        // 子件也要有名称/提前期：一次取全（主物料 + 子件）
        Map<Long, Material> allMaterials = loadMaterials(allIds);

        SupplyDemand pool = loadPool(new ArrayList<>(allIds), today, ctpEnd, request == null ? null : request.getExcludeSalesItemId());

        if (pool.erpMissing) {
            result.getNotes().add("ERP 不可用：库存 / 在途 / 已承诺销售行均为未知，本次结论不可用于对外承诺");
        }

        CapacityProfile profile = "ATP_ONLY".equals(mode) ? null
                : roughCutService.capacityProfile(today, ctpEnd);

        // ---------- 逐行 ----------
        for (AtpCheckLine line : lines) {
            result.getLines().add(checkOne(mode, line, materials, allMaterials, bomByProduct, linesByBom,
                    pool, profile, today, atpEnd, ctpEnd));
        }

        if (result.getLines().stream().anyMatch(l -> !l.getUndatedSupply().isEmpty())) {
            result.getNotes().add("部分供给没有交期（未指定到货日的采购在途 / 未填交期的工单），已单列但不参与承诺");
        }
        if (result.getLines().stream().anyMatch(l -> !l.getMaterialWarnings().isEmpty())) {
            result.getNotes().add("部分材料未维护采购提前期或没有任何供给，CTP 日期偏乐观，请人工确认");
        }
        return result;
    }

    // ------------------------------------------------------------------ 单行

    private AtpLineResult checkOne(String mode, AtpCheckLine line, Map<Long, Material> materials,
                                   Map<Long, Material> allMaterials, Map<Long, Bom> bomByProduct,
                                   Map<Long, List<BomLine>> linesByBom, SupplyDemand pool,
                                   CapacityProfile profile, LocalDate today, LocalDate atpEnd,
                                   LocalDate ctpEnd) {
        Long materialId = line.getMaterialId();
        BigDecimal qty = line.getQty();
        LocalDate requestDate = line.getRequestDate() == null ? today : line.getRequestDate();

        AtpLineResult out = new AtpLineResult();
        out.setMaterialId(materialId);
        Material material = materials.get(materialId);
        if (material != null) {
            out.setMaterialCode(material.getCode());
            out.setMaterialName(material.getName());
            out.setUnit(material.getUnit());
        } else {
            out.getNotes().add("物料 " + materialId + " 未同步到 MES（md_material 无记录），只能按数量估算");
        }
        out.setQty(qty);
        out.setRequestDate(requestDate);

        // ---------- ATP ----------
        AtpProjector.Result atp = AtpProjector.project(
                pool.onHand(materialId), pool.supplies(materialId), pool.demands(materialId),
                qty, today, atpEnd);

        AtpDetail atpDetail = new AtpDetail();
        atpDetail.setPromiseDate(atp.promiseDate());
        atpDetail.setOnHand(pool.onHand(materialId));
        atpDetail.setUndatedSupplyQty(pool.undatedQty(materialId));
        for (AtpProjector.Point p : atp.points()) {
            atpDetail.getProjection().add(new AtpProjectionPoint(p.date(), p.supply(), p.demand(), p.balance()));
        }
        out.setAtp(atpDetail);
        out.getUndatedSupply().addAll(pool.undated(materialId));

        // CTP_ONLY 是「我就要按产能推一遍」，不能被 ATP 提前短路——否则用户选了模式却看不到任何产能结论
        boolean atpShortCircuit = !"CTP_ONLY".equals(mode);
        if (atpShortCircuit && atp.promiseDate() != null && !atp.promiseDate().isAfter(requestDate)) {
            out.setPromiseDate(atp.promiseDate());
            out.setFeasible(true);
            out.setOnTime(true);
            out.setBinding("DUE_DATE_OK");
            out.setBindingDetail(describeStock(atpDetail, atp));
            return out;
        }

        // ---------- CTP ----------
        if (!"ATP_ONLY".equals(mode)) {
            Bom bom = bomByProduct.get(materialId);
            if (bom == null) {
                out.getNotes().add("物料没有生效 BOM，无法做 CTP（只能按库存 / 在途承诺）");
            } else {
                CtpDetail ctp = buildCtp(bom, linesByBom.getOrDefault(bom.getId(), List.of()), qty,
                        allMaterials, pool, profile, today, ctpEnd, out);
                out.setCtp(ctp);
                if (ctp.getPromiseDate() != null) {
                    out.setPromiseDate(ctp.getPromiseDate());
                    out.setFeasible(true);
                    out.setOnTime(!ctp.getPromiseDate().isAfter(requestDate));
                    boolean materialBound = ctp.getMaterialReadyDate() != null
                            && ctp.getMaterialReadyDate().isAfter(today);
                    out.setBinding(materialBound ? "MATERIAL" : "CAPACITY");
                    out.setBindingDetail(describeCtp(ctp, materialBound));
                    return out;
                }
                out.setPromiseDate(atp.promiseDate());
                out.setFeasible(atp.promiseDate() != null);
                out.setOnTime(false);
                out.setBinding(ctp.getMaterials().stream().anyMatch(m -> m.getReadyDate() == null)
                        ? "MATERIAL" : "CAPACITY");
                out.setBindingDetail("CTP 在 " + ctpDays + " 天窗口内算不出完工日，需要人工确认");
                return out;
            }
        }

        out.setPromiseDate(atp.promiseDate());
        out.setFeasible(atp.promiseDate() != null);
        out.setOnTime(atp.promiseDate() != null && !atp.promiseDate().isAfter(requestDate));
        out.setBinding(atp.promiseDate() == null ? "BEYOND_HORIZON" : "STOCK");
        out.setBindingDetail(atp.promiseDate() == null
                ? "ATP_ONLY：现有 + 有日期供给在 " + atpDays + " 天内凑不够 " + plain(qty)
                : describeStock(atpDetail, atp));
        return out;
    }

    /** 材料齐套日 → 有限产能正排 */
    private CtpDetail buildCtp(Bom bom, List<BomLine> bomLines, BigDecimal qty,
                               Map<Long, Material> allMaterials, SupplyDemand pool,
                               CapacityProfile profile, LocalDate today, LocalDate ctpEnd,
                               AtpLineResult out) {
        CtpDetail ctp = new CtpDetail();
        LocalDate ready = today;
        boolean materialInfeasible = false;
        String bindingMaterial = null;

        for (BomLine bl : bomLines) {
            Long componentId = bl.getComponentMaterialId();
            if (componentId == null) {
                continue;
            }
            BigDecimal required = BomQty.demand(bl.getQtyPer(), bl.getLossRate(), qty, bom.getBaseQty());
            AtpProjector.Result child = AtpProjector.project(
                    pool.onHand(componentId), pool.supplies(componentId), pool.demands(componentId),
                    required, today, ctpEnd);

            CtpMaterial row = new CtpMaterial();
            row.setComponentMaterialId(componentId);
            Material cm = allMaterials.get(componentId);
            if (cm != null) {
                row.setComponentCode(cm.getCode());
                row.setComponentName(cm.getName());
            }
            row.setRequiredQty(required);
            row.setReadyDate(child.promiseDate());
            row.setSource(sourceOf(pool, componentId, required, child.promiseDate()));
            boolean noLeadTime = cm == null || cm.getLeadTimeDays() == null || cm.getLeadTimeDays() <= 0;
            row.setUnreliable(child.promiseDate() == null
                    || ("NONE".equals(row.getSource()) && noLeadTime));
            ctp.getMaterials().add(row);

            if (row.isUnreliable()) {
                out.getMaterialWarnings().add("材料 " + (cm == null ? componentId : cm.getCode())
                        + (child.promiseDate() == null
                        ? " 在窗口内没有任何供给"
                        : " 没有任何供给且未维护采购提前期，到位日不可信"));
            }
            if (child.promiseDate() == null) {
                materialInfeasible = true;
                if (bindingMaterial == null) {
                    bindingMaterial = cm == null ? String.valueOf(componentId) : cm.getCode();
                }
            } else if (child.promiseDate().isAfter(ready)) {
                ready = child.promiseDate();
            }
        }
        if (materialInfeasible) {
            // 材料永远不齐：不给假日期（连齐套日也不给——留着会被读成「今天齐套、只是排不出来」）
            ctp.setMaterialReadyDate(null);
            return ctp;
        }
        ctp.setMaterialReadyDate(ready);

        // ---------- 工序工时 → 有限产能正排 ----------
        List<Operation> ops = bom.getRoutingId() == null ? List.of()
                : operationMapper.selectList(Wrappers.<Operation>lambdaQuery()
                .eq(Operation::getRoutingId, bom.getRoutingId())
                .orderByAsc(Operation::getSeq));
        if (ops.isEmpty()) {
            out.getNotes().add("BOM 没有绑定工艺路线（或工序为空），无法按产能推算，只能用材料齐套日");
            ctp.setPromiseDate(ready);
            return ctp;
        }

        // 工序 → Step；无资源组 / 无可用工位的工序不进放置（但要进 unassigned，不能静默丢）
        List<RcpPlanner.Step> steps = new ArrayList<>();
        List<Operation> planned = new ArrayList<>();
        for (Operation op : ops) {
            long minutes = minutes(qty, op);
            String type = op.getStationType();
            if (type == null || type.isBlank()) {
                addUnassigned(ctp, op, "NO_STATION_TYPE", minutes);
                continue;
            }
            if (!profile.hasStation(type)) {
                addUnassigned(ctp, op, "NO_AVAILABLE_STATION", minutes);
                continue;
            }
            steps.add(new RcpPlanner.Step(type, op.getSeq(), minutes));
            planned.add(op);
        }
        if (steps.isEmpty()) {
            return ctp;
        }

        RcpPlanner.PlaceResult placed = RcpPlanner.placeForward(steps, ready,
                (type, date) -> profile.remaining(type, date));

        // 装不下的工序既没有片段，也不能留在游标序列里（否则后面的片段会算到它头上）
        List<RcpPlanner.Step> fillable = new ArrayList<>();
        List<Operation> fillableOps = new ArrayList<>();
        for (int i = 0; i < steps.size(); i++) {
            RcpPlanner.Step st = steps.get(i);
            RcpPlanner.Abandoned bad = placed.abandoned().stream()
                    .filter(a -> Objects.equals(a.seq(), st.seq())).findFirst().orElse(null);
            if (bad != null) {
                addUnassigned(ctp, planned.get(i), "NO_CAPACITY", bad.minutes());
                continue;
            }
            fillable.add(st);
            fillableOps.add(planned.get(i));
        }

        Map<Integer, CtpStep> bySeq = new LinkedHashMap<>();
        for (Operation op : fillableOps) {
            CtpStep step = new CtpStep();
            step.setSeq(op.getSeq());
            step.setName(op.getName());
            step.setStationType(op.getStationType());
            bySeq.put(op.getSeq(), step);
            ctp.getSteps().add(step);
        }
        // 片段顺序 = 工序顺序（fill 内部逐工序装），用游标按各工序分钟回填
        int idx = 0;
        long acc = 0;
        for (RcpPlanner.Slice slice : placed.slices()) {
            while (idx < fillable.size() && acc >= fillable.get(idx).minutes()) {
                acc -= fillable.get(idx).minutes();
                idx++;
            }
            if (idx >= fillable.size()) {
                break;
            }
            CtpStep step = bySeq.get(fillable.get(idx).seq());
            if (step != null) {
                step.getSlices().add(new CtpSlice(slice.date(), slice.minutes()));
            }
            acc += slice.minutes();
        }
        ctp.setPromiseDate(placed.latest());
        if (ctp.getPromiseDate() != null) {
            out.getNotes().add("承诺日按「材料齐套日 " + ready + " + 剩余产能正排」估算，未考虑换型与工序重叠");
        }
        return ctp;
    }

    private void addUnassigned(CtpDetail ctp, Operation op, String reason, long minutes) {
        CtpUnassigned row = new CtpUnassigned();
        if (op != null) {
            row.setSeq(op.getSeq());
            row.setOperationName(op.getName());
            row.setStationType(op.getStationType());
        }
        row.setReason(reason);
        row.setMinutes(minutes);
        ctp.getUnassigned().add(row);
    }

    // ------------------------------------------------------------------ 取数

    private Map<Long, Material> loadMaterials(java.util.Collection<Long> erpIds) {
        Map<Long, Material> map = new HashMap<>();
        List<Long> ids = erpIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return map;
        }
        materialMapper.selectList(Wrappers.<Material>lambdaQuery()
                        .in(Material::getErpMaterialId, ids))
                .forEach(m -> map.put(m.getErpMaterialId(), m));
        return map;
    }

    private Map<Long, Bom> loadActiveBoms(List<Long> productIds) {
        Map<Long, Bom> map = new HashMap<>();
        if (productIds.isEmpty()) {
            return map;
        }
        bomMapper.selectList(Wrappers.<Bom>lambdaQuery()
                        .in(Bom::getProductMaterialId, productIds)
                        .eq(Bom::getStatus, "ACTIVE")
                        .orderByDesc(Bom::getId))
                .forEach(b -> map.putIfAbsent(b.getProductMaterialId(), b));
        return map;
    }

    private Map<Long, List<BomLine>> loadBomLines(java.util.Collection<Bom> boms) {
        Map<Long, List<BomLine>> map = new HashMap<>();
        List<Long> bomIds = boms.stream().map(Bom::getId).filter(Objects::nonNull).distinct().toList();
        if (bomIds.isEmpty()) {
            return map;
        }
        bomLineMapper.selectList(Wrappers.<BomLine>lambdaQuery()
                        .in(BomLine::getBomId, bomIds)
                        .orderByAsc(BomLine::getLineNo))
                .forEach(l -> map.computeIfAbsent(l.getBomId(), k -> new ArrayList<>()).add(l));
        return map;
    }

    /** 一次把「库存 / 在途 / 已承诺销售 / 未结工单」全取回来，按物料分桶 */
    private SupplyDemand loadPool(List<Long> materialIds, LocalDate today, LocalDate to, Long excludeSalesItemId) {
        SupplyDemand pool = new SupplyDemand();
        List<Long> ids = materialIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return pool;
        }
        Map<Long, BigDecimal> stock = stockSummaryPort.availableByMaterials(ids);
        if (stock == null) {
            pool.erpMissing = true;
        } else {
            stock.forEach(pool.onHand::put);
        }

        List<MaterialInTransitDatedPort.InTransitBucket> buckets = inTransitPort.inTransitBuckets(ids);
        for (MaterialInTransitDatedPort.InTransitBucket b : buckets) {
            if (b.qty() == null || b.qty().signum() <= 0) {
                continue;
            }
            if (b.dueDate() == null) {
                pool.undated.computeIfAbsent(b.materialId(), k -> new ArrayList<>())
                        .add(new UndatedSupply("PURCHASE_IN_TRANSIT", b.qty(), null));
                pool.undatedQty.merge(b.materialId(), b.qty(), BigDecimal::add);
            } else {
                pool.supply.computeIfAbsent(b.materialId(), k -> new ArrayList<>())
                        .add(new Item(b.dueDate(), b.qty()));
            }
        }

        List<SalesDemandLine> sales = salesDemandPort.openSalesItems(
                today.minusDays(DEMAND_LOOKBACK_DAYS), to);
        if (sales == null) {
            pool.erpMissing = true;
        } else {
            for (SalesDemandLine s : sales) {
                if (s.getMaterialId() == null || s.getOpenQty() == null || s.getOpenQty().signum() <= 0) {
                    continue;
                }
                if (excludeSalesItemId != null && excludeSalesItemId.equals(s.getItemId())) {
                    continue;
                }
                pool.demand.computeIfAbsent(s.getMaterialId(), k -> new ArrayList<>())
                        .add(new Item(s.getDeliveryDate(), s.getOpenQty()));
            }
        }

        // 未结工单的在制量：有交期的按交期供，没有交期的单列
        List<WorkOrder> orders = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                .in(WorkOrder::getProductMaterialId, ids)
                .notIn(WorkOrder::getStatus, ENDED_ORDER));
        for (WorkOrder o : orders) {
            BigDecimal rest = remainder(o.getPlanQty(), o.getProducedQty(), o.getScrapQty());
            if (rest.signum() <= 0) {
                continue;
            }
            if (o.getDueTime() == null) {
                pool.undated.computeIfAbsent(o.getProductMaterialId(), k -> new ArrayList<>())
                        .add(new UndatedSupply("WORK_ORDER", rest, o.getDocNo()));
                pool.undatedQty.merge(o.getProductMaterialId(), rest, BigDecimal::add);
            } else {
                pool.supply.computeIfAbsent(o.getProductMaterialId(), k -> new ArrayList<>())
                        .add(new Item(o.getDueTime().toLocalDate(), rest));
            }
        }
        return pool;
    }

    // ------------------------------------------------------------------ 描述

    private String describeStock(AtpDetail atp, AtpProjector.Result result) {
        BigDecimal hand = atp.getOnHand() == null ? BigDecimal.ZERO : atp.getOnHand();
        // 全程没有负余额 = 现有量就够，与「第一个点是不是起点」无关：
        // 第一个点的 demand 往往就是本次承诺量本身，按它非零去判断会写出「靠新增供给补齐」的假话
        if (result.minBalance() != null && result.minBalance().signum() >= 0) {
            return "现有 " + plain(hand) + " 已可满足，承诺后最低余额 " + plain(result.minBalance());
        }
        String when = result.promiseDate() == null ? "窗口内都给不出" : result.promiseDate().toString();
        String gap = result.minBalance() != null && result.minBalance().signum() < 0
                ? "，最深缺口 " + plain(result.minBalance().negate()) : "";
        return result.promiseDate() == null
                ? "现有 " + plain(hand) + gap + "，有日期供给在窗口内始终不足"
                : "现有 " + plain(hand) + "，到 " + when + " 靠新增供给补齐" + gap;
    }

    private String describeCtp(CtpDetail ctp, boolean materialBound) {
        if (materialBound) {
            String code = ctp.getMaterials().stream()
                    .filter(m -> Objects.equals(m.getReadyDate(), ctp.getMaterialReadyDate()))
                    .map(CtpMaterial::getComponentCode)
                    .filter(Objects::nonNull)
                    .findFirst().orElse("材料");
            return "材料齐套日 " + ctp.getMaterialReadyDate() + "（" + code + " 最晚到），之后排产到 "
                    + ctp.getPromiseDate();
        }
        String type = ctp.getSteps().stream()
                .filter(s -> !s.getSlices().isEmpty())
                .map(CtpStep::getStationType)
                .filter(Objects::nonNull)
                .reduce((a, b) -> b)
                .orElse("资源组");
        return "材料齐备，产能按 " + type + " 剩余能力排到 " + ctp.getPromiseDate();
    }

    private String sourceOf(SupplyDemand pool, Long materialId, BigDecimal required, LocalDate ready) {
        if (ready == null) {
            return "NONE";
        }
        BigDecimal hand = pool.onHand(materialId);
        if (hand.compareTo(required) >= 0) {
            return "ON_HAND";
        }
        return pool.supplies(materialId).stream().anyMatch(s -> s.date() != null
                && !s.date().isAfter(ready)) ? "IN_TRANSIT" : "WORK_ORDER";
    }

    /** 与排程/RCCP 同式：ceil(数量 × 单件工时)，至少 1 分钟 */
    private long minutes(BigDecimal qty, Operation op) {
        BigDecimal perUnit = op.getStdMinutes();
        if (perUnit == null || perUnit.compareTo(BigDecimal.ZERO) <= 0) {
            perUnit = BigDecimal.valueOf(defaultOperationMinutes);
        }
        BigDecimal q = qty == null || qty.signum() <= 0 ? BigDecimal.ONE : qty;
        return Math.max(1L, q.multiply(perUnit).setScale(0, RoundingMode.CEILING).longValue());
    }

    private static BigDecimal remainder(BigDecimal plan, BigDecimal produced, BigDecimal scrap) {
        BigDecimal p = plan == null ? BigDecimal.ZERO : plan;
        BigDecimal d = produced == null ? BigDecimal.ZERO : produced;
        BigDecimal s = scrap == null ? BigDecimal.ZERO : scrap;
        BigDecimal rest = p.subtract(d).subtract(s);
        return rest.signum() < 0 ? BigDecimal.ZERO : rest;
    }

    private static String normalizeMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return "AUTO";
        }
        String m = mode.trim().toUpperCase();
        if (!"AUTO".equals(m) && !"ATP_ONLY".equals(m) && !"CTP_ONLY".equals(m)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "mode 只能是 AUTO / ATP_ONLY / CTP_ONLY");
        }
        return m;
    }

    private static String plain(BigDecimal v) {
        return v == null ? "0" : v.stripTrailingZeros().toPlainString();
    }

    /** 按物料分桶的供给 / 需求池 */
    private static final class SupplyDemand {
        private final Map<Long, BigDecimal> onHand = new HashMap<>();
        private final Map<Long, List<Item>> supply = new HashMap<>();
        private final Map<Long, List<Item>> demand = new HashMap<>();
        private final Map<Long, List<UndatedSupply>> undated = new HashMap<>();
        private final Map<Long, BigDecimal> undatedQty = new HashMap<>();
        private boolean erpMissing;

        BigDecimal onHand(Long id) {
            return onHand.getOrDefault(id, BigDecimal.ZERO);
        }

        List<Item> supplies(Long id) {
            return supply.getOrDefault(id, List.of());
        }

        List<Item> demands(Long id) {
            return demand.getOrDefault(id, List.of());
        }

        List<UndatedSupply> undated(Long id) {
            return undated.getOrDefault(id, List.of()).stream()
                    .sorted(Comparator.comparing(UndatedSupply::getSource))
                    .collect(Collectors.toList());
        }

        BigDecimal undatedQty(Long id) {
            return undatedQty.getOrDefault(id, BigDecimal.ZERO);
        }
    }
}
