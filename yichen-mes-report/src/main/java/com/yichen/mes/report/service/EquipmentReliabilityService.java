package com.yichen.mes.report.service;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.report.dto.EquipmentReliabilityResult;
import com.yichen.mes.report.dto.EquipmentReliabilityRow;
import com.yichen.mes.report.dto.EquipmentReliabilitySummary;
import com.yichen.mes.report.repository.ReportRepository;
import com.yichen.mes.report.repository.ReportRepository.CheckStatRow;
import com.yichen.mes.report.repository.ReportRepository.CorrectiveTaskRow;
import com.yichen.mes.report.repository.ReportRepository.EquipmentOutputRow;
import com.yichen.mes.report.repository.ReportRepository.EquipmentRefRow;
import com.yichen.mes.report.repository.ReportRepository.EquipmentSpanRow;
import com.yichen.mes.report.repository.ReportRepository.SpareCostRow;
import com.yichen.mes.report.repository.ReportRepository.StopReasonRow;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * M41 设备可靠性报表：MTBF / MTTR / 维修成本 / 点检异常率。
 *
 * <p>纯读聚合，无表、无快照。三条口径决定了这份报表能不能被信任：
 * <ol>
 *   <li><b>故障次数用停机区间，不用维修单</b>——单据是人开的，坏了没开单就会让指标虚高；</li>
 *   <li><b>可用性复用 {@link EquipmentOeeCalculator}</b>——自己再算一套，两个页面必然给出两个数字；</li>
 *   <li><b>汇总池化</b>（Σ分子 ÷ Σ分母），绝不平均各行。</li>
 * </ol>
 * 设计见 {@code docs/equipment-reliability-design.md}。
 */
@Service
@RequiredArgsConstructor
public class EquipmentReliabilityService {

    /** 上限一年：再长就该做年度分析，而不是一张逐设备的表 */
    static final int MAX_DAYS = 366;
    /** 默认 30 天：故障是稀疏事件，7 天窗口里大多数设备都是 0 次 */
    static final int DEFAULT_DAYS = 30;
    private static final String FAILURE_CATEGORY = "EQUIP_FAILURE";
    private static final BigDecimal SIXTY = BigDecimal.valueOf(60);

    static final String NOTE =
            "MTTR 按停机区间（设备停着的全部时长，含非班次与等件时间）÷ 故障次数；「平均修复（工时）」按维修任务"
                    + " started→finished ÷ 完成单数，两者口径不同、不等是正常的。故障只算原因为设备故障且非计划的停机区间，"
                    + "未分类停机单列、不计入故障。可用性与运行时长与设备 OEE 报表同源（班次口径），故障停机分钟为全天口径，"
                    + "其班内部分与损失瀑布的「设备故障」行可对账。备件成本只算已出库单，不含人工与工时。点检异常率不计 NA 与草稿单。"
                    + "合计行一律先合并分子分母再做除法，不是各行平均。";

    private final ReportRepository repository;
    private final EquipmentCalendarPlanner calendarPlanner;

    public EquipmentReliabilityResult report(LocalDate fromDate, LocalDate toDate, Long equipmentId) {
        long tenantId = currentTenant();
        LocalDate today = LocalDate.now();
        LocalDate end = toDate == null ? today : toDate;
        LocalDate start = fromDate == null ? end.minusDays(DEFAULT_DAYS - 1L) : fromDate;
        if (start.isAfter(end)) {
            LocalDate tmp = start;
            start = end;
            end = tmp;
        }
        if (ChronoUnit.DAYS.between(start, end) + 1 > MAX_DAYS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "查询区间不能超过 " + MAX_DAYS + " 天");
        }
        LocalDateTime from = start.atStartOfDay();
        LocalDateTime to = end.plusDays(1).atStartOfDay();
        LocalDateTime now = LocalDateTime.now();
        // 未来按 now 收口：开区间会把「还没发生的时间」算成运行/停机（与 OEE 报表同一规则）
        LocalDateTime effectiveTo = to.isAfter(now) ? now : to;

        EquipmentCalendarPlanner.CalendarPlan plan = calendarPlanner.plan(tenantId, equipmentId, from, effectiveTo);
        if (equipmentId != null && !plan.refs().containsKey(equipmentId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "设备不存在");
        }

        Map<String, StopReasonRow> reasons = new HashMap<>();
        for (StopReasonRow r : repository.stopReasons(tenantId)) {
            reasons.put(r.code(), r);
        }

        List<EquipmentSpanRow> spans = repository.equipmentSpans(tenantId, from, effectiveTo, equipmentId);

        // ---- 1) 故障统计：区间条数 + 全天时长 + 班内时长（班内那份用于与损失瀑布对账）
        Map<Long, DownBucket> downs = new LinkedHashMap<>();
        for (EquipmentSpanRow r : spans) {
            if (!"DOWN".equals(r.state())) {
                continue;
            }
            long minutes = EquipmentOeeCalculator.overlapMinutes(r.start(), r.end(), from, effectiveTo);
            if (minutes <= 0) {
                continue;
            }
            LocalDateTime s = r.start().isBefore(from) ? from : r.start();
            LocalDateTime e = r.end() == null ? effectiveTo : (r.end().isAfter(effectiveTo) ? effectiveTo : r.end());
            long shiftMinutes = shiftOverlap(plan.intervals().get(r.equipmentId()), s, e, minutes);

            DownBucket b = downs.computeIfAbsent(r.equipmentId(), k -> new DownBucket());
            StopReasonRow reason = r.reasonCode() == null ? null : reasons.get(r.reasonCode());
            if (reason == null) {
                b.unclassifiedCount++;
                b.unclassifiedMinutes += minutes;
            } else if (Boolean.TRUE.equals(reason.planned())) {
                b.plannedCount++;
            } else if (FAILURE_CATEGORY.equals(reason.lossCategory())) {
                b.failureCount++;
                b.failureMinutes += minutes;
                b.failureShiftMinutes += shiftMinutes;
            } else {
                b.otherCount++;
                b.otherMinutes += minutes;
            }
        }

        // ---- 2) 可用性 / 运行时长：整段喂给 OEE 计算器，与 /report/equipment-oee 完全同源
        List<EquipmentOutputRow> outputs = repository.equipmentOutput(tenantId, from, to);
        List<Long> ids = new ArrayList<>();
        spans.forEach(r -> ids.add(r.equipmentId()));
        outputs.forEach(r -> {
            if (equipmentId == null || equipmentId.equals(r.equipmentId())) {
                ids.add(r.equipmentId());
            }
        });
        List<EquipmentOeeCalculator.EquipmentInfo> infos = new ArrayList<>();
        for (Long id : ids.stream().distinct().toList()) {
            EquipmentRefRow ref = plan.refs().get(id);
            infos.add(new EquipmentOeeCalculator.EquipmentInfo(
                    id,
                    ref == null ? String.valueOf(id) : ref.code(),
                    ref == null ? null : ref.name(),
                    plan.sources().get(id)));
        }
        List<EquipmentOeeCalculator.SpanRow> spanRows = new ArrayList<>();
        for (EquipmentSpanRow r : spans) {
            spanRows.add(new EquipmentOeeCalculator.SpanRow(
                    r.equipmentId(), r.state(), r.reasonCode(), r.start(), r.end()));
        }
        List<EquipmentOeeCalculator.OutputRow> outputRows = new ArrayList<>();
        for (EquipmentOutputRow r : outputs) {
            if (equipmentId != null && !equipmentId.equals(r.equipmentId())) {
                continue;
            }
            outputRows.add(new EquipmentOeeCalculator.OutputRow(
                    r.equipmentId(), r.qualifiedQty(), r.scrapQty(), r.idealMinutes()));
        }
        Map<Long, com.yichen.mes.report.dto.EquipmentOeeRow> oeeRows = new HashMap<>();
        EquipmentOeeCalculator.compute(infos, spanRows, outputRows, plan.intervals(), plan.plannedReasonCodes(),
                        plan.refs().size(), from, effectiveTo, null)
                .rows()
                .forEach(row -> oeeRows.put(row.equipmentId(), row));

        // ---- 3) 成本 / 维修单 / 点检
        Map<Long, SpareCostRow> spare = new HashMap<>();
        for (SpareCostRow r : repository.spareCostByEquipment(tenantId, from, effectiveTo, equipmentId)) {
            spare.put(r.equipmentId(), r);
        }
        Map<Long, CorrectiveTaskRow> tasks = new HashMap<>();
        for (CorrectiveTaskRow r : repository.correctiveTasksByEquipment(tenantId, from, effectiveTo, equipmentId)) {
            tasks.put(r.equipmentId(), r);
        }
        Map<Long, CheckStatRow> checks = new HashMap<>();
        for (CheckStatRow r : repository.checkStatsByEquipment(tenantId, start, end, equipmentId)) {
            checks.put(r.equipmentId(), r);
        }

        // ---- 4) 只列窗口内有活动的设备；显式指定设备时即使没数据也回一行
        Set<Long> active = new HashSet<>();
        for (Long id : oeeRows.keySet()) {
            // 已删设备没有班次区间，OEE 只能给出 run=0 的空行；只有存在停机区间时才补一行
            if (plan.refs().get(id) != null || downs.containsKey(id)) {
                active.add(id);
            }
        }
        active.addAll(downs.keySet());
        active.addAll(spare.keySet());
        active.addAll(tasks.keySet());
        active.addAll(checks.keySet());
        if (equipmentId != null) {
            active.add(equipmentId);
        }

        List<EquipmentReliabilityRow> rows = new ArrayList<>();
        // 合计的平均修复用工时原始秒数池化（用「均值 × 单数」反推会引入舍入误差，D7）
        BigDecimal repairSecondsTotal = BigDecimal.ZERO;
        int repairDoneTotal = 0;
        for (Long id : active) {
            EquipmentRefRow ref = plan.refs().get(id);
            // 设备主数据被删但区间还在：与 OEE 报表一致，用 id 兜底显示，绝不静默丢掉一行
            String code = ref == null ? String.valueOf(id) : ref.code();
            String name = ref == null ? null : ref.name();
            com.yichen.mes.report.dto.EquipmentOeeRow oee = oeeRows.get(id);
            DownBucket down = downs.getOrDefault(id, new DownBucket());
            SpareCostRow sp = spare.get(id);
            CorrectiveTaskRow tk = tasks.get(id);
            CheckStatRow ck = checks.get(id);

            long run = oee == null ? 0 : oee.runMinutes();
            long plannedProduction = oee == null ? 0 : oee.plannedProductionMinutes();
            int done = tk == null ? 0 : tk.doneCount();
            int open = tk == null ? 0 : tk.openCount();
            int ok = ck == null ? 0 : ck.okCount();
            int ng = ck == null ? 0 : ck.ngCount();
            if (tk != null && done > 0 && tk.repairSeconds() != null) {
                repairSecondsTotal = repairSecondsTotal.add(tk.repairSeconds());
                repairDoneTotal += done;
            }

            rows.add(new EquipmentReliabilityRow(
                    id,
                    code,
                    name,
                    oee == null ? null : oee.availability(),
                    run,
                    plannedProduction,
                    down.failureCount,
                    down.failureMinutes,
                    down.failureShiftMinutes,
                    average(down.failureMinutes, down.failureCount),
                    mtbf(run, down.failureCount),
                    down.otherCount,
                    down.otherMinutes,
                    down.unclassifiedCount,
                    down.unclassifiedMinutes,
                    down.plannedCount,
                    done,
                    open,
                    tk == null ? null : minutes(tk.repairSeconds(), done),
                    sp == null ? 0 : sp.issueCount(),
                    money(sp == null ? null : sp.totalAmount()),
                    money(sp == null ? null : sp.correctiveAmount()),
                    ck == null ? 0 : ck.sheetCount(),
                    ok,
                    ng,
                    ratio(ng, ok + ng)));
        }
        rows.sort(Comparator
                .comparingLong(EquipmentReliabilityRow::failureDownMinutes).reversed()
                .thenComparing(Comparator.comparing((EquipmentReliabilityRow r) -> r.spareCost()).reversed())
                .thenComparing(EquipmentReliabilityRow::equipmentCode,
                        Comparator.nullsLast(Comparator.naturalOrder())));

        return new EquipmentReliabilityResult(start.toString(), end.toString(), effectiveTo.toString(),
                plan.refs().size(), rows, summarize(plan.refs().size(), rows, repairSecondsTotal, repairDoneTotal), NOTE);
    }

    /** 合计：全部 Σ 后再做除法（AGENTS 坑 118） */
    private EquipmentReliabilitySummary summarize(int equipmentCount, List<EquipmentReliabilityRow> rows,
                                                  BigDecimal repairSecondsTotal, int repairDoneTotal) {
        long run = 0;
        long plannedProduction = 0;
        int failureCount = 0;
        long failureDown = 0;
        int otherCount = 0;
        int unclassifiedCount = 0;
        int plannedCount = 0;
        int done = 0;
        int open = 0;
        BigDecimal spareCost = BigDecimal.ZERO;
        BigDecimal correctiveCost = BigDecimal.ZERO;
        int sheets = 0;
        int ok = 0;
        int ng = 0;
        for (EquipmentReliabilityRow r : rows) {
            run += r.runMinutes();
            plannedProduction += r.plannedProductionMinutes();
            failureCount += r.failureCount();
            failureDown += r.failureDownMinutes();
            otherCount += r.otherDownCount();
            unclassifiedCount += r.unclassifiedDownCount();
            plannedCount += r.plannedDownCount();
            done += r.correctiveDoneCount();
            open += r.correctiveOpenCount();
            spareCost = spareCost.add(r.spareCost());
            correctiveCost = correctiveCost.add(r.correctiveCost());
            sheets += r.checkSheetCount();
            ok += r.checkOkCount();
            ng += r.checkNgCount();
        }
        return new EquipmentReliabilitySummary(
                equipmentCount,
                rows.size(),
                ratio(run, plannedProduction),
                run,
                plannedProduction,
                failureCount,
                failureDown,
                average(failureDown, failureCount),
                mtbf(run, failureCount),
                otherCount,
                unclassifiedCount,
                plannedCount,
                done,
                open,
                minutes(repairSecondsTotal, repairDoneTotal),
                money(spareCost),
                money(correctiveCost),
                sheets,
                ok,
                ng,
                ratio(ng, ok + ng));
    }

    /** 区间与班次区间的重叠分钟（班次自身重叠时按 covered 收口，与计算器同款） */
    private static long shiftOverlap(List<ShiftInterval> shifts, LocalDateTime start, LocalDateTime end,
                                     long covered) {
        if (shifts == null || shifts.isEmpty()) {
            return 0;
        }
        long inside = 0;
        for (ShiftInterval iv : shifts) {
            if (iv.start() == null || iv.end() == null) {
                continue;
            }
            LocalDateTime s = start.isAfter(iv.start()) ? start : iv.start();
            LocalDateTime e = end.isBefore(iv.end()) ? end : iv.end();
            if (e.isAfter(s)) {
                inside += Duration.between(s, e).toMinutes();
            }
        }
        return Math.min(inside, covered);
    }

    /** MTTR：停机分钟 ÷ 次数；无故障为 null（0 会被读成「每分钟坏一次」） */
    private static BigDecimal average(long minutes, int count) {
        if (count <= 0) {
            return null;
        }
        return BigDecimal.valueOf(minutes).divide(BigDecimal.valueOf(count), 1, RoundingMode.HALF_UP);
    }

    /** MTBF：运行分钟 ÷ 60 ÷ 次数；无故障或无运行为 null */
    private static BigDecimal mtbf(long runMinutes, int failureCount) {
        if (failureCount <= 0 || runMinutes <= 0) {
            return null;
        }
        return BigDecimal.valueOf(runMinutes)
                .divide(SIXTY.multiply(BigDecimal.valueOf(failureCount)), 1, RoundingMode.HALF_UP);
    }

    /** 秒 → 分钟（人均），count 为 0 或空值 → null */
    private static BigDecimal minutes(BigDecimal seconds, int count) {
        if (seconds == null || count <= 0) {
            return null;
        }
        return seconds.divide(SIXTY.multiply(BigDecimal.valueOf(count)), 1, RoundingMode.HALF_UP);
    }

    /** 0~1 比率（scale 4，与报表模块其它比率同精度）；分母 0 → null */
    private static Double ratio(long numerator, long denominator) {
        if (denominator <= 0) {
            return null;
        }
        return BigDecimal.valueOf(numerator)
                .divide(BigDecimal.valueOf(denominator), 4, RoundingMode.HALF_UP)
                .doubleValue();
    }

    private static BigDecimal money(BigDecimal v) {
        return (v == null ? BigDecimal.ZERO : v).setScale(2, RoundingMode.HALF_UP);
    }

    private static long currentTenant() {
        Long tenantId = TenantContext.getTenantId();
        // 单租户部署兜底：无登录上下文（定时任务/健康检查）时按 1 号租户读取，与 ReportService 一致
        return tenantId == null ? 1L : tenantId;
    }

    /** 单个设备的 DOWN 区间分解（故障 / 其它 / 未分类 / 计划） */
    private static final class DownBucket {
        int failureCount;
        long failureMinutes;
        long failureShiftMinutes;
        int otherCount;
        long otherMinutes;
        int unclassifiedCount;
        long unclassifiedMinutes;
        int plannedCount;
    }
}
