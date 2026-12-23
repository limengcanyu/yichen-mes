package com.yichen.mes.report.service;

import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.report.dto.DashboardOverview;
import com.yichen.mes.report.dto.EquipmentLossResult;
import com.yichen.mes.report.dto.EquipmentReliabilityResult;
import com.yichen.mes.report.dto.EquipmentOeeRow;
import com.yichen.mes.report.dto.EquipmentOeeResult;
import com.yichen.mes.report.dto.EquipmentOeeTrendResult;
import com.yichen.mes.report.dto.EquipmentSpanView;
import com.yichen.mes.report.dto.OeeResult;
import com.yichen.mes.report.dto.SpcChart;
import com.yichen.mes.report.dto.TrendPoint;
import com.yichen.mes.report.repository.ReportRepository;
import com.yichen.mes.report.repository.ReportRepository.EquipmentOutputRow;
import com.yichen.mes.report.repository.ReportRepository.EquipmentRefRow;
import com.yichen.mes.report.repository.ReportRepository.EquipmentSpanRow;
import com.yichen.mes.report.repository.ReportRepository.StopReasonRow;
import com.yichen.mes.report.repository.ReportRepository.OeeTaskRow;
import com.yichen.mes.report.repository.ReportRepository.SpcPointRow;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 报表服务：车间看板总览、产量趋势、OEE、SPC。
 * 只读聚合，不写任何业务数据。
 */
@Service
@RequiredArgsConstructor
public class ReportService {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MM-dd");
    private static final Set<String> WIP_STATUS = Set.of("RELEASED", "IN_PROGRESS", "ON_HOLD");
    private static final Set<String> DONE_STATUS = Set.of("COMPLETED", "CLOSED");

    private final ReportRepository repository;
    /** 设备 + 班次区间规划（M36-B 抽到独立组件，M37 趋势页共用） */
    private final EquipmentCalendarPlanner calendarPlanner;
    private final EquipmentOeeTrendService trendService;
    /** M41 设备可靠性（MTBF/MTTR/维修成本），口径与自审见 docs/equipment-reliability-design.md */
    private final EquipmentReliabilityService reliabilityService;

    /** 看板总览，days 为统计窗口天数（含今天） */
    public DashboardOverview overview(int days) {
        long tenantId = currentTenant();
        int window = clamp(days, 7, 90);

        LocalDate today = LocalDate.now();
        LocalDate start = today.minusDays(window - 1L);
        LocalDateTime from = start.atStartOfDay();
        LocalDateTime to = today.plusDays(1).atStartOfDay();

        var sum = repository.sumOutput(tenantId, from, to);
        var todaySum = repository.sumOutput(tenantId, today.atStartOfDay(), to);

        long wip = 0;
        long done = 0;
        long total = 0;
        List<DashboardOverview.StatusCount> statusList = new ArrayList<>();
        for (var row : repository.countWorkOrderByStatus(tenantId)) {
            total += row.count();
            if (WIP_STATUS.contains(row.status())) {
                wip += row.count();
            }
            if (DONE_STATUS.contains(row.status())) {
                done += row.count();
            }
            statusList.add(new DashboardOverview.StatusCount(row.status(), row.count()));
        }

        var onTime = repository.onTimeStat(tenantId, from);
        var pass = repository.inspectionPassStat(tenantId, from);

        return new DashboardOverview(
                start.toString(), today.toString(),
                nz(sum.qualifiedQty()), nz(sum.scrapQty()),
                rate(sum.qualifiedQty(), nz(sum.qualifiedQty()).add(nz(sum.scrapQty()))),
                nz(todaySum.qualifiedQty()),
                wip, total, done,
                rate(BigDecimal.valueOf(onTime.ontime()), BigDecimal.valueOf(onTime.total())),
                pass.total(),
                rate(BigDecimal.valueOf(pass.passed()), BigDecimal.valueOf(pass.total())),
                repository.countOpenNcr(tenantId),
                repository.countPendingTasks(tenantId),
                statusList);
    }

    /** 产量趋势，缺失日期补零，保证折线连续 */
    public List<TrendPoint> outputTrend(int days) {
        long tenantId = currentTenant();
        int window = clamp(days, 7, 90);
        LocalDate today = LocalDate.now();
        LocalDate start = today.minusDays(window - 1L);
        LocalDateTime from = start.atStartOfDay();
        LocalDateTime to = today.plusDays(1).atStartOfDay();

        Map<LocalDate, TrendPoint> byDate = new LinkedHashMap<>();
        for (LocalDate d = start; !d.isAfter(today); d = d.plusDays(1)) {
            byDate.put(d, new TrendPoint(d.toString(), BigDecimal.ZERO, BigDecimal.ZERO));
        }
        for (var row : repository.outputTrend(tenantId, from, to)) {
            byDate.put(row.date(), new TrendPoint(row.date().toString(),
                    nz(row.qualifiedQty()), nz(row.scrapQty())));
        }
        return new ArrayList<>(byDate.values());
    }

    /** OEE 三率，默认统计近 30 天已完工工序任务 */
    public OeeResult oee(int days) {
        long tenantId = currentTenant();
        int window = clamp(days, 30, 365);
        LocalDate today = LocalDate.now();
        LocalDate start = today.minusDays(window - 1L);
        LocalDateTime from = start.atStartOfDay();

        List<OeeTaskRow> tasks = repository.completedTasksWithHours(tenantId, from);
        var downtimes = repository.downtimeEvents(tenantId, from);
        return OeeCalculator.compute(tasks, downtimes, start.toString(), today.toString());
    }

    /**
     * 设备口径 OEE（ISO 22400）：时间取采集的状态区间，产出取该设备的报工。
     * 窗口默认近 7 天；from/to 为空时按今天往前推。
     */
    public EquipmentOeeResult equipmentOee(LocalDate fromDate, LocalDate toDate, Long equipmentId) {
        long tenantId = currentTenant();
        LocalDate today = LocalDate.now();
        LocalDate end = toDate == null ? today : toDate;
        LocalDate start = fromDate == null ? end.minusDays(6) : fromDate;
        if (start.isAfter(end)) {
            LocalDate tmp = start;
            start = end;
            end = tmp;
        }
        LocalDateTime from = start.atStartOfDay();
        LocalDateTime to = end.plusDays(1).atStartOfDay();
        // 未来的时间按 now 收口，否则开区间会把「还没发生的时间」算成运行时长
        LocalDateTime effectiveTo = to.isAfter(LocalDateTime.now()) ? LocalDateTime.now() : to;

        List<EquipmentSpanRow> spans = repository.equipmentSpans(tenantId, from, effectiveTo, equipmentId);
        List<EquipmentOutputRow> outputs = repository.equipmentOutput(tenantId, from, to);
        EquipmentCalendarPlanner.CalendarPlan plan = calendarPlanner.plan(tenantId, equipmentId, from, effectiveTo);

        List<Long> ids = new ArrayList<>();
        spans.forEach(r -> ids.add(r.equipmentId()));
        outputs.forEach(r -> {
            if (equipmentId == null || equipmentId.equals(r.equipmentId())) {
                ids.add(r.equipmentId());
            }
        });
        List<Long> distinct = ids.stream().distinct().toList();
        Map<Long, EquipmentRefRow> refs = plan.refs();
        List<EquipmentOeeCalculator.EquipmentInfo> infos = new ArrayList<>();
        for (Long id : distinct) {
            EquipmentRefRow ref = refs.get(id);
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
        EquipmentOeeResult result = EquipmentOeeCalculator.compute(
                infos, spanRows, outputRows, plan.intervals(), plan.plannedReasonCodes(),
                plan.refs().size(), from, effectiveTo, null);
        // 窗口展示用请求的日期，计算用收口后的时间
        return new EquipmentOeeResult(start.toString(), end.toString(),
                result.summary(), result.rows(), result.note());
    }

    /** 单台设备 OEE 逐日趋势（M37），实现见 {@link EquipmentOeeTrendService} */
    public EquipmentOeeTrendResult equipmentOeeTrend(java.time.LocalDate fromDate, java.time.LocalDate toDate,
                                                     Long equipmentId) {
        return trendService.trend(fromDate, toDate, equipmentId);
    }

    /**
     * 设备损失瀑布 + 停机原因帕累托（M35）。
     *
     * <p>与 {@link #equipmentOee} 用同一批状态区间：{@code summary.downMinutes} 两者相等（可对账），
     * 区别只在这里把 DOWN 拆成 planned / 设备侧 / 外部 / 未分类 / 微停。
     */
    public EquipmentLossResult equipmentLoss(LocalDate fromDate, LocalDate toDate, Long equipmentId,
                                             int minStopSeconds) {
        long tenantId = currentTenant();
        LocalDate today = LocalDate.now();
        LocalDate end = toDate == null ? today : toDate;
        LocalDate start = fromDate == null ? end.minusDays(6) : fromDate;
        if (start.isAfter(end)) {
            LocalDate tmp = start;
            start = end;
            end = tmp;
        }
        LocalDateTime from = start.atStartOfDay();
        LocalDateTime to = end.plusDays(1).atStartOfDay();
        LocalDateTime effectiveTo = to.isAfter(LocalDateTime.now()) ? LocalDateTime.now() : to;

        EquipmentCalendarPlanner.CalendarPlan plan = calendarPlanner.plan(tenantId, equipmentId, from, effectiveTo);
        int equipmentCount = plan.refs().size();

        Map<String, EquipmentLossCalculator.ReasonInfo> reasons = new HashMap<>();
        for (StopReasonRow r : repository.stopReasons(tenantId)) {
            reasons.put(r.code(), new EquipmentLossCalculator.ReasonInfo(
                    r.code(), r.name(), r.lossCategory(), Boolean.TRUE.equals(r.planned())));
        }

        List<EquipmentLossCalculator.SpanRow> spanRows = new ArrayList<>();
        for (EquipmentSpanRow r : repository.equipmentSpans(tenantId, from, effectiveTo, equipmentId)) {
            spanRows.add(new EquipmentLossCalculator.SpanRow(
                    r.equipmentId(), r.state(), r.reasonCode(), r.start(), r.end()));
        }

        BigDecimal good = BigDecimal.ZERO;
        BigDecimal scrapTotal = BigDecimal.ZERO;
        BigDecimal ideal = BigDecimal.ZERO;
        for (EquipmentOutputRow r : repository.equipmentOutput(tenantId, from, to)) {
            if (equipmentId != null && !equipmentId.equals(r.equipmentId())) {
                continue;
            }
            good = good.add(r.qualifiedQty() == null ? BigDecimal.ZERO : r.qualifiedQty());
            scrapTotal = scrapTotal.add(r.scrapQty() == null ? BigDecimal.ZERO : r.scrapQty());
            ideal = ideal.add(r.idealMinutes() == null ? BigDecimal.ZERO : r.idealMinutes());
        }

        return EquipmentLossCalculator.compute(equipmentCount, from, effectiveTo, spanRows, reasons,
                plan.intervals(), good, scrapTotal, ideal, minStopSeconds, null);
    }

    /** M41 设备可靠性报表（MTBF / MTTR / 维修成本 / 点检异常率），实现在 {@link EquipmentReliabilityService} */
    public EquipmentReliabilityResult equipmentReliability(LocalDate fromDate, LocalDate toDate, Long equipmentId) {
        return reliabilityService.report(fromDate, toDate, equipmentId);
    }

    /** 设备状态区间明细（页面抽屉） */
    public List<EquipmentSpanView> equipmentSpans(Long equipmentId, LocalDate fromDate, LocalDate toDate) {
        long tenantId = currentTenant();
        LocalDate today = LocalDate.now();
        LocalDate end = toDate == null ? today : toDate;
        LocalDate start = fromDate == null ? end.minusDays(6) : fromDate;
        LocalDateTime from = start.atStartOfDay();
        LocalDateTime to = end.plusDays(1).atStartOfDay();
        LocalDateTime effectiveTo = to.isAfter(LocalDateTime.now()) ? LocalDateTime.now() : to;

        List<EquipmentSpanView> views = new ArrayList<>();
        for (EquipmentSpanRow r : repository.equipmentSpans(tenantId, from, effectiveTo, equipmentId)) {
            LocalDateTime s = r.start().isBefore(from) ? from : r.start();
            LocalDateTime e = r.end() == null ? effectiveTo : (r.end().isAfter(effectiveTo) ? effectiveTo : r.end());
            long minutes = Math.max(0, java.time.Duration.between(s, e).toMinutes());
            views.add(new EquipmentSpanView(r.equipmentId(), r.equipmentCode(), r.state(),
                    r.start(), r.end(), minutes));
        }
        return views;
    }

    /** 可做 SPC 分析的检验项 */
    public List<Map<String, Object>> spcItems() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (var row : repository.spcItems(currentTenant())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("itemName", row.itemName());
            m.put("count", row.count());
            items.add(m);
        }
        return items;
    }

    /** 指定检验项的控制图 */
    public SpcChart spcChart(String itemName, int limit) {
        int size = clamp(limit, 30, 200);
        List<SpcPointRow> rows = repository.spcPoints(currentTenant(), itemName, size);

        List<Double> values = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        BigDecimal usl = null;
        BigDecimal lsl = null;
        for (SpcPointRow r : rows) {
            Double v = parse(r.measuredValue());
            if (v == null) {
                continue;
            }
            values.add(v);
            String label = r.docNo() != null ? r.docNo() : "";
            if (r.inspectedAt() != null) {
                label = label + " " + r.inspectedAt().format(DAY);
            }
            labels.add(label.trim());
            if (usl == null && r.upper() != null) {
                usl = r.upper();
            }
            if (lsl == null && r.lower() != null) {
                lsl = r.lower();
            }
        }
        return SpcCalculator.chart(itemName, values, labels, usl, lsl);
    }

    private Double parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 百分比（保留 2 位），分母为 0 时返回 0 */
    private double rate(BigDecimal numerator, BigDecimal denominator) {
        if (denominator == null || denominator.compareTo(BigDecimal.ZERO) <= 0) {
            return 0d;
        }
        return nz(numerator).multiply(BigDecimal.valueOf(100))
                .divide(denominator, 2, RoundingMode.HALF_UP).doubleValue();
    }

    private BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private long currentTenant() {
        Long tenantId = TenantContext.getTenantId();
        // 单租户部署兜底：无登录上下文（定时任务/健康检查）时按 1 号租户读取
        return tenantId == null ? 1L : tenantId;
    }

    private int clamp(int value, int def, int max) {
        if (value <= 0) {
            return def;
        }
        return Math.min(value, max);
    }
}
