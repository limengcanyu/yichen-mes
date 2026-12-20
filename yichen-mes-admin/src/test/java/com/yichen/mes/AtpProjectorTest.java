package com.yichen.mes;

import com.yichen.mes.execution.atp.AtpProjector;
import com.yichen.mes.execution.atp.AtpProjector.Item;
import com.yichen.mes.execution.atp.AtpProjector.Point;
import com.yichen.mes.execution.atp.AtpProjector.Result;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M27 ATP 内核（纯函数，不启 Spring）。
 *
 * <p>日期一律相对 {@code LocalDate.now()}：硬编码会在这天之后失效。
 * 日历无关——内核只按「有事件的日子」推进，工作日判断在上层。
 */
class AtpProjectorTest {

    private final LocalDate today = LocalDate.now();
    private final LocalDate end = today.plusDays(30);

    private static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    private static Item item(LocalDate date, String qty) {
        return new Item(date, new BigDecimal(qty));
    }

    @Test
    @DisplayName("现有量足够：承诺日就是起点，曲线只有一条余额点")
    void onHandEnough() {
        Result r = AtpProjector.project(d("100"), List.of(), List.of(), d("30"), today, end);
        assertEquals(today, r.promiseDate());
        assertTrue(r.withinHorizon());
        assertEquals(1, r.points().size());
        assertEquals(0, r.points().get(0).supply().compareTo(BigDecimal.ZERO));
        assertEquals(0, r.points().get(0).balance().compareTo(d("70")));
    }

    @Test
    @DisplayName("现有 0、单笔在途 5 天后到 100：承诺日 = 到货日")
    void singleInTransit() {
        LocalDate arrive = today.plusDays(5);
        Result r = AtpProjector.project(d("0"), List.of(item(arrive, "100")), List.of(), d("30"), today, end);
        assertEquals(arrive, r.promiseDate());
        assertEquals(0, r.minBalance().compareTo(d("-30")));
    }

    @Test
    @DisplayName("多笔在途累加：第二笔到货后才够")
    void multipleInTransitAccumulate() {
        LocalDate a = today.plusDays(2);
        LocalDate b = today.plusDays(4);
        Result r = AtpProjector.project(d("0"),
                List.of(item(a, "20"), item(b, "20")), List.of(), d("30"), today, end);
        assertEquals(b, r.promiseDate());
    }

    @Test
    @DisplayName("先转正、再被已承诺需求打负、靠后一笔供给才真正可行：承诺日取最后关口之后")
    void protectCommittedDemand() {
        // 第 1 天到 50 → 余额 +10（只看当天会误判可行）；第 3 天要交已承诺的 30 → −20；
        // 第 5 天再补 30 → +10。正确答案是第 5 天，而不是第 1 天。
        LocalDate s1 = today.plusDays(1);
        LocalDate demandDay = today.plusDays(3);
        LocalDate s2 = today.plusDays(5);
        Result r = AtpProjector.project(d("0"),
                List.of(item(s1, "50"), item(s2, "30")),
                List.of(item(demandDay, "30")), d("40"), today, end);
        assertEquals(s2, r.promiseDate());
        // 承诺量从起点就占用，所以最低点是今天（−40），不是缺口那天（−20）
        assertEquals(0, r.minBalance().compareTo(d("-40")));
    }

    @Test
    @DisplayName("承诺量 0 且没有任何事件：起点可承诺")
    void zeroCommitNoEvent() {
        Result r = AtpProjector.project(d("0"), List.of(), List.of(), BigDecimal.ZERO, today, end);
        assertEquals(today, r.promiseDate());
        assertEquals(0, r.minBalance().compareTo(BigDecimal.ZERO));
    }

    @Test
    @DisplayName("窗口内始终不够：promiseDate 为 null，withinHorizon=false")
    void beyondHorizon() {
        Result r = AtpProjector.project(d("0"), List.of(item(today.plusDays(40), "100")),
                List.of(), d("30"), today, end);
        assertNull(r.promiseDate());
        assertFalse(r.withinHorizon());
        assertEquals(0, r.minBalance().compareTo(d("-30")));
    }

    @Test
    @DisplayName("同一天多笔供给合并成一个变化点")
    void sameDaySupplyMerged() {
        LocalDate arrive = today.plusDays(3);
        Result r = AtpProjector.project(d("0"),
                List.of(item(arrive, "10"), item(arrive, "20")), List.of(), d("25"), today, end);
        assertEquals(arrive, r.promiseDate());
        assertEquals(1, r.points().size());
        Point p = r.points().get(0);
        assertEquals(arrive, p.date());
        assertEquals(0, p.supply().compareTo(d("30")));
        assertEquals(0, p.balance().compareTo(d("5")));
    }

    @Test
    @DisplayName("逾期未兑现的供给归到起点，不能凭空消失")
    void overdueSupplyFoldedToStart() {
        Result r = AtpProjector.project(d("0"),
                List.of(item(today.minusDays(10), "50")), List.of(), d("30"), today, end);
        assertEquals(today, r.promiseDate());
        assertEquals(today, r.points().get(0).date());
    }
}
