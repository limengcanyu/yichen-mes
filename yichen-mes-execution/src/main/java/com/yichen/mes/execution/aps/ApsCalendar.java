package com.yichen.mes.execution.aps;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 排程用的工作日历（纯值对象 + 纯函数，无 Spring 依赖，可直接单测）。
 *
 * <p>只回答一个问题：从某一刻起占用 N 分钟，什么时候结束。跨天、跨周末都在 {@link #advance}
 * 里自然得出，没有额外分支——分支越多越容易在「周五下班前 30 分钟」这种边界上算错。
 */
public final class ApsCalendar {

    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    /** index 0 = 周一 … 6 = 周日 */
    private final boolean[] workDays;
    private final LocalTime dayStart;
    private final int dayMinutes;

    public ApsCalendar(String workDays, String dayStart, int dayMinutes) {
        if (workDays == null || !workDays.matches("[01]{7}")) {
            throw new IllegalArgumentException("work_days 必须是 7 位 0/1：" + workDays);
        }
        this.workDays = new boolean[7];
        for (int i = 0; i < 7; i++) {
            this.workDays[i] = workDays.charAt(i) == '1';
        }
        this.dayStart = LocalTime.parse(dayStart == null ? "08:00" : dayStart, HH_MM);
        this.dayMinutes = dayMinutes <= 0 ? 480 : dayMinutes;
    }

    /** 内置兜底：周一至周五、08:00 起、每天 480 分钟（没配日历时用，部署不依赖种子数据） */
    public static ApsCalendar fallback() {
        return new ApsCalendar("1111100", "08:00", 480);
    }

    public boolean isWorkingDay(LocalDate date) {
        return workDays[date.getDayOfWeek().getValue() - 1];
    }

    public LocalDateTime dayStartOf(LocalDate date) {
        return LocalDateTime.of(date, dayStart);
    }

    public LocalDateTime dayEndOf(LocalDate date) {
        return dayStartOf(date).plusMinutes(dayMinutes);
    }

    /** 把时刻推进到「最近的工作时刻」：非工作日→下一工作日开工，已下班→下一工作日开工 */
    public LocalDateTime nextWorkingMoment(LocalDateTime time) {
        LocalDateTime cur = time;
        for (int guard = 0; guard < 3660; guard++) {
            LocalDate d = cur.toLocalDate();
            if (isWorkingDay(d)) {
                LocalDateTime start = dayStartOf(d);
                LocalDateTime end = dayEndOf(d);
                if (cur.isBefore(start)) {
                    return start;
                }
                if (cur.isBefore(end)) {
                    return cur;
                }
            }
            cur = d.plusDays(1).atStartOfDay();
        }
        throw new IllegalStateException("日历上没有可用工作日，请检查 work_days");
    }

    /** 从 from 起占用 minutes 分钟（按日历推进），返回结束时刻 */
    public LocalDateTime advance(LocalDateTime from, long minutes) {
        LocalDateTime cur = nextWorkingMoment(from);
        if (minutes <= 0) {
            return cur;
        }
        long remain = minutes;
        for (int guard = 0; guard < 3660; guard++) {
            LocalDateTime end = dayEndOf(cur.toLocalDate());
            long capacity = Duration.between(cur, end).toMinutes();
            if (remain <= capacity) {
                return cur.plusMinutes(remain);
            }
            remain -= capacity;
            cur = nextWorkingMoment(end);
        }
        throw new IllegalStateException("工序时长超出可排范围：" + minutes + " 分钟");
    }

    /** 能否在 [start, limit) 内放下 minutes 分钟；limit 为 null 表示不设上界 */
    public boolean fits(LocalDateTime start, LocalDateTime limit, long minutes) {
        LocalDateTime end = advance(start, minutes);
        return limit == null || !end.isAfter(limit);
    }

    /**
     * 把时刻回退到「最近的、还在班上的时刻」：在班中返回自身，已下班返回当日下班，
     * 未到开工或非工作日返回**上一工作日**下班。倒排的一切都从这里出发。
     */
    public LocalDateTime previousWorkingMoment(LocalDateTime time) {
        LocalDateTime cur = time;
        for (int guard = 0; guard < 3660; guard++) {
            LocalDate d = cur.toLocalDate();
            if (isWorkingDay(d)) {
                LocalDateTime start = dayStartOf(d);
                LocalDateTime end = dayEndOf(d);
                if (cur.isAfter(end)) {
                    return end;
                }
                if (!cur.isBefore(start)) {
                    return cur;
                }
            }
            // 退到「前一天的最后一刻」，让下一轮落到上一工作日的下班时刻
            cur = d.atStartOfDay().minusMinutes(1);
        }
        throw new IllegalStateException("日历上没有可用工作日，请检查 work_days");
    }

    /**
     * {@link #advance} 的镜像：从 to 往前占用 minutes 分钟，返回开始时刻。
     *
     * <p>[start, to) 恰好占用 minutes 分钟（按日历），跨天、跨周末自然得出。
     * 当日余量不够就吃掉当日全部余量、把上限挪到上一工作日下班——与 advance 同构，
     * 不额外分支，才不会在「周五上班前 30 分钟」这类边界上算错。
     */
    public LocalDateTime rewind(LocalDateTime to, long minutes) {
        LocalDateTime cur = previousWorkingMoment(to);
        if (minutes <= 0) {
            return cur;
        }
        long remain = minutes;
        for (int guard = 0; guard < 3660; guard++) {
            LocalDateTime start = dayStartOf(cur.toLocalDate());
            long capacity = Duration.between(start, cur).toMinutes();
            if (remain <= capacity) {
                return cur.minusMinutes(remain);
            }
            remain -= capacity;
            cur = previousWorkingMoment(start.minusMinutes(1));
        }
        throw new IllegalStateException("工序时长超出可排范围：" + minutes + " 分钟");
    }

    /**
     * 把区间切成「按天、只算班次内」的工作分钟。负荷图的一格就是这里的一段。
     *
     * <p>只取工作日 {@code [dayStart, dayEnd)} 与区间的交集：跨天工序夜里那段空档不算负荷
     * （它不是越班，只是没在干活），跨周末的周末也不出量。合计 = 该工序按日历算的工作分钟，
     * 也就是排程 {@link #advance} 吃掉的分钟，**不等于墙钟 {@code Duration}**。
     *
     * <p>正因为按班次裁，负荷永远不会超过当天可用分钟——「排满」= 正好 100%，
     * 不存在「125%」这种既想表达超载、又和被裁过的数字自相矛盾的格子。
     */
    public List<DaySlice> splitByDay(LocalDateTime start, LocalDateTime end) {
        List<DaySlice> slices = new ArrayList<>();
        if (start == null || end == null || !end.isAfter(start)) {
            return slices;
        }
        LocalDate last = end.toLocalDate();
        for (LocalDate d = start.toLocalDate(); !d.isAfter(last) && slices.size() < 3660; d = d.plusDays(1)) {
            if (!isWorkingDay(d)) {
                continue;
            }
            long minutes = overlapMinutes(start, end, dayStartOf(d), dayEndOf(d));
            // 正好在上班那一刻结束 / 在下班那一刻才开始，都不给这一行（0 分钟的行只是噪音）
            if (minutes > 0) {
                slices.add(new DaySlice(d, minutes));
            }
        }
        return slices;
    }

    private static long overlapMinutes(LocalDateTime aStart, LocalDateTime aEnd,
                                       LocalDateTime bStart, LocalDateTime bEnd) {
        LocalDateTime from = aStart.isAfter(bStart) ? aStart : bStart;
        LocalDateTime to = aEnd.isBefore(bEnd) ? aEnd : bEnd;
        return to.isAfter(from) ? Duration.between(from, to).toMinutes() : 0;
    }

    /** 一天在班次内的工作分钟 */
    public record DaySlice(LocalDate date, long minutes) {
    }

    public LocalTime dayStart() {
        return dayStart;
    }

    public int dayMinutes() {
        return dayMinutes;
    }
}
