package com.yichen.mes.report.service;

import com.yichen.mes.common.LossCategory;
import com.yichen.mes.report.dto.EquipmentLossResult;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 设备损失瀑布 + 停机原因帕累托（M35 起，M36-B 改成班次口径）。
 *
 * <p>口径（ISO 22400 / TEEP 思路）：
 * <pre>
 * 窗口 = 窗口墙钟 × 设备数
 * 日历 = Σ 各设备班次分钟（与窗口的差就是「非班次时间」，单列不进任何比率）
 * 日历 = 计划停机（主数据 planned=true）+ 停机损失（设备侧/外部/未分类/微停）+ 闲置 + 未采集缺口 + 运行
 * 可用 = 日历 − 计划停机          ← 可用性的分母
 * 净运行 = 运行 × 性能；合格品时间 = 净运行 × 质量
 * </pre>
 *
 * <p>为什么所有桶都先按班次裁剪：不裁的话「下班后设备还在跑」会被算成运行，
 * 分母（日历）却只有班次那么长，A 直接超过 1。班次外的停机也不计入任何一桶——
 * 那段时间本来就不该生产，扣进分母会让可用时间变负数。
 *
 * <p>每一层都用**秒**累加、只在输出时换算成分钟，避免多次取整把瀑布算得对不上。
 */
public final class EquipmentLossCalculator {

    /** 帕累托里的系统行编码（不落主数据） */
    public static final String UNCLASSIFIED = "UNCLASSIFIED";
    public static final String MICRO_STOP = "MICRO_STOP";

    public static final String DEFAULT_NOTE =
            "瀑布按设备采集的真实状态区间计算，并裁剪到班次内：窗口时间扣除「非班次时间」才是日历时间，"
                    + "计划停机（主数据勾了「计划停机」的原因）再从日历里扣除得到可用时间；"
                    + "闲置与未采集缺口单独列出而不是悄悄算成停机；未分类停机不计入设备故障。"
                    + "本页「闲置」只算采集到的 IDLE 时段，没采集到的时间进「未采集缺口」；"
                    + "设备 OEE 页把两者都算闲置，所以那边 idle 更大、down 与本页一致。";

    private EquipmentLossCalculator() {
    }

    /** 状态区间（reasonCode 为空=未分类） */
    public record SpanRow(Long equipmentId, String state, String reasonCode,
                          LocalDateTime start, LocalDateTime end) {
    }

    /** 原因主数据 */
    public record ReasonInfo(String code, String name, String lossCategory, boolean planned) {
    }

    /**
     * @param calendarByEquipment 每台设备的班次区间（报表侧必须为**每台**设备都给一项，缺项等于该设备整段不上班）
     */
    public static EquipmentLossResult compute(int equipmentCount,
                                              LocalDateTime from,
                                              LocalDateTime to,
                                              List<SpanRow> spans,
                                              Map<String, ReasonInfo> reasons,
                                              Map<Long, List<ShiftInterval>> calendarByEquipment,
                                              BigDecimal qualifiedQty,
                                              BigDecimal scrapQty,
                                              BigDecimal idealMinutes,
                                              int minStopSeconds,
                                              String note) {
        long windowSeconds = Math.max(0, Duration.between(from, to).getSeconds());
        long effectiveCount = Math.max(0, equipmentCount);
        long windowTotalSeconds = windowSeconds * effectiveCount;

        Map<Long, List<ShiftInterval>> calendars = calendarByEquipment == null ? Map.of() : calendarByEquipment;
        long calendarSeconds = 0;
        for (List<ShiftInterval> intervals : calendars.values()) {
            if (intervals == null) {
                continue;
            }
            for (ShiftInterval iv : intervals) {
                calendarSeconds += overlapSeconds(iv.start(), iv.end(), from, to);
            }
        }
        calendarSeconds = Math.min(calendarSeconds, Math.max(windowTotalSeconds, 0));

        long planned = 0, downEquip = 0, downExternal = 0, downUnclassified = 0, downMicro = 0;
        long idle = 0, run = 0;
        int unclassifiedCount = 0, microCount = 0;
        boolean overlapDetected = false;
        Map<String, long[]> reasonAgg = new LinkedHashMap<>(); // code -> [seconds, count]
        Map<String, ReasonInfo> reasonMap = reasons == null ? Map.of() : reasons;

        if (spans != null) {
            for (SpanRow span : spans) {
                if (span.start() == null) {
                    continue;
                }
                long covered = overlapSeconds(span.start(), span.end(), from, to);
                if (covered <= 0) {
                    continue;
                }
                // 只算落在该设备班次内的部分（M36-B）：班次外的状态不进任何桶
                List<ShiftInterval> calendar = span.equipmentId() == null
                        ? List.of() : calendars.getOrDefault(span.equipmentId(), List.of());
                long seconds = 0;
                for (ShiftInterval iv : calendar) {
                    seconds += overlapSeconds(span.start(), span.end(), iv.start(), iv.end());
                }
                if (seconds > covered) {
                    seconds = covered;
                }
                if (seconds <= 0) {
                    continue;
                }
                String state = span.state() == null ? "" : span.state();
                switch (state) {
                    case "RUNNING" -> run += seconds;
                    // M38：保养中的时间算计划停机，从可用时间里扣除（与 OEE 计算器同一口径）
                    case "MAINTENANCE" -> planned += seconds;
                    case "DOWN" -> {
                        String code = span.reasonCode() == null || span.reasonCode().isBlank()
                                ? null : span.reasonCode().trim();
                        ReasonInfo info = code == null ? null : reasonMap.get(code);
                        if (info == null) {
                            // 未分类（含「原因已被删除」这种历史脏数据）：不猜成设备故障
                            if (seconds <= Math.max(0, minStopSeconds)) {
                                downMicro += seconds;
                                microCount++;
                            } else {
                                downUnclassified += seconds;
                                unclassifiedCount++;
                            }
                        } else if (info.planned()) {
                            planned += seconds;
                        } else {
                            long[] agg = reasonAgg.computeIfAbsent(code, k -> new long[2]);
                            agg[0] += seconds;
                            agg[1]++;
                            if (LossCategory.EXTERNAL.name().equals(info.lossCategory())) {
                                downExternal += seconds;
                            } else {
                                downEquip += seconds;
                            }
                        }
                    }
                    default -> idle += seconds;
                }
            }
        }

        long downLossSeconds = downEquip + downExternal + downUnclassified + downMicro;
        long downTotalSeconds = planned + downLossSeconds;
        long availableSeconds = calendarSeconds - planned;
        long missingSeconds = calendarSeconds - (planned + downLossSeconds + idle + run);
        if (missingSeconds < 0) {
            // 区间重叠（同一设备两条开区间）会让合计超出日历：按 0 处理并明示，不悄悄吞掉
            overlapDetected = true;
            missingSeconds = 0;
        }
        long offShiftSeconds = Math.max(0, windowTotalSeconds - calendarSeconds);

        BigDecimal good = qualifiedQty == null ? BigDecimal.ZERO : qualifiedQty;
        BigDecimal scrap = scrapQty == null ? BigDecimal.ZERO : scrapQty;
        BigDecimal ideal = idealMinutes == null ? BigDecimal.ZERO : idealMinutes;

        long runMinutes = run / 60;
        Double performanceRaw = run > 0 && ideal.signum() > 0
                ? round4(ideal.doubleValue() / runMinutes) : null;
        Double performance = performanceRaw == null ? null : Math.min(1d, performanceRaw);
        BigDecimal totalQty = good.add(scrap);
        Double quality = totalQty.signum() > 0
                ? round4(good.doubleValue() / totalQty.doubleValue()) : null;

        // 性能/质量缺失时的口径：没有标准工时→不算降速（净运行=运行）；没有产出→合格品时间为 0
        long netRunMinutes = performance == null
                ? runMinutes : Math.round(runMinutes * performance);
        long goodMinutes = quality == null
                ? 0 : Math.round(netRunMinutes * quality);
        long speedLoss = runMinutes - netRunMinutes;
        long qualityLoss = netRunMinutes - goodMinutes;

        // M36-B：可用性分母改成「可用时间 = 日历 − 计划停机」，与 OEE 页统一。
        // 仍保留「一条状态区间都没有 → 可用性为空」：没采集的设备不能显示成 0% 效率（看起来像完全没开工）
        long availabilityDenominator = availableSeconds;
        boolean collected = run + downTotalSeconds > 0;
        Double availability = collected && availabilityDenominator > 0
                ? round4((double) run / availabilityDenominator) : null;
        Double oee = availability != null && performance != null && quality != null
                ? round4(availability * performance * quality) : null;
        Double utilization = windowTotalSeconds > 0
                ? round4((double) run / windowTotalSeconds) : null;

        long windowMinutes = windowTotalSeconds / 60;
        long calendarMinutes = calendarSeconds / 60;
        long offShiftMinutes = offShiftSeconds / 60;
        long plannedMinutes = planned / 60;
        long downTotalMinutes = downTotalSeconds / 60;
        long downLossMinutes = downLossSeconds / 60;
        long equipMinutes = downEquip / 60;
        long externalMinutes = downExternal / 60;
        long unclassifiedMinutes = downUnclassified / 60;
        long microMinutes = downMicro / 60;
        long idleMinutes = idle / 60;
        long missingMinutes = missingSeconds / 60;
        long availableMinutes = availableSeconds / 60;

        var summary = new EquipmentLossResult.Summary(
                windowMinutes, calendarMinutes, offShiftMinutes, plannedMinutes, availableMinutes,
                downTotalMinutes, downLossMinutes,
                equipMinutes, externalMinutes, unclassifiedMinutes, microMinutes,
                idleMinutes, missingMinutes, runMinutes, netRunMinutes, goodMinutes,
                availability, performance, performanceRaw, quality, oee, utilization);

        // 瀑布 17 行：第 1 行必须是总数（窗口），否则「非班次时间」这个扣减项会排在第一行、无从扣起
        List<EquipmentLossResult.Step> waterfall = new ArrayList<>();
        waterfall.add(new EquipmentLossResult.Step("WINDOW", "窗口时间", windowMinutes, 0));
        waterfall.add(new EquipmentLossResult.Step("OFF_SHIFT", "非班次时间", offShiftMinutes, 1));
        waterfall.add(new EquipmentLossResult.Step("CALENDAR", "日历时间", calendarMinutes, 0));
        waterfall.add(new EquipmentLossResult.Step("PLANNED", "计划停机", plannedMinutes, 1));
        waterfall.add(new EquipmentLossResult.Step("AVAILABLE", "可用时间", availableMinutes, 0));
        waterfall.add(new EquipmentLossResult.Step("DOWN", "停机损失", downLossMinutes, 1));
        waterfall.add(new EquipmentLossResult.Step("DOWN_EQUIPMENT", "其中设备侧", equipMinutes, 2));
        waterfall.add(new EquipmentLossResult.Step("DOWN_EXTERNAL", "其中外部因素", externalMinutes, 2));
        waterfall.add(new EquipmentLossResult.Step("DOWN_UNCLASSIFIED", "其中未分类", unclassifiedMinutes, 2));
        waterfall.add(new EquipmentLossResult.Step("DOWN_MICRO", "其中微停", microMinutes, 2));
        waterfall.add(new EquipmentLossResult.Step("IDLE", "闲置", idleMinutes, 1));
        waterfall.add(new EquipmentLossResult.Step("MISSING", "未采集缺口", missingMinutes, 1));
        waterfall.add(new EquipmentLossResult.Step("RUN", "运行时间", runMinutes, 0));
        waterfall.add(new EquipmentLossResult.Step("SPEED", "降速损失", speedLoss, 1));
        waterfall.add(new EquipmentLossResult.Step("NET_RUN", "净运行时间", netRunMinutes, 0));
        waterfall.add(new EquipmentLossResult.Step("QUALITY", "质量损失", qualityLoss, 1));
        waterfall.add(new EquipmentLossResult.Step("GOOD", "合格品时间", goodMinutes, 0));

        // 帕累托：按原因聚合 + 未分类 + 微停；分母 = 全部停机损失，合计 100%
        List<EquipmentLossResult.Pareto> pareto = new ArrayList<>();
        long denom = downLossSeconds;
        List<Map.Entry<String, long[]>> entries = new ArrayList<>(reasonAgg.entrySet());
        entries.sort(Comparator
                .comparingLong((Map.Entry<String, long[]> e) -> e.getValue()[0]).reversed()
                .thenComparing(Map.Entry::getKey));
        long cumulativeSeconds = 0;
        for (Map.Entry<String, long[]> e : entries) {
            ReasonInfo info = reasonMap.get(e.getKey());
            long seconds = e.getValue()[0];
            int count = (int) e.getValue()[1];
            double ratio = denom > 0 ? round4((double) seconds / denom) : 0d;
            // 累计按「累计秒数 / 分母」算，不用 ratio 逐项相加：小尾项累加会停在 99.99% 而不是 100%
            cumulativeSeconds += seconds;
            double cumulative = denom > 0 ? round4((double) cumulativeSeconds / denom) : 0d;
            pareto.add(new EquipmentLossResult.Pareto(
                    e.getKey(),
                    info == null || info.name() == null ? e.getKey() : info.name(),
                    info == null ? null : info.lossCategory(),
                    info == null ? null : LossCategory.labelOf(info.lossCategory()),
                    false, seconds / 60, seconds, count, ratio, cumulative));
        }
        if (downUnclassified > 0) {
            double ratio = denom > 0 ? round4((double) downUnclassified / denom) : 0d;
            cumulativeSeconds += downUnclassified;
            double cumulative = denom > 0 ? round4((double) cumulativeSeconds / denom) : 0d;
            pareto.add(new EquipmentLossResult.Pareto(UNCLASSIFIED, "未分类停机", null, "未分类",
                    false, unclassifiedMinutes, downUnclassified, unclassifiedCount, ratio, cumulative));
        }
        if (downMicro > 0) {
            double ratio = denom > 0 ? round4((double) downMicro / denom) : 0d;
            cumulativeSeconds += downMicro;
            double cumulative = denom > 0 ? round4((double) cumulativeSeconds / denom) : 0d;
            pareto.add(new EquipmentLossResult.Pareto(MICRO_STOP,
                    "微停（≤" + Math.max(0, minStopSeconds) + " 秒）", null, "微停",
                    false, microMinutes, downMicro, microCount, ratio, cumulative));
        }

        List<EquipmentLossResult.CategoryTotal> byCategory = new ArrayList<>();
        Map<String, Long> categorySeconds = new LinkedHashMap<>();
        for (Map.Entry<String, long[]> e : entries) {
            ReasonInfo info = reasonMap.get(e.getKey());
            String category = info == null || info.lossCategory() == null
                    ? LossCategory.EXTERNAL.name() : info.lossCategory();
            categorySeconds.merge(category, e.getValue()[0], Long::sum);
        }
        for (LossCategory c : LossCategory.values()) {
            Long seconds = categorySeconds.get(c.name());
            if (seconds != null && seconds > 0) {
                byCategory.add(new EquipmentLossResult.CategoryTotal(c.name(), c.label(), seconds / 60));
            }
        }
        if (downUnclassified > 0) {
            byCategory.add(new EquipmentLossResult.CategoryTotal(UNCLASSIFIED, "未分类", unclassifiedMinutes));
        }
        if (downMicro > 0) {
            byCategory.add(new EquipmentLossResult.CategoryTotal(MICRO_STOP, "微停", microMinutes));
        }

        double unclassifiedRatio = denom > 0 ? round4((double) downUnclassified / denom) : 0d;
        var unclassified = new EquipmentLossResult.Unclassified(
                unclassifiedMinutes, unclassifiedCount, unclassifiedRatio);

        StringBuilder noteText = new StringBuilder(note == null || note.isBlank() ? DEFAULT_NOTE : note);
        if (overlapDetected) {
            noteText.append(" 检测到同一设备存在重叠状态区间，未采集缺口按 0 处理，请核对采集写入。");
        }
        return new EquipmentLossResult(from.toLocalDate().toString(), to.toLocalDate().toString(),
                summary, waterfall, pareto, byCategory, unclassified, (int) effectiveCount,
                collectedCount(spans), noteText.toString());
    }

    /** 区间与窗口的交集秒数；开区间按 to 收口 */
    static long overlapSeconds(LocalDateTime start, LocalDateTime end, LocalDateTime from, LocalDateTime to) {
        if (start == null) {
            return 0;
        }
        LocalDateTime s = start.isBefore(from) ? from : start;
        LocalDateTime e = end == null ? to : (end.isAfter(to) ? to : end);
        if (!e.isAfter(s)) {
            return 0;
        }
        return Duration.between(s, e).getSeconds();
    }

    private static int collectedCount(List<SpanRow> spans) {
        if (spans == null || spans.isEmpty()) {
            return 0;
        }
        return (int) spans.stream()
                .map(SpanRow::equipmentId)
                .filter(Objects::nonNull)
                .distinct()
                .count();
    }

    private static double round4(double v) {
        return BigDecimal.valueOf(v).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }
}
