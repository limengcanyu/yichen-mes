package com.yichen.mes.report.service;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.report.dto.EquipmentOeeRow;
import com.yichen.mes.report.dto.EquipmentOeeTrendPoint;
import com.yichen.mes.report.dto.EquipmentOeeTrendResult;
import com.yichen.mes.report.dto.EquipmentOeeTrendSummary;
import com.yichen.mes.report.repository.ReportRepository;
import com.yichen.mes.report.repository.ReportRepository.EquipmentOutputDayRow;
import com.yichen.mes.report.repository.ReportRepository.EquipmentOutputRow;
import com.yichen.mes.report.repository.ReportRepository.EquipmentRefRow;
import com.yichen.mes.report.repository.ReportRepository.EquipmentSpanRow;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 单台设备的 OEE 逐日趋势（M37）。
 *
 * <p>三个不可动摇的约定：
 * <ol>
 *   <li><b>单日点必须等于 OEE 报表同设备同日</b>：逐日直接调 {@link EquipmentOeeCalculator#compute}，
 *       不另写一套比率算法（两个页面两个数字比没有报表更糟）。</li>
 *   <li><b>比率不可加</b>：跨天聚合只对可加量求和再套 {@link EquipmentOeeCalculator#ratios}，
 *       禁止对日 OEE 求平均。</li>
 *   <li><b>无效日返回 null 点</b>：非工作日（日历分钟=0）、未采集、今天进行中三种情况都不参与达标率，
 *       把双休当 0% 算进去会让正常工厂永远不可能达标。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class EquipmentOeeTrendService {

    /** 上限一个季度：超过就该换报表（损失瀑布 / 月度分析），而不是画 365 个点 */
    private static final int MAX_DAYS = 92;
    /** 默认两个自然周，够看出周内节律 */
    private static final int DEFAULT_DAYS = 14;
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    static final String NOTE =
            "目标值为设备当前设置，历史区间同样按当前目标判定；非工作日、未采集日与今天（进行中）不计入达标率；"
                    + "区间比率由可加量重算（不是每日值的平均），与 OEE 报表同区间一致。";

    private final ReportRepository repository;
    private final EquipmentCalendarPlanner calendarPlanner;

    public EquipmentOeeTrendResult trend(LocalDate fromDate, LocalDate toDate, Long equipmentId) {
        if (equipmentId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请先选择设备");
        }
        long tenantId = currentTenant();
        LocalDate today = LocalDate.now();
        LocalDate end = toDate == null ? today : toDate;
        LocalDate start = fromDate == null ? end.minusDays(DEFAULT_DAYS - 1L) : fromDate;
        if (start.isAfter(end)) {
            LocalDate tmp = start;
            start = end;
            end = tmp;
        }
        // 未来日期收口到今天：画未来的点没有意义，而且分母会是 0
        if (end.isAfter(today)) {
            end = today;
        }
        if (start.isAfter(end)) {
            start = end;
        }
        if (ChronoUnit.DAYS.between(start, end) + 1 > MAX_DAYS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "查询区间不能超过 " + MAX_DAYS + " 天");
        }

        LocalDateTime from = start.atStartOfDay();
        LocalDateTime to = end.plusDays(1).atStartOfDay();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime effectiveTo = to.isAfter(now) ? now : to;

        // D10：整段取数（3 条 SQL），绝不为每天单独查一次
        List<EquipmentSpanRow> spans = repository.equipmentSpans(tenantId, from, effectiveTo, equipmentId);
        Map<LocalDate, EquipmentOutputRow> outputsByDay = new HashMap<>();
        for (EquipmentOutputDayRow row : repository.equipmentOutputByDay(tenantId, from, to, equipmentId)) {
            if (row.day() == null) {
                continue;
            }
            outputsByDay.put(row.day(), new EquipmentOutputRow(row.equipmentId(),
                    row.qualifiedQty(), row.scrapQty(), row.idealMinutes()));
        }
        EquipmentCalendarPlanner.CalendarPlan plan = calendarPlanner.plan(tenantId, equipmentId, from, effectiveTo);
        EquipmentRefRow ref = plan.refs().get(equipmentId);
        if (ref == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "设备不存在");
        }
        BigDecimal oeeTarget = ref.oeeTarget();
        BigDecimal availabilityTarget = ref.availabilityTarget();
        List<ShiftInterval> intervals = plan.intervals().getOrDefault(equipmentId, List.of());

        List<EquipmentOeeTrendPoint> points = new ArrayList<>();
        long sumCalendar = 0;
        long sumPlannedProduction = 0;
        long sumRun = 0;
        long sumDown = 0;
        long sumIdle = 0;
        BigDecimal sumIdeal = BigDecimal.ZERO;
        BigDecimal sumGood = BigDecimal.ZERO;
        BigDecimal sumScrap = BigDecimal.ZERO;
        int validDays = 0;
        int targetDays = 0;
        int availabilityTargetDays = 0;

        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            LocalDateTime dayFrom = d.atStartOfDay();
            LocalDateTime dayTo = d.plusDays(1).atStartOfDay();
            LocalDateTime cut = dayTo.isAfter(now) ? now : dayTo;
            boolean inProgress = d.equals(today);

            EquipmentOutputRow out = outputsByDay.get(d);
            EquipmentOeeRow row = EquipmentOeeCalculator.compute(
                    List.of(new EquipmentOeeCalculator.EquipmentInfo(equipmentId, ref.code(), ref.name(),
                            plan.sources().get(equipmentId))),
                    slice(spans, dayFrom, cut),
                    out == null ? List.of()
                            : List.of(new EquipmentOeeCalculator.OutputRow(equipmentId,
                            out.qualifiedQty(), out.scrapQty(), out.idealMinutes())),
                    Map.of(equipmentId, intervals),
                    plan.plannedReasonCodes(),
                    1, dayFrom, cut, NOTE).rows().get(0);

            boolean collected = "COLLECTOR".equals(row.dataSource());
            boolean holiday = row.calendarMinutes() == 0;
            boolean valid = collected && !holiday && !inProgress && row.plannedProductionMinutes() > 0;
            Boolean metTarget = row.oee() == null || oeeTarget == null
                    ? null : percent(row.oee()).compareTo(oeeTarget) >= 0;

            if (valid) {
                validDays++;
                if (Boolean.TRUE.equals(metTarget)) {
                    targetDays++;
                }
                if (availabilityTarget != null && row.availability() != null
                        && percent(row.availability()).compareTo(availabilityTarget) >= 0) {
                    availabilityTargetDays++;
                }
            }

            points.add(new EquipmentOeeTrendPoint(d.toString(), valid, holiday, collected, inProgress,
                    row.calendarMinutes(), row.plannedProductionMinutes(), row.runMinutes(),
                    row.downMinutes(), row.idleMinutes(), row.idealMinutes(),
                    row.goodQty(), row.scrapQty(),
                    row.availability(), row.performance(), row.quality(), row.oee(), metTarget));

            sumCalendar += row.calendarMinutes();
            sumPlannedProduction += row.plannedProductionMinutes();
            sumRun += row.runMinutes();
            sumDown += row.downMinutes();
            sumIdle += row.idleMinutes();
            sumIdeal = sumIdeal.add(nz(row.idealMinutes()));
            sumGood = sumGood.add(nz(row.goodQty()));
            sumScrap = sumScrap.add(nz(row.scrapQty()));
        }

        // 区间汇总：与 /report/equipment-oee 的 summary 走同一个公式（collected 口径也一致）
        EquipmentOeeCalculator.Ratios r = EquipmentOeeCalculator.ratios(
                sumPlannedProduction, sumRun, sumIdeal, sumGood, sumScrap, sumRun + sumDown > 0);
        // 未设目标时达标率必须是 null（不是 0）：0% 会被读成「全都未达标」
        Double achievementRate = oeeTarget == null ? null : rate(targetDays, validDays);
        Double availabilityAchievementRate = availabilityTarget == null ? null : rate(availabilityTargetDays, validDays);
        EquipmentOeeTrendSummary summary = new EquipmentOeeTrendSummary(
                points.size(), validDays, targetDays, achievementRate,
                availabilityTargetDays, availabilityAchievementRate,
                sumCalendar, sumPlannedProduction, sumRun, sumDown, sumIdle,
                sumIdeal, sumGood, sumScrap,
                r.availability(), r.performance(), r.quality(), r.oee());

        return new EquipmentOeeTrendResult(equipmentId, ref.code(), ref.name(),
                plan.sources().get(equipmentId), oeeTarget, availabilityTarget,
                start.toString(), end.toString(), summary, points, NOTE);
    }

    /** 把整段状态区间切成「与某天有交集」的子段；开区间按当天的收口时间截断 */
    private static List<EquipmentOeeCalculator.SpanRow> slice(List<EquipmentSpanRow> spans,
                                                              LocalDateTime dayFrom, LocalDateTime cut) {
        List<EquipmentOeeCalculator.SpanRow> out = new ArrayList<>();
        for (EquipmentSpanRow s : spans) {
            if (s.start() == null) {
                continue;
            }
            LocalDateTime end = s.end() == null || s.end().isAfter(cut) ? cut : s.end();
            LocalDateTime begin = s.start().isBefore(dayFrom) ? dayFrom : s.start();
            if (!end.isAfter(begin)) {
                continue;
            }
            out.add(new EquipmentOeeCalculator.SpanRow(s.equipmentId(), s.state(), s.reasonCode(), begin, end));
        }
        return out;
    }

    /** 0~1 的比率换算成百分比并保留两位（与目标值的 5,2 精度对齐） */
    private static BigDecimal percent(Double ratio) {
        return BigDecimal.valueOf(ratio).multiply(HUNDRED).setScale(2, RoundingMode.HALF_UP);
    }

    private static Double rate(int hit, int total) {
        return total <= 0 ? null
                : BigDecimal.valueOf(hit).multiply(HUNDRED)
                .divide(BigDecimal.valueOf(total), 1, RoundingMode.HALF_UP).doubleValue();
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private long currentTenant() {
        Long tenantId = TenantContext.getTenantId();
        // 单租户部署兜底：无登录上下文时按 1 号租户读取
        return tenantId == null ? 1L : tenantId;
    }
}
