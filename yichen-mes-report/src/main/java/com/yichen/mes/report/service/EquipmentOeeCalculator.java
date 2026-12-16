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

/**
 * 设备口径 OEE 纯计算（ISO 22400 / API 881 口径）：
 * 可用性 = 运行 /（运行 + 停机），性能 = 理想产出时间 / 运行，质量 = 合格 /（合格 + 报废）。
 *
 * 与工单口径（{@link OeeCalculator}）的区别：时间来源是设备采集的状态区间，不是工单时间窗。
 * 无框架依赖，便于单测。
 */
public final class EquipmentOeeCalculator {

    public static final String DEFAULT_NOTE =
            "可用性取设备采集的真实运行/停机时间；"
                    + "计划时间按 ISO 22400 取「运行 + 停机」，闲置不计入可用性，"
                    + "因此请同时看「时间利用率」判断设备是否长期空转；未接采集的设备可用性为空而不是 100%。";

    private EquipmentOeeCalculator() {
    }

    /** 设备基础信息 */
    public record EquipmentInfo(Long id, String code, String name) {
    }

    /** 状态区间行（end 为空表示仍在进行） */
    public record SpanRow(Long equipmentId, String state, LocalDateTime start, LocalDateTime end) {
    }

    /** 窗口内该设备的产出，idealMinutes 已按标准工时的逐行乘积汇总 */
    public record OutputRow(Long equipmentId, BigDecimal qualifiedQty, BigDecimal scrapQty,
                            BigDecimal idealMinutes) {
    }

    public static EquipmentOeeResult compute(List<EquipmentInfo> equipments,
                                            List<SpanRow> spans,
                                            List<OutputRow> outputs,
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
        Map<Long, long[]> minutes = new LinkedHashMap<>();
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
                long[] bucket = minutes.computeIfAbsent(s.equipmentId(), k -> new long[3]);
                switch (String.valueOf(s.state())) {
                    case "RUNNING" -> bucket[0] += covered;
                    case "DOWN" -> bucket[1] += covered;
                    default -> bucket[2] += covered;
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

        // 设备全集 = 有区间的 + 有产出的（没数据的设备不出行，避免整屏 0）
        List<Long> ids = new ArrayList<>();
        for (Long id : minutes.keySet()) {
            ids.add(id);
        }
        for (Long id : outputMap.keySet()) {
            if (!ids.contains(id)) {
                ids.add(id);
            }
        }
        ids.sort(Long::compareTo);

        List<EquipmentOeeRow> rows = new ArrayList<>();
        long sumRun = 0, sumDown = 0, sumIdle = 0, sumDownCount = 0;
        BigDecimal sumGood = BigDecimal.ZERO, sumScrap = BigDecimal.ZERO, sumIdeal = BigDecimal.ZERO;
        for (Long id : ids) {
            EquipmentInfo info = equipmentMap.getOrDefault(id, new EquipmentInfo(id, String.valueOf(id), null));
            long[] bucket = minutes.getOrDefault(id, new long[3]);
            long run = bucket[0];
            long down = bucket[1];
            long idle = bucket[2];
            // 无任何区间覆盖的时长按闲置计入：宁可显性变差，也不把「没采集」当满负荷
            long uncovered = Math.max(0, windowMinutes - (run + down + idle));
            idle += uncovered;

            OutputRow output = outputMap.get(id);
            BigDecimal good = output == null || output.qualifiedQty() == null
                    ? BigDecimal.ZERO : output.qualifiedQty();
            BigDecimal scrap = output == null || output.scrapQty() == null
                    ? BigDecimal.ZERO : output.scrapQty();
            BigDecimal ideal = output == null || output.idealMinutes() == null
                    ? BigDecimal.ZERO : output.idealMinutes();

            long planned = run + down;
            Double availability = planned > 0 ? round4((double) run / planned) : null;
            Double performanceRaw = run > 0 && ideal.signum() > 0
                    ? round4(ideal.doubleValue() / run) : null;
            Double performance = performanceRaw == null ? null : Math.min(1d, performanceRaw);
            BigDecimal totalQty = good.add(scrap);
            Double quality = totalQty.signum() > 0
                    ? round4(good.doubleValue() / totalQty.doubleValue()) : null;
            Double oee = availability != null && performance != null && quality != null
                    ? round4(availability * performance * quality) : null;

            Double utilization = windowMinutes > 0 ? round4((double) run / windowMinutes) : null;
            String dataSource = hasSpan.containsKey(id) ? "COLLECTOR" : "REPORT_ONLY";
            rows.add(new EquipmentOeeRow(id, info.code(), info.name(), run, down, idle, planned,
                    availability, performance, performanceRaw, quality, oee, utilization,
                    downCount.getOrDefault(id, 0), good, scrap, dataSource));

            sumRun += run;
            sumDown += down;
            sumIdle += idle;
            sumDownCount += downCount.getOrDefault(id, 0);
            sumGood = sumGood.add(good);
            sumScrap = sumScrap.add(scrap);
            sumIdeal = sumIdeal.add(ideal);
        }

        EquipmentOeeRow summary = summarize(rows, sumRun, sumDown, sumIdle, sumDownCount,
                sumGood, sumScrap, sumIdeal, windowMinutes);
        return new EquipmentOeeResult(from.toLocalDate().toString(), to.toLocalDate().toString(),
                summary, rows, note == null ? DEFAULT_NOTE : note);
    }

    private static EquipmentOeeRow summarize(List<EquipmentOeeRow> rows, long run, long down, long idle,
                                             long downCount, BigDecimal good, BigDecimal scrap,
                                             BigDecimal ideal, long windowMinutes) {
        long planned = run + down;
        Double availability = planned > 0 ? round4((double) run / planned) : null;
        Double performanceRaw = run > 0 && ideal.signum() > 0
                ? round4(ideal.doubleValue() / run) : null;
        Double performance = performanceRaw == null ? null : Math.min(1d, performanceRaw);
        BigDecimal total = good.add(scrap);
        Double quality = total.signum() > 0 ? round4(good.doubleValue() / total.doubleValue()) : null;
        Double oee = availability != null && performance != null && quality != null
                ? round4(availability * performance * quality) : null;
        String source = rows.stream().anyMatch(r -> "COLLECTOR".equals(r.dataSource()))
                ? "COLLECTOR" : "REPORT_ONLY";
        // 汇总的时间利用率按「合计运行 / 窗口」算，不是各行平均（多设备并行时会超过 100%，属正常）
        Double utilization = windowMinutes > 0 ? round4((double) run / windowMinutes) : null;
        return new EquipmentOeeRow(null, "TOTAL", "全部设备", run, down, idle, planned,
                availability, performance, performanceRaw, quality, oee, utilization,
                (int) downCount, good, scrap, source);
    }

    /** 区间与窗口的交集分钟数；开区间按 to 收口（调用方传入的 to 已是 min(now, 窗口终点)） */
    static long overlapMinutes(LocalDateTime start, LocalDateTime end, LocalDateTime from, LocalDateTime to) {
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
