package com.yichen.mes.execution.atp;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * ATP 内核：把「有日期的供给 / 需求」压成一条逐日余额曲线，找出<b>最后一个缺口之后</b>的日子。
 *
 * <p>纯静态、不依赖 Spring。三条不可动摇的口径（见 {@code docs/atp-ctp-design.md}）：
 * <ol>
 *   <li><b>按日投影，不是「当前够不够」</b>：现在 0 件、12-25 到 100 件是可承诺的，
 *       只看当前库存会把它判成「无货」——这正是 SAP {@code V_V2} 的含义；</li>
 *   <li><b>逾期未兑现的供给/需求归到起点</b>：日期早于 {@code from} 的在途与未交行不能凭空消失
 *       （归「今天」而不是丢弃），否则余额会被高估或低估；</li>
 *   <li><b>承诺量从第一天起就占用，且不允许把后继需求透支成负数</b>：
 *       余额 = 现有 + 累计供给 − 累计需求 − 承诺量，承诺日取「最后一个负余额日的次日」——
 *       只要求当天 ≥ 0 会把「今天交 60、2 天后还有 50 的单」判成可行，实际后天缺 10。</li>
 * </ol>
 *
 * <p>「没有日期」的供给（未指定交期的采购在途 / 工单）<b>不归任何日期</b>，由调用方单列，
 * 不参与本类计算——给它们编一个日期等于假承诺（M24-F 已验证）。
 */
public final class AtpProjector {

    private AtpProjector() {
    }

    /** 一笔供给或需求：日期 + 数量（数量一律正数，方向由调用方决定） */
    public record Item(LocalDate date, BigDecimal qty) {
    }

    /**
     * 曲线上的变化点：只回「这一天有新事件」的日期（以及承诺落点），
     * 不是 90 行全给——否则页面表格的噪音大于信息。
     */
    public record Point(LocalDate date, BigDecimal supply, BigDecimal demand, BigDecimal balance) {
    }

    /**
     * @param promiseDate  最后一个负余额日的次日（当天起全程 ≥ 0 时就是起点）；窗口内给不出则为 null
     * @param withinHorizon 是否在窗口内算出承诺日
     * @param points       变化点（按日期升序，至少一条）
     * @param minBalance   窗口内最低余额（负数 = 最深缺口；用于页面提示「差多少」）
     */
    public record Result(LocalDate promiseDate, boolean withinHorizon, List<Point> points,
                         BigDecimal minBalance) {
    }

    /**
     * @param onHand      现有可用量（{@code null} 当 0）
     * @param supplies    有日期的供给（在途 / 在制）
     * @param demands     有日期的需求（已承诺未交销售行）
     * @param commitQty   本次要承诺的数量
     * @param from        起点（通常今天），早于它的日期归到这里
     * @param horizonEnd  窗口止（含）
     */
    public static Result project(BigDecimal onHand, List<Item> supplies, List<Item> demands,
                                 BigDecimal commitQty, LocalDate from, LocalDate horizonEnd) {
        BigDecimal hand = nz(onHand);
        BigDecimal commit = nz(commitQty);

        TreeMap<LocalDate, BigDecimal> supplyByDay = bucket(supplies, from);
        TreeMap<LocalDate, BigDecimal> demandByDay = bucket(demands, from);

        BigDecimal cumulativeSupply = BigDecimal.ZERO;
        BigDecimal cumulativeDemand = BigDecimal.ZERO;
        BigDecimal minBalance = null;
        LocalDate lastNegative = null;
        List<Point> points = new ArrayList<>();
        TreeMap<LocalDate, BigDecimal> balanceByDay = new TreeMap<>();

        for (LocalDate d = from; !d.isAfter(horizonEnd); d = d.plusDays(1)) {
            BigDecimal supply = supplyByDay.get(d);
            BigDecimal demand = demandByDay.get(d);
            cumulativeSupply = cumulativeSupply.add(nz(supply));
            cumulativeDemand = cumulativeDemand.add(nz(demand));
            BigDecimal balance = hand.add(cumulativeSupply).subtract(cumulativeDemand).subtract(commit);
            balanceByDay.put(d, balance);
            minBalance = min(minBalance, balance);
            if (balance.signum() < 0) {
                lastNegative = d;
            }
            if (supply != null || demand != null) {
                points.add(new Point(d, nz(supply), nz(demand), balance));
            }
        }

        // 承诺日 = 最后一个负余额日的次日。
        // 只要求「当天余额 ≥ 0」会把该保护的后继需求当成不存在（今天交 60、2 天后还有 50 的单就缺 10），
        // 这是 ATP 最经典的错误口径——SAP/Odoo 的可用量曲线都不允许为负。
        LocalDate promise = lastNegative == null ? from : lastNegative.plusDays(1);
        if (promise.isAfter(horizonEnd)) {
            promise = null;
        }
        if (points.isEmpty()) {
            points.add(new Point(from, BigDecimal.ZERO, BigDecimal.ZERO,
                    balanceByDay.getOrDefault(from, hand.subtract(commit))));
        } else if (promise != null) {
            LocalDate target = promise;
            if (points.stream().noneMatch(p -> p.date().equals(target))) {
                points.add(new Point(target, BigDecimal.ZERO, BigDecimal.ZERO,
                        balanceByDay.getOrDefault(target, BigDecimal.ZERO)));
            }
        }
        points.sort(java.util.Comparator.comparing(Point::date));
        return new Result(promise, promise != null, points,
                minBalance == null ? hand.subtract(commit) : minBalance);
    }

    /** 按日分桶；早于 from 的归到 from（逾期未兑现不能消失） */
    private static TreeMap<LocalDate, BigDecimal> bucket(List<Item> items, LocalDate from) {
        TreeMap<LocalDate, BigDecimal> map = new TreeMap<>();
        if (items == null) {
            return map;
        }
        for (Item item : items) {
            if (item == null || item.qty() == null || item.qty().signum() == 0) {
                continue;
            }
            LocalDate d = item.date() == null || item.date().isBefore(from) ? from : item.date();
            map.merge(d, item.qty(), BigDecimal::add);
        }
        return map;
    }

    /**
     * 给定「物料 → 各日期供给/需求」，算该物料第一个能满足 {@code qty} 的日期。
     *
     * <p>这是给「多子件材料齐套」用的便捷入口：同一套口径，避免每处各写一遍循环。
     */
    public static Map<Long, LocalDate> earliestByMaterial(Map<Long, BigDecimal> onHandByMaterial,
                                                          Map<Long, List<Item>> supplyByMaterial,
                                                          Map<Long, List<Item>> demandByMaterial,
                                                          Map<Long, BigDecimal> qtyByMaterial,
                                                          LocalDate from, LocalDate horizonEnd) {
        Map<Long, LocalDate> result = new HashMap<>();
        for (Map.Entry<Long, BigDecimal> e : qtyByMaterial.entrySet()) {
            Long id = e.getKey();
            Result r = project(onHandByMaterial.get(id),
                    supplyByMaterial.getOrDefault(id, List.of()),
                    demandByMaterial.getOrDefault(id, List.of()),
                    e.getValue(), from, horizonEnd);
            result.put(id, r.promiseDate());
        }
        return result;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal min(BigDecimal a, BigDecimal b) {
        if (a == null) {
            return b;
        }
        return a.compareTo(b) <= 0 ? a : b;
    }
}
