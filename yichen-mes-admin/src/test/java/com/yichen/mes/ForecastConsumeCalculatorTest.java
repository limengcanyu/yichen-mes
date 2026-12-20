package com.yichen.mes;

import com.yichen.mes.execution.service.ForecastConsumeCalculator;
import com.yichen.mes.execution.service.ForecastConsumeCalculator.Consumed;
import com.yichen.mes.execution.service.ForecastConsumeCalculator.Forecast;
import com.yichen.mes.execution.service.ForecastConsumeCalculator.Hit;
import com.yichen.mes.execution.service.ForecastConsumeCalculator.Sale;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M25 预测冲销的纯算法单测（不起 Spring）：窗口语义、匹配顺序、多单合冲、边界。
 *
 * <p>这些规则被 MRP 计算与需求池「冲销预览」共用，算法改了这里先红。
 */
class ForecastConsumeCalculatorTest {

    private static final Long MAT = 100L;

    private static final LocalDate DAY = LocalDate.of(2026, 12, 20);

    private static Forecast f(long id, LocalDate date, String qty) {
        return new Forecast(id, MAT, date, new BigDecimal(qty));
    }

    private static Sale s(String no, LocalDate date, String qty) {
        return new Sale(no, MAT, date, new BigDecimal(qty));
    }

    @Test
    @DisplayName("窗口 0：只冲同日，相邻日不冲")
    void zeroWindowOnlySameDay() {
        Map<Long, Consumed> result = ForecastConsumeCalculator.consume(
                List.of(f(1, DAY, "100")), List.of(s("SO-1", DAY.plusDays(1), "100")), 0);

        assertEquals(0, result.get(1L).consumed().signum(), "差 1 天不冲");
        assertEquals(0, new BigDecimal("100").compareTo(result.get(1L).remaining()));
    }

    @Test
    @DisplayName("窗口边界：差 7 冲、差 8 不冲（含边界）")
    void windowIsInclusive() {
        Map<Long, Consumed> in = ForecastConsumeCalculator.consume(
                List.of(f(1, DAY, "100")), List.of(s("SO-1", DAY.plusDays(7), "100")), 7);
        Map<Long, Consumed> out = ForecastConsumeCalculator.consume(
                List.of(f(2, DAY, "100")), List.of(s("SO-1", DAY.plusDays(8), "100")), 7);

        assertEquals(0, new BigDecimal("100").compareTo(in.get(1L).consumed()), "正好 7 天要冲");
        assertEquals(0, out.get(2L).consumed().signum(), "8 天不冲");
    }

    @Test
    @DisplayName("同日多条预测：先冲更早日期的那个（backward 优先）")
    void earlierForecastConsumedFirstOnTie() {
        LocalDate sameAsSale = DAY.plusDays(3);
        // 两条与销售日距离都是 3 天：DAY 那条更早，应先被冲
        Map<Long, Consumed> result = ForecastConsumeCalculator.consume(
                List.of(f(1, sameAsSale.plusDays(3), "100"), f(2, DAY, "100")),
                List.of(s("SO-1", sameAsSale, "100")), 7);

        assertEquals(0, new BigDecimal("100").compareTo(result.get(2L).consumed()), "更早的 DAY 行先冲");
        assertEquals(0, result.get(1L).consumed().signum());
    }

    @Test
    @DisplayName("一张预测被多张销售单合冲；销售超出部分不报错、也不产生负数")
    void multipleSalesConsumeOneForecast() {
        Map<Long, Consumed> result = ForecastConsumeCalculator.consume(
                List.of(f(1, DAY, "100")),
                List.of(s("SO-1", DAY, "60"), s("SO-2", DAY, "80")), 0);

        Consumed c = result.get(1L);
        assertEquals(0, new BigDecimal("100").compareTo(c.consumed()), "总共只冲 100（预测上限）");
        assertEquals(0, c.remaining().signum());
        assertEquals(2, c.hits().size(), "两张单都留痕");
        assertEquals(0, new BigDecimal("60").compareTo(c.hits().get(0).qty()));
        assertEquals(0, new BigDecimal("40").compareTo(c.hits().get(1).qty()), "第二张只冲掉剩下的 40");
    }

    @Test
    @DisplayName("不同物料互不冲销；日期为 null 的销售行不参与")
    void materialIsolationAndNullDate() {
        Forecast other = new Forecast(9L, 999L, DAY, new BigDecimal("100"));
        Sale nullDate = new Sale("SO-X", MAT, null, new BigDecimal("100"));

        Map<Long, Consumed> result = ForecastConsumeCalculator.consume(
                List.of(f(1, DAY, "100"), other), List.of(nullDate), 7);

        assertEquals(0, result.get(1L).consumed().signum(), "null 日期算不出距离，不冲");
        assertEquals(0, result.get(9L).consumed().signum(), "别的物料不受影响");
    }

    @Test
    @DisplayName("未被冲销的预测也必须有结果条目（调用方直接 get 不判空）")
    void untouchedForecastStillHasEntry() {
        Map<Long, Consumed> result = ForecastConsumeCalculator.consume(
                List.of(f(1, DAY, "30")), List.of(), 7);

        assertTrue(result.containsKey(1L));
        assertEquals(0, result.get(1L).consumed().signum());
        assertTrue(result.get(1L).hits().isEmpty());
    }

    @Test
    @DisplayName("汇总：consumed + remaining = 预测总量")
    void sumsAreConserved() {
        Map<Long, Consumed> result = ForecastConsumeCalculator.consume(
                List.of(f(1, DAY, "100"), f(2, DAY.plusDays(1), "50")),
                List.of(s("SO-1", DAY, "30")), 7);

        assertEquals(0, new BigDecimal("30").compareTo(ForecastConsumeCalculator.sumConsumed(result)));
        assertEquals(0, new BigDecimal("120").compareTo(ForecastConsumeCalculator.sumRemaining(result)));
    }
}
