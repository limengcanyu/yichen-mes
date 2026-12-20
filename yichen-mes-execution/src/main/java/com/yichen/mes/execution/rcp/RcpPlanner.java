package com.yichen.mes.execution.rcp;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 粗能力（RCCP）的工序放置内核：把「一道工序要多少工作分钟」摊到具体工作日上。
 *
 * <p>纯静态、不依赖 Spring，两种方向共用同一个「逐日装」循环：
 * <ul>
 *   <li>{@link #placeBackward}：A 源（MRP 净需求）与 B1（未开工工单）——从交期往回，
 *       <b>后道工序先占交期附近的日子</b>，前道依次往前退；</li>
 *   <li>{@link #placeForward}：B2（已下达工单）——从今天往后，<b>前道工序先干</b>。</li>
 * </ul>
 *
 * <p>三条不可动摇的口径：
 * <ol>
 *   <li><b>四舍五入只在这里发生一次</b>：分钟由调用方按 {@code max(1, ceil(qty × 单件工时))} 算好传进来，
 *       与排程 {@code ApsScheduleServiceImpl.minutes()} 完全同式，本类不再做任何取整；</li>
 *   <li><b>放置假设独占资源</b>（无限产能视角）：若这里还去扣别人的占用，那就已经是排程，
 *       且必然与 APS 结果不一致；冲突留给「负荷叠加后与产能比较」这一步暴露；</li>
 *   <li><b>不许死循环</b>：某资源组长期没有可用分钟（日历全 0 / 没有工位）时，连续找
 *       {@link #MAX_SEARCH_DAYS} 天仍装不下就放弃该工序，把剩余分钟交回调用方计入「无法定位资源」，
 *       而不是让一次 HTTP 请求转圈。</li>
 * </ol>
 */
public final class RcpPlanner {

    /** 单道工序最多向前/向后找多少天：超过即视为主数据异常（一年的工作日都装不下） */
    static final int MAX_SEARCH_DAYS = 365;

    private RcpPlanner() {
    }

    /**
     * 一道待放置的工序。
     *
     * @param stationType 资源组（= 工序的 {@code station_type}）
     * @param seq         工序序号，决定先后（调用方保证非空）
     * @param minutes     该工序的工作分钟（已按数量折算、至少 1）
     */
    public record Step(String stationType, Integer seq, long minutes) {
    }

    /** 一个落格片段：某资源组某天承担多少工作分钟 */
    public record Slice(String stationType, LocalDate date, long minutes) {
    }

    /** 装不下而被放弃的工序（服务侧转成 {@code unassigned}，不能静默丢） */
    public record Abandoned(String stationType, Integer seq, long minutes) {
    }

    /**
     * @param slices    落格片段（按放置顺序，同一工序的片段日期连续）
     * @param earliest  最早落格日期（无片段时 null）
     * @param latest    最晚落格日期（无片段时 null）
     * @param abandoned 装不下的工序
     */
    public record PlaceResult(List<Slice> slices, LocalDate earliest, LocalDate latest,
                              List<Abandoned> abandoned) {

        public boolean isEmpty() {
            return slices.isEmpty();
        }
    }

    /** 某资源组某天的可用工作分钟；0（或负数）= 当天不可用（非工作日 / 无工位） */
    public interface Capacity {
        long minutes(String stationType, LocalDate date);
    }

    /**
     * 倒推：从 {@code due}（含当天）往回装，工序按 {@code seq} <b>降序</b>处理。
     *
     * <p>{@code due} 本身可以是非工作日：第一个片段会自然落到它之前的工作日。
     */
    public static PlaceResult placeBackward(List<Step> steps, LocalDate due, Capacity capacity) {
        List<Step> ordered = new ArrayList<>(steps);
        // seq 降序；seq 为空的排在最后（反转 nullsFirst 即得 nullsLast）
        ordered.sort(Comparator.comparing(Step::seq, Comparator.nullsFirst(Comparator.naturalOrder()))
                .reversed());
        return fill(ordered, due, -1, capacity);
    }

    /**
     * 正排：从 {@code start}（含当天）往后装，工序按 {@code seq} <b>升序</b>处理。
     *
     * <p>已下达工单用它：真实起点是今天，不是交期。
     */
    public static PlaceResult placeForward(List<Step> steps, LocalDate start, Capacity capacity) {
        List<Step> ordered = new ArrayList<>(steps);
        ordered.sort(Comparator.comparing(Step::seq, Comparator.nullsLast(Comparator.naturalOrder())));
        return fill(ordered, start, 1, capacity);
    }

    /**
     * @param direction -1 = 逆日期方向（倒推），+1 = 顺日期方向（正排）
     */
    private static PlaceResult fill(List<Step> ordered, LocalDate cursor, int direction, Capacity capacity) {
        List<Slice> slices = new ArrayList<>();
        List<Abandoned> abandoned = new ArrayList<>();
        LocalDate earliest = null;
        LocalDate latest = null;
        LocalDate day = cursor;
        // 本单在本资源组这一天已经占了多少：同一天多道工序叠上去时必须扣减，
        // 否则单张单自己就能把一天塞到 200%，而超载本来只该是「多个需求叠起来」的结论
        java.util.Map<String, Long> used = new java.util.HashMap<>();

        for (Step step : ordered) {
            long remaining = step.minutes();
            if (step.stationType() == null || step.stationType().isBlank()) {
                // 没有资源组就没有日期可言，交给服务侧按 NO_STATION_TYPE 处理
                abandoned.add(new Abandoned(step.stationType(), step.seq(), remaining));
                continue;
            }
            if (remaining <= 0) {
                continue;
            }
            LocalDate date = day;
            int searched = 0;
            while (remaining > 0) {
                if (searched++ > MAX_SEARCH_DAYS) {
                    abandoned.add(new Abandoned(step.stationType(), step.seq(), remaining));
                    remaining = 0;
                    break;
                }
                String key = step.stationType() + "@" + date;
                long cap = capacity.minutes(step.stationType(), date) - used.getOrDefault(key, 0L);
                if (cap <= 0) {
                    date = date.plusDays(direction);
                    continue;
                }
                long take = Math.min(remaining, cap);
                slices.add(new Slice(step.stationType(), date, take));
                used.merge(key, take, Long::sum);
                remaining -= take;
                earliest = earliest == null || date.isBefore(earliest) ? date : earliest;
                latest = latest == null || date.isAfter(latest) ? date : latest;
                if (remaining > 0) {
                    date = date.plusDays(direction);
                }
            }
            // 前道工序不得晚于（倒推）/ 早于（正排）后道工序开工那一格
            day = date;
        }
        return new PlaceResult(slices, earliest, latest, abandoned);
    }
}
