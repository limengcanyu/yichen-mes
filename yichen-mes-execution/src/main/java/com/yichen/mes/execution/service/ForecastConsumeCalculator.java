package com.yichen.mes.execution.service;

import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 预测冲销（M25）：销售订单优先消耗「同一物料、需求日在窗口内」的预测。
 *
 * <p><b>纯函数，计算时调用、结果不落库</b>。MRP 计算与需求池的「冲销预览」共用本类，
 * 保证两处给出同一个数字（口径漂移是这类匹配算法最贵的 bug）。
 *
 * <p>规则（见 docs/mrp-forecast-demand-design.md §4.2）：
 * <ol>
 *   <li>按物料独立匹配，物料之间不互相消耗；</li>
 *   <li>销售行按需求日升序逐条消耗；日期为 null 的销售行不参与（算不出距离），但仍会进需求；</li>
 *   <li>候选预测 = {@code remaining > 0} 且 {@code |预测日 − 销售日| <= consumeDays}；</li>
 *   <li>候选按「日期差升序 → 同差时更早的预测优先 → id 升序」排，逐条吃满为止；</li>
 *   <li>销售超出预测不报错：剩下的量照常进需求（本来就要满足），只是不再冲销。</li>
 * </ol>
 */
@Slf4j
public final class ForecastConsumeCalculator {

    private ForecastConsumeCalculator() {
    }

    /** 一条预测行（id 为 DB 主键，用于把结果对回原行） */
    public record Forecast(Long id, Long materialId, LocalDate date, BigDecimal qty) {
    }

    /** 一条销售行（orderNo 用于展示「被哪个订单冲掉」） */
    public record Sale(String orderNo, Long materialId, LocalDate date, BigDecimal qty) {
    }

    /** 一次冲销动作：某张销售单冲掉了这条预测多少 */
    public record Hit(String orderNo, LocalDate date, BigDecimal qty) {
    }

    /** 单条预测的冲销结果 */
    public record Consumed(BigDecimal consumed, BigDecimal remaining, List<Hit> hits) {
    }

    /**
     * @param forecasts  参与冲销的预测行（调用方已按「窗口内、ACTIVE」筛好）
     * @param sales      销售行（调用方已按窗口筛好；null 日期会被忽略）
     * @param consumeDays 冲销窗口天数，0 = 只冲同日
     * @return 预测 id → 冲销结果；输入里每条预测都会有一条结果（未被冲销时 consumed=0、remaining=原量）
     */
    public static Map<Long, Consumed> consume(List<Forecast> forecasts, List<Sale> sales, int consumeDays) {
        int window = Math.max(0, consumeDays);
        Map<Long, List<Forecast>> byMaterial = new LinkedHashMap<>();
        for (Forecast f : forecasts) {
            if (f == null || f.id() == null || f.materialId() == null || f.date() == null
                    || f.qty() == null || f.qty().signum() <= 0) {
                continue;
            }
            byMaterial.computeIfAbsent(f.materialId(), k -> new ArrayList<>()).add(f);
        }

        Map<Long, List<Sale>> salesByMaterial = new HashMap<>();
        if (sales != null) {
            for (Sale s : sales) {
                if (s == null || s.materialId() == null || s.date() == null
                        || s.qty() == null || s.qty().signum() <= 0) {
                    continue;
                }
                salesByMaterial.computeIfAbsent(s.materialId(), k -> new ArrayList<>()).add(s);
            }
        }

        Map<Long, Consumed> result = new LinkedHashMap<>();
        for (Map.Entry<Long, List<Forecast>> entry : byMaterial.entrySet()) {
            List<Forecast> group = entry.getValue();
            // 预测按日期 + id 固定顺序，结果稳定可断言
            group.sort(Comparator.comparing(Forecast::date).thenComparing(Forecast::id));

            Map<Long, BigDecimal> remaining = new LinkedHashMap<>();
            Map<Long, List<Hit>> hits = new LinkedHashMap<>();
            for (Forecast f : group) {
                remaining.put(f.id(), f.qty());
                hits.put(f.id(), new ArrayList<>());
            }

            // getOrDefault 的默认值 List.of() 不可变，sort 会抛 UnsupportedOperationException
            List<Sale> groupSales = new ArrayList<>(
                    salesByMaterial.getOrDefault(entry.getKey(), List.of()));
            groupSales.sort(Comparator.comparing(Sale::date)
                    .thenComparing(s -> s.orderNo() == null ? "" : s.orderNo()));

            for (Sale sale : groupSales) {
                BigDecimal need = sale.qty();
                for (Forecast f : candidates(group, remaining, sale.date(), window)) {
                    if (need.signum() <= 0) {
                        break;
                    }
                    BigDecimal left = remaining.get(f.id());
                    BigDecimal take = need.min(left);
                    remaining.put(f.id(), left.subtract(take));
                    hits.get(f.id()).add(new Hit(sale.orderNo(), sale.date(), take));
                    need = need.subtract(take);
                }
            }

            for (Forecast f : group) {
                BigDecimal left = remaining.get(f.id());
                result.put(f.id(), new Consumed(f.qty().subtract(left), left, hits.get(f.id())));
            }
        }
        return result;
    }

    /** 窗口内、还有余量的预测，按「日期差 → 预测日更早优先 → id」排 */
    private static List<Forecast> candidates(List<Forecast> group, Map<Long, BigDecimal> remaining,
                                             LocalDate saleDate, int window) {
        List<Forecast> candidates = group.stream()
                .filter(f -> remaining.get(f.id()).signum() > 0)
                .filter(f -> Math.abs(ChronoUnit.DAYS.between(f.date(), saleDate)) <= window)
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        candidates.sort(Comparator
                .comparingLong((Forecast f) -> Math.abs(ChronoUnit.DAYS.between(f.date(), saleDate)))
                .thenComparing(Forecast::date)
                .thenComparing(Forecast::id));
        return candidates;
    }

    /** 汇总用：结果里的总冲销量 / 总剩余量（页面自证：两者之和 = 窗口内生效预测总量） */
    public static BigDecimal sumConsumed(Map<Long, Consumed> result) {
        return result.values().stream().map(Consumed::consumed).filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    public static BigDecimal sumRemaining(Map<Long, Consumed> result) {
        return result.values().stream().map(Consumed::remaining).filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
