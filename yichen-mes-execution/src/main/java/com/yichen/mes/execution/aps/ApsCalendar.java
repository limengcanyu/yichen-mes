package com.yichen.mes.execution.aps;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 排程用的工作日历（纯值对象 + 纯函数，无 Spring 依赖，可直接单测）。
 *
 * <p>回答两个问题：① 一天里有哪些「可干活的时间段」（多班次、午休空档、跨夜班都算在内）；
 * ② 从某一刻起占用 N 分钟，什么时候结束。
 *
 * <p>M36-A 起支持多班次与日期例外。三参构造 {@code (workDays, dayStart, dayMinutes)}
 * 仍然保留，等价于「只有一个班次」，因此所有既有调用点与测试零改动——两条路径在
 * {@link #intervalsOf(LocalDate)} 里收敛成同一份区间列表，不是两套算法。
 *
 * <p>跨夜班（如 22:00 起 480 分）的后半段落归属**班次起始日**：{@link #splitByDay} 的
 * {@link DaySlice#date()} 取区间开始那天，于是「Σ slices == advance 吃掉的分钟」这条
 * 恒等式与单班时代逐位一致（与 SAP 工作日期同口径）。
 */
public final class ApsCalendar {

    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    /** 一天最多允许多少个班次（正常 1–3 班，8 是防御） */
    private static final int MAX_SHIFTS = 8;

    /** 推进/回退的时间扫描上限（天） */
    private static final int MAX_SCAN_DAYS = 3660;

    /** index 0 = 周一 … 6 = 周日 */
    private final boolean[] workDays;
    private final List<ShiftDef> shifts;
    private final Map<LocalDate, Exc> exceptions;
    /** 某日（作为班次起始日）的区间缓存；跨夜班会被前后两天各查一次，缓存避免重复构造 */
    private final Map<LocalDate, List<Interval>> cache = new ConcurrentHashMap<>();

    /** 班次定义：开始时刻 + 时长（可越过 24:00 = 跨夜） */
    public record ShiftDef(String code, String name, LocalTime start, int minutes) {
    }

    /** 日期例外：OFF 停班；ON 上班（可收窄成半日班） */
    public record Exc(String type, LocalTime overrideStart, Integer workMinutes) {
        public static Exc off() {
            return new Exc("OFF", null, null);
        }

        public static Exc on(LocalTime start, Integer minutes) {
            return new Exc("ON", start, minutes);
        }

        public boolean isOff() {
            return "OFF".equals(type);
        }

        public boolean isOn() {
            return "ON".equals(type);
        }
    }

    /** 一个可干活的时间段（绝对时刻，可能跨到次日） */
    public record Interval(String shiftCode, String shiftName, LocalDateTime start, LocalDateTime end) {
        boolean contains(LocalDateTime t) {
            return !t.isBefore(start) && t.isBefore(end);
        }

        boolean coversInclusiveEnd(LocalDateTime t) {
            return !t.isBefore(start) && !t.isAfter(end);
        }
    }

    /** 三参构造（既有）：等价于「只有一个班次」 */
    public ApsCalendar(String workDays, String dayStart, int dayMinutes) {
        this(workDays,
                List.of(new ShiftDef("S1", "白班", parseTime(dayStart), normalizeMinutes(dayMinutes))),
                Map.of());
    }

    public ApsCalendar(String workDays, List<ShiftDef> shiftDefs, Map<LocalDate, Exc> exceptions) {
        if (workDays == null || !workDays.matches("[01]{7}")) {
            throw new IllegalArgumentException("work_days 必须是 7 位 0/1：" + workDays);
        }
        this.workDays = new boolean[7];
        for (int i = 0; i < 7; i++) {
            this.workDays[i] = workDays.charAt(i) == '1';
        }
        if (shiftDefs == null || shiftDefs.isEmpty()) {
            throw new IllegalArgumentException("至少需要一个班次");
        }
        if (shiftDefs.size() > MAX_SHIFTS) {
            throw new IllegalArgumentException("班次过多（上限 " + MAX_SHIFTS + "）：" + shiftDefs.size());
        }
        List<ShiftDef> sorted = new ArrayList<>(shiftDefs);
        sorted.sort(Comparator.comparing(ShiftDef::start));
        for (ShiftDef s : sorted) {
            if (s.start() == null) {
                throw new IllegalArgumentException("班次缺少开始时刻：" + s.code());
            }
            if (s.minutes() <= 0 || s.minutes() > 24 * 60) {
                throw new IllegalArgumentException("班次时长必须在 1~1440 分钟：" + s.minutes());
            }
        }
        validateNoOverlap(sorted);
        this.shifts = List.copyOf(sorted);
        this.exceptions = exceptions == null ? Map.of() : Map.copyOf(exceptions);
    }

    /** 内置兜底：周一至周五、08:00 起、每天 480 分钟（没配日历时用，部署不依赖种子数据） */
    public static ApsCalendar fallback() {
        return new ApsCalendar("1111100", "08:00", 480);
    }

    // ---------------------------------------------------------------- 日历查询

    /** 周模式是否上班（不含例外） */
    public boolean isWorkingDay(LocalDate date) {
        return workDays[date.getDayOfWeek().getValue() - 1];
    }

    public LocalTime dayStart() {
        return shifts.get(0).start();
    }

    /** 模式日班次合计分钟（不含例外），RCCP 名义产能原来用它，语义保持不变 */
    public int dayMinutes() {
        return shifts.stream().mapToInt(ShiftDef::minutes).sum();
    }

    /** 某一日实际班次分钟（含例外） */
    public long minutesOn(LocalDate date) {
        return intervalsOf(date).stream()
                .mapToLong(iv -> Duration.between(iv.start(), iv.end()).toMinutes())
                .sum();
    }

    /**
     * 某日（作为**班次起始日**）的区间列表，按开始时刻排序。
     *
     * <p>跨夜班的后半段不会出现在次日的列表里——次日只知道「自己这一天的班次」。
     * 需要「覆盖某一时刻的所有区间」时用 {@link #windowIntervals(LocalDate)}。
     */
    public List<Interval> intervalsOf(LocalDate date) {
        return cache.computeIfAbsent(date, this::buildIntervals);
    }

    private List<Interval> buildIntervals(LocalDate d) {
        Exc exc = exceptions.get(d);
        if (exc != null && exc.isOff()) {
            return List.of();
        }
        boolean weeklyWork = isWorkingDay(d);
        boolean exceptionOn = exc != null && exc.isOn();
        if (!weeklyWork && !exceptionOn) {
            return List.of();
        }
        List<Interval> list = new ArrayList<>();
        if (exceptionOn && exc.workMinutes() != null) {
            // 半日班：只有一段，开始取 overrideStart（缺省首班开始）
            LocalTime start = exc.overrideStart() == null ? shifts.get(0).start() : exc.overrideStart();
            list.add(new Interval(shifts.get(0).code(), shifts.get(0).name(),
                    LocalDateTime.of(d, start), LocalDateTime.of(d, start).plusMinutes(exc.workMinutes())));
            return List.copyOf(list);
        }
        for (ShiftDef s : shifts) {
            LocalDateTime start = LocalDateTime.of(d, s.start());
            list.add(new Interval(s.code(), s.name(), start, start.plusMinutes(s.minutes())));
        }
        return List.copyOf(list);
    }

    /** d-1 / d / d+1 三天的区间合并排序：查「此刻是否在班上」必须看前一天跨过来的夜班 */
    private List<Interval> windowIntervals(LocalDate d) {
        List<Interval> list = new ArrayList<>();
        list.addAll(intervalsOf(d.minusDays(1)));
        list.addAll(intervalsOf(d));
        list.addAll(intervalsOf(d.plusDays(1)));
        list.sort(Comparator.comparing(Interval::start));
        return list;
    }

    // ---------------------------------------------------------------- 推进 / 回退

    /** 把时刻推进到「最近的工作时刻」：非工作日→下一工作日开工，已下班→下一班开工 */
    public LocalDateTime nextWorkingMoment(LocalDateTime time) {
        LocalDateTime cur = time;
        for (int guard = 0; guard < MAX_SCAN_DAYS; guard++) {
            for (Interval iv : windowIntervals(cur.toLocalDate())) {
                if (iv.end().isAfter(cur)) {
                    return cur.isBefore(iv.start()) ? iv.start() : cur;
                }
            }
            cur = cur.toLocalDate().plusDays(1).atStartOfDay();
        }
        throw new IllegalStateException("日历上没有可用工作日，请检查 work_days / 班次配置");
    }

    /** 从 from 起占用 minutes 分钟（按日历推进，跳过班间空档），返回结束时刻 */
    public LocalDateTime advance(LocalDateTime from, long minutes) {
        LocalDateTime cur = nextWorkingMoment(from);
        if (minutes <= 0) {
            return cur;
        }
        long remain = minutes;
        for (int guard = 0; guard < MAX_SCAN_DAYS; guard++) {
            Interval hit = null;
            for (Interval iv : windowIntervals(cur.toLocalDate())) {
                if (iv.contains(cur)) {
                    hit = iv;
                    break;
                }
            }
            if (hit == null) {
                cur = nextWorkingMoment(cur);
                continue;
            }
            long capacity = Duration.between(cur, hit.end()).toMinutes();
            if (remain <= capacity) {
                return cur.plusMinutes(remain);
            }
            remain -= capacity;
            cur = nextWorkingMoment(hit.end());
        }
        throw new IllegalStateException("工序时长超出可排范围：" + minutes + " 分钟");
    }

    /** 能否在 [start, limit) 内放下 minutes 分钟；limit 为 null 表示不设上界 */
    public boolean fits(LocalDateTime start, LocalDateTime limit, long minutes) {
        LocalDateTime end = advance(start, minutes);
        return limit == null || !end.isAfter(limit);
    }

    /**
     * 把时刻回退到「最近的、还在班上的时刻」：在班中返回自身，已下班返回当日最后一班的下班，
     * 未到开工或非工作日返回**上一工作日**最后一班的下班。倒排的一切都从这里出发。
     */
    public LocalDateTime previousWorkingMoment(LocalDateTime time) {
        LocalDateTime cur = time;
        for (int guard = 0; guard < MAX_SCAN_DAYS; guard++) {
            List<Interval> list = windowIntervals(cur.toLocalDate());
            for (int i = list.size() - 1; i >= 0; i--) {
                Interval iv = list.get(i);
                if (!iv.start().isAfter(cur)) {
                    return cur.isAfter(iv.end()) ? iv.end() : cur;
                }
            }
            cur = cur.toLocalDate().atStartOfDay().minusMinutes(1);
        }
        throw new IllegalStateException("日历上没有可用工作日，请检查 work_days / 班次配置");
    }

    /**
     * {@link #advance} 的镜像：从 to 往前占用 minutes 分钟，返回开始时刻。
     *
     * <p>[start, to) 恰好占用 minutes 分钟（按日历），跨班、跨夜、跨周末自然得出。
     */
    public LocalDateTime rewind(LocalDateTime to, long minutes) {
        LocalDateTime cur = previousWorkingMoment(to);
        if (minutes <= 0) {
            return cur;
        }
        long remain = minutes;
        for (int guard = 0; guard < MAX_SCAN_DAYS; guard++) {
            Interval hit = null;
            for (Interval iv : windowIntervals(cur.toLocalDate())) {
                if (iv.coversInclusiveEnd(cur)) {
                    hit = iv;
                    break;
                }
            }
            if (hit == null) {
                cur = previousWorkingMoment(cur);
                continue;
            }
            long capacity = Duration.between(hit.start(), cur).toMinutes();
            if (remain <= capacity) {
                return cur.minusMinutes(remain);
            }
            remain -= capacity;
            cur = previousWorkingMoment(hit.start().minusMinutes(1));
        }
        throw new IllegalStateException("工序时长超出可排范围：" + minutes + " 分钟");
    }

    // ---------------------------------------------------------------- 负荷切片

    /**
     * 把区间切成「按天、只算班次内」的工作分钟。负荷图的一格就是这里的一段。
     *
     * <p>只取班次区间与 [start, end) 的交集：跨天工序夜里那段空档不算负荷（它不是越班，
     * 只是没在干活），跨周末的周末也不出量。合计 = 该工序按日历算的工作分钟，也就是排程
     * {@link #advance} 吃掉的分钟，**不等于墙钟 {@code Duration}**。
     *
     * <p>跨夜班的后半段归**起始日**（见类注释），所以多班次下 Σslices 仍等于 advance。
     */
    public List<DaySlice> splitByDay(LocalDateTime start, LocalDateTime end) {
        List<DaySlice> slices = new ArrayList<>();
        if (start == null || end == null || !end.isAfter(start)) {
            return slices;
        }
        LocalDate last = end.toLocalDate();
        Map<LocalDate, Long> merged = new LinkedHashMap<>();
        for (LocalDate d = start.toLocalDate(); !d.isAfter(last) && merged.size() < MAX_SCAN_DAYS; d = d.plusDays(1)) {
            for (Interval iv : intervalsOf(d)) {
                long minutes = overlapMinutes(start, end, iv.start(), iv.end());
                // 正好在开工那一刻结束 / 在下班那一刻才开始，都不给这一行（0 分钟的行只是噪音）
                if (minutes > 0) {
                    merged.merge(d, minutes, Long::sum);
                }
            }
        }
        merged.forEach((d, m) -> slices.add(new DaySlice(d, m)));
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

    // ---------------------------------------------------------------- 内部

    private static LocalTime parseTime(String value) {
        return LocalTime.parse(value == null ? "08:00" : value, HH_MM);
    }

    private static int normalizeMinutes(int minutes) {
        return minutes <= 0 ? 480 : minutes;
    }

    /**
     * 同一天内班次不得重叠：把每个班次放在 [0, 2880) 的分钟轴上（跨夜班会超过 1440），
     * 两两判相交，并且跨夜班还要和**次日**的早班比一次——「22:00+480」到次日 06:00，
     * 若次日有 05:00 的班就重了。
     */
    private static void validateNoOverlap(List<ShiftDef> sorted) {
        List<int[]> spans = new ArrayList<>();
        for (ShiftDef s : sorted) {
            int from = s.start().getHour() * 60 + s.start().getMinute();
            spans.add(new int[]{from, from + s.minutes()});
        }
        for (int i = 0; i < spans.size(); i++) {
            for (int j = i + 1; j < spans.size(); j++) {
                if (spans.get(i)[1] > spans.get(j)[0]) {
                    throw new IllegalArgumentException("班次时间重叠：" + sorted.get(i).code()
                            + " 与 " + sorted.get(j).code());
                }
            }
        }
        for (int i = 0; i < spans.size(); i++) {
            int overflow = spans.get(i)[1] - 24 * 60;
            if (overflow <= 0) {
                continue;
            }
            for (int j = 0; j < spans.size(); j++) {
                if (i != j && spans.get(j)[0] < overflow) {
                    throw new IllegalArgumentException("跨夜班 " + sorted.get(i).code()
                            + " 与次日班次 " + sorted.get(j).code() + " 重叠");
                }
            }
        }
    }
}
