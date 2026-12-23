package com.yichen.mes.report.service;

import com.yichen.mes.report.dto.EquipmentOeeRow;
import com.yichen.mes.report.dto.EquipmentOeeResult;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 设备口径 OEE 纯计算（ISO 22400，M36-B 起分母是**班次可用时间**而不是窗口墙钟）：
 * <pre>
 * 日历时间   = |[from, to) ∩ 该设备班次区间|
 * 非班次时间 = 窗口 − 日历（单列，不进任何分母）
 * 计划生产   = 日历 − 计划停机（planned=true 的 DOWN）
 * 可用性 A   = 运行 / 计划生产
 * 性能   P   = min(1, 理想产出时间 / 运行)
 * 质量   Q   = 合格 /（合格 + 报废）
 * 装载率 = 计划生产 / 窗口           （班次内有多少墙钟是计划要生产）
 * TEEP   = OEE × 装载率
 * 时间利用率 = 运行 / 窗口            （绝对空转；汇总时分母是设备小时）
 * </pre>
 *
 * <p>为什么不再用「运行 + 停机」当计划时间：那是「设备有状态记录的时间」，一台 24 小时开着的设备
 * 分母恒等于窗口，等于「永不空闲」。班次口径才回答「计划要生产的时间里真正产出了多少」。
 *
 * <p>无框架依赖，便于单测。
 */
public final class EquipmentOeeCalculator {

    public static final String DEFAULT_NOTE =
            "分母已从窗口时间改为班次可用时间：可用性 = 运行 /（日历时间 − 计划停机），"
                    + "非班次时间单列且不进任何比率；装载率 = 计划生产 / 窗口，TEEP = OEE × 装载率。"
                    + "闲置含未采集时段（页面「闲置」= 采集到的闲置 + 未采集缺口），"
                    + "未接采集的设备可用性为空而不是 100%；班次外运行单列提示，不计入可用性。";

    private EquipmentOeeCalculator() {
    }

    /** 设备基础信息；calendarSource ∈ EQUIPMENT / DEFAULT / FALLBACK */
    public record EquipmentInfo(Long id, String code, String name, String calendarSource) {
        public EquipmentInfo(Long id, String code, String name) {
            this(id, code, name, null);
        }
    }

    /** 状态区间行（end 为空表示仍在进行；reasonCode 用于区分计划停机与损失停机） */
    public record SpanRow(Long equipmentId, String state, String reasonCode,
                          LocalDateTime start, LocalDateTime end) {
        /** 兼容 M9-B 的 4 参构造：没有原因码时一律算损失停机 */
        public SpanRow(Long equipmentId, String state, LocalDateTime start, LocalDateTime end) {
            this(equipmentId, state, null, start, end);
        }
    }

    /** 窗口内该设备的产出，idealMinutes 已按标准工时的逐行乘积汇总 */
    public record OutputRow(Long equipmentId, BigDecimal qualifiedQty, BigDecimal scrapQty,
                            BigDecimal idealMinutes) {
    }

    /**
     * @param calendarByEquipment 每台设备的班次区间；缺省（null）等于「这段窗口全不上班」
     * @param plannedReasonCodes  主数据里勾了「计划停机」的原因码
     * @param equipmentCount      主数据里的设备台数（汇总分母用设备小时，不是「有数据设备数」）
     */
    public static EquipmentOeeResult compute(List<EquipmentInfo> equipments,
                                             List<SpanRow> spans,
                                             List<OutputRow> outputs,
                                             Map<Long, List<ShiftInterval>> calendarByEquipment,
                                             Set<String> plannedReasonCodes,
                                             int equipmentCount,
                                             LocalDateTime from,
                                             LocalDateTime to,
                                             String note) {
        long windowMinutes = Math.max(0, Duration.between(from, to).toMinutes());
        Map<Long, EquipmentInfo> equipmentMap = new LinkedHashMap<>();
        if (equipments != null) {
            for (EquipmentInfo e : equipments) {
                equipmentMap.put(e.id(), e);
            }
        }
        Map<Long, List<ShiftInterval>> calendars = calendarByEquipment == null ? Map.of() : calendarByEquipment;
        Set<String> plannedCodes = plannedReasonCodes == null ? Set.of() : plannedReasonCodes;

        // ---- 先按设备把状态区间拆成「班次内」与「班次外」两桶
        Map<Long, long[]> bucket = new LinkedHashMap<>();   // [run, plannedStop, downLoss, idle, offShiftRun]
        Map<Long, Integer> downCount = new LinkedHashMap<>();
        Map<Long, Boolean> hasSpan = new LinkedHashMap<>();
        if (spans != null) {
            for (SpanRow s : spans) {
                if (s.equipmentId() == null || s.start() == null) {
                    continue;
                }
                long covered = overlapMinutes(s.start(), s.end(), from, to);
                if (covered <= 0) {
                    continue;
                }
                List<ShiftInterval> calendar = calendars.getOrDefault(s.equipmentId(), List.of());
                long inside = 0;
                for (ShiftInterval iv : calendar) {
                    inside += overlapMinutes(s.start(), s.end(), iv.start(), iv.end());
                }
                if (inside > covered) {
                    // 段区间重叠（同一设备两条开区间）会把「班次内」算超，按全部覆盖收口
                    inside = covered;
                }
                long outside = covered - inside;
                long[] b = bucket.computeIfAbsent(s.equipmentId(), k -> new long[5]);
                switch (String.valueOf(s.state())) {
                    case "RUNNING" -> {
                        b[0] += inside;
                        b[4] += outside;
                    }
                    case "DOWN" -> {
                        if (isPlanned(s.reasonCode(), plannedCodes)) {
                            b[1] += inside;
                        } else {
                            b[2] += inside;
                        }
                    }
                    // M38：MAINTENANCE 是「保养中」，天然就是计划停机（不靠 reason 编码判定：
                    // 状态本身已经说明是保养，比让 PM 原因码去承担这个语义更稳）
                    case "MAINTENANCE" -> b[1] += inside;
                    default -> b[3] += inside;
                }
                hasSpan.put(s.equipmentId(), true);
                if ("DOWN".equals(s.state())) {
                    downCount.merge(s.equipmentId(), 1, Integer::sum);
                }
            }
        }
        Map<Long, OutputRow> outputMap = new LinkedHashMap<>();
        if (outputs != null) {
            for (OutputRow o : outputs) {
                outputMap.put(o.equipmentId(), o);
            }
        }

        // 设备全集 = 传进来的设备 ∪ 有区间的 ∪ 有产出的。
        // 传进来的设备必须出行：趋势（M37）要「没数据的那天也出一个空点」，
        // 否则「这一周有几天没生产」在曲线上直接消失。报表调用方只传有数据的设备，所以对它们无影响。
        List<Long> ids = new ArrayList<>(bucket.keySet());
        for (Long id : equipmentMap.keySet()) {
            if (!ids.contains(id)) {
                ids.add(id);
            }
        }
        for (Long id : outputMap.keySet()) {
            if (!ids.contains(id)) {
                ids.add(id);
            }
        }
        ids.sort(Long::compareTo);

        List<EquipmentOeeRow> rows = new ArrayList<>();
        long sumRun = 0, sumDown = 0, sumPlannedStop = 0, sumIdle = 0, sumMissing = 0;
        long sumCalendar = 0, sumOffShift = 0, sumOffShiftRun = 0, sumDownCount = 0;
        BigDecimal sumGood = BigDecimal.ZERO, sumScrap = BigDecimal.ZERO, sumIdeal = BigDecimal.ZERO;
        for (Long id : ids) {
            EquipmentInfo info = equipmentMap.getOrDefault(id, new EquipmentInfo(id, String.valueOf(id), null, null));
            long[] b = bucket.getOrDefault(id, new long[5]);
            long run = b[0];
            long plannedStop = b[1];
            long downLoss = b[2];
            long collectedIdle = b[3];
            long offShiftRun = b[4];

            long calendarMinutes = 0;
            for (ShiftInterval iv : calendars.getOrDefault(id, List.of())) {
                calendarMinutes += overlapMinutes(iv.start(), iv.end(), from, to);
            }
            long offShiftMinutes = Math.max(0, windowMinutes - calendarMinutes);
            long down = plannedStop + downLoss;
            // 未采集缺口：班次内既没状态也没采到的时段。OEE 页沿用 M9-B 语义「并入闲置展示」，
            // 所以 idleMinutes = 采集闲置 + 缺口，missingMinutes 单列（与损失瀑布页的 idle 差这一块）
            long missing = Math.max(0, calendarMinutes - (run + down + collectedIdle));
            long idle = collectedIdle + missing;

            OutputRow output = outputMap.get(id);
            BigDecimal good = output == null || output.qualifiedQty() == null
                    ? BigDecimal.ZERO : output.qualifiedQty();
            BigDecimal scrap = output == null || output.scrapQty() == null
                    ? BigDecimal.ZERO : output.scrapQty();
            BigDecimal ideal = output == null || output.idealMinutes() == null
                    ? BigDecimal.ZERO : output.idealMinutes();

            long plannedProduction = calendarMinutes - plannedStop;
            // 只有报工没有状态区间（REPORT_ONLY）时不给可用性：没采集不能显示成 0%，那看起来像完全没开工
            boolean collected = hasSpan.containsKey(id);
            Ratios r = ratios(plannedProduction, run, ideal, good, scrap, collected);
            Double availability = r.availability();
            Double performance = r.performance();
            Double performanceRaw = r.performanceRaw();
            Double quality = r.quality();
            Double oee = r.oee();
            Double loading = windowMinutes > 0 ? round4((double) plannedProduction / windowMinutes) : null;
            Double teep = oee != null && loading != null ? round4(oee * loading) : null;
            Double utilization = windowMinutes > 0 ? round4((double) run / windowMinutes) : null;

            String dataSource = hasSpan.containsKey(id) ? "COLLECTOR" : "REPORT_ONLY";
            rows.add(new EquipmentOeeRow(id, info.code(), info.name(),
                    run, down, plannedStop, downLoss, idle, missing, plannedProduction,
                    calendarMinutes, offShiftMinutes, offShiftRun,
                    availability, performance, performanceRaw, quality, oee, loading, teep, utilization,
                    downCount.getOrDefault(id, 0), good, scrap, ideal, dataSource, info.calendarSource()));

            sumRun += run;
            sumDown += down;
            sumPlannedStop += plannedStop;
            sumIdle += idle;
            sumMissing += missing;
            sumCalendar += calendarMinutes;
            sumOffShift += offShiftMinutes;
            sumOffShiftRun += offShiftRun;
            sumDownCount += downCount.getOrDefault(id, 0);
            sumGood = sumGood.add(good);
            sumScrap = sumScrap.add(scrap);
            sumIdeal = sumIdeal.add(ideal);
        }

        // 汇总分母用「设备小时」：10 台各开 480 分钟的装载率是 4800/14400，不是 480/1440
        long counted = Math.max(equipmentCount, rows.size());
        long equipmentHours = windowMinutes * Math.max(1, counted);
        EquipmentOeeRow summary = summarize(sumRun, sumDown, sumPlannedStop, sumIdle, sumMissing,
                sumCalendar, sumOffShift, sumOffShiftRun, sumDownCount,
                sumGood, sumScrap, sumIdeal, equipmentHours);
        return new EquipmentOeeResult(from.toLocalDate().toString(), to.toLocalDate().toString(),
                summary, rows, note == null ? DEFAULT_NOTE : note);
    }

    private static EquipmentOeeRow summarize(long run, long down, long plannedStop, long idle, long missing,
                                             long calendar, long offShift, long offShiftRun, long downCount,
                                             BigDecimal good, BigDecimal scrap, BigDecimal ideal,
                                             long equipmentHours) {
        long plannedProduction = calendar - plannedStop;
        // 汇总的「有没有采集」按「有运行或有停机」判定：汇总行没有 hasSpan
        Ratios r = ratios(plannedProduction, run, ideal, good, scrap, run + down > 0);
        Double availability = r.availability();
        Double performance = r.performance();
        Double performanceRaw = r.performanceRaw();
        Double quality = r.quality();
        Double oee = r.oee();
        Double loading = equipmentHours > 0 ? round4((double) plannedProduction / equipmentHours) : null;
        Double teep = oee != null && loading != null ? round4(oee * loading) : null;
        Double utilization = equipmentHours > 0 ? round4((double) run / equipmentHours) : null;
        return new EquipmentOeeRow(null, "TOTAL", "全部设备",
                run, down, plannedStop, down - plannedStop, idle, missing, plannedProduction,
                calendar, offShift, offShiftRun,
                availability, performance, performanceRaw, quality, oee, loading, teep, utilization,
                (int) downCount, good, scrap, ideal, "TOTAL", null);
    }

    /** 三率与 OEE 的唯一公式实现（单台 / 汇总 / 趋势三处共用）。 */
    public record Ratios(Double availability, Double performance, Double performanceRaw,
                         Double quality, Double oee) {
    }

    /**
     * ISO 22400：A = 运行 / 计划生产，P = min(1, 理想工时 / 运行)，Q = 合格 /(合格+报废)，OEE = A×P×Q。
     *
     * <p>{@code collected=false} 时不给可用性（没采集不能显示成 0%）；分母为 0 时对应比率为 null。
     */
    public static Ratios ratios(long plannedProduction, long run, BigDecimal ideal,
                                BigDecimal good, BigDecimal scrap, boolean collected) {
        BigDecimal safeIdeal = ideal == null ? BigDecimal.ZERO : ideal;
        BigDecimal safeGood = good == null ? BigDecimal.ZERO : good;
        BigDecimal safeScrap = scrap == null ? BigDecimal.ZERO : scrap;
        Double availability = collected && plannedProduction > 0
                ? round4((double) run / plannedProduction) : null;
        Double performanceRaw = run > 0 && safeIdeal.signum() > 0
                ? round4(safeIdeal.doubleValue() / run) : null;
        Double performance = performanceRaw == null ? null : Math.min(1d, performanceRaw);
        BigDecimal total = safeGood.add(safeScrap);
        Double quality = total.signum() > 0
                ? round4(safeGood.doubleValue() / total.doubleValue()) : null;
        Double oee = availability != null && performance != null && quality != null
                ? round4(availability * performance * quality) : null;
        return new Ratios(availability, performance, performanceRaw, quality, oee);
    }

    private static boolean isPlanned(String reasonCode, Set<String> plannedCodes) {
        return reasonCode != null && !reasonCode.isBlank() && plannedCodes.contains(reasonCode.trim());
    }

    /** 区间与窗口的交集分钟数；开区间按 to 收口（调用方传入的 to 已是 min(now, 窗口终点)） */
    static long overlapMinutes(LocalDateTime start, LocalDateTime end, LocalDateTime from, LocalDateTime to) {
        if (start == null || from == null || to == null) {
            return 0;
        }
        LocalDateTime s = start.isBefore(from) ? from : start;
        LocalDateTime e = end == null ? to : (end.isAfter(to) ? to : end);
        if (!e.isAfter(s)) {
            return 0;
        }
        return Duration.between(s, e).toMinutes();
    }

    private static double round4(double v) {
        return BigDecimal.valueOf(v).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }
}
