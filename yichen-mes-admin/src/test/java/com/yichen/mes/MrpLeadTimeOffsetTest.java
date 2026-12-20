package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MrpLine;
import com.yichen.mes.execution.dto.MrpResult;
import com.yichen.mes.execution.service.MrpPlanService;
import com.yichen.mes.execution.stock.MaterialInTransitDatedPort;
import com.yichen.mes.execution.stock.MaterialInTransitPort;
import com.yichen.mes.execution.stock.MaterialStockSummaryPort;
import com.yichen.mes.execution.stock.SalesDemandLine;
import com.yichen.mes.execution.stock.SalesDemandPort;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M24-G：采购提前期偏移（建议下单日 + 下单时点三态）。
 *
 * <p>核心语义：采购件 {@code 建议下单日 = 需求日 − lead_time_days}，三态只在<b>真有缺口</b>时判定；
 * 提前期 0 / 空 / 负数 = <b>未维护</b>，算不出建议日时给 null（页面显示「—」），绝不假装「今天下单」。
 *
 * <p>夹具号段 {@code 9_995_*}（勿与其它测试类复用）；日期全部相对 {@code LocalDate.now()} 生成——
 * 硬编码日期会在跑测试那天之后失效。
 */
@Import({MrpLeadTimeOffsetTest.DemandStub.class, MrpLeadTimeOffsetTest.SupplyStub.class,
        MrpLeadTimeOffsetTest.DatedStub.class})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MrpLeadTimeOffsetTest extends PostgresIntegrationTest {

    /** 提前期 10 天的采购件 */
    private static final Long LEAD10 = 9_995_001L;
    /** 提前期未维护（未写字段，列默认 0）的采购件 */
    private static final Long NOLEAD = 9_995_002L;
    private static final Long MAN = 9_995_003L;
    private static final Long ROUTING = 9_995_010L;

    @Autowired
    private MrpPlanService mrpPlanService;

    @Autowired
    private BomService bomService;

    private final LocalDate from = LocalDate.now();
    private final LocalDate to = LocalDate.now().plusDays(90);

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        DemandStub.reset();
        SupplyStub.reset();
        DatedStub.reset();
        insertMaterial(LEAD10, "LT-LEAD10", "提前期十天采购件", 10);
        insertMaterial(NOLEAD, "LT-NOLEAD", "提前期未维护采购件", 0);
        insertMaterial(MAN, "LT-MAN", "提前期成品件", 0);
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(1L);
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 建议日计算

    @Test
    @DisplayName("建议下单日 = 需求日 − 提前期，远期行三态 NORMAL")
    void suggestedOrderDateIsDueMinusLeadTime() {
        demand(LEAD10, "LT-LEAD10", LocalDate.now().plusDays(20), "100");

        MrpResult result = mrpPlanService.netDemand(from, to);
        MrpLine row = result.getBuyLines().get(0);

        assertEquals(10, row.getLeadTimeDays(), "提前期原样回显，页面才有依据说明为什么是这个日子");
        assertEquals(LocalDate.now().plusDays(10), row.getSuggestedOrderDate());
        assertEquals("NORMAL", row.getOrderDateState());
        assertEquals(0, result.getLateOrderCount());
        assertEquals(0, result.getLeadTimeMissingCount());
        assertEquals(0, new BigDecimal("100").compareTo(row.getNetQty()), "有缺口才谈下单时机");
    }

    @Test
    @DisplayName("提前期 0 = 未维护：建议日 null、state null，并计入 leadTimeMissingCount")
    void zeroLeadTimeIsUnmaintained() {
        demand(NOLEAD, "LT-NOLEAD", LocalDate.now().plusDays(20), "100");

        MrpResult result = mrpPlanService.netDemand(from, to);
        MrpLine row = result.getBuyLines().get(0);

        assertNull(row.getLeadTimeDays(), "0 不当 0 天用，回 null 让页面显示「—」");
        assertNull(row.getSuggestedOrderDate(), "算不出就给 null，不能回填成需求日当天");
        assertNull(row.getOrderDateState(), "算不出日子就没有「逾期」可言");
        assertEquals(1, result.getLeadTimeMissingCount(),
                "整列「—」必须显式提示未维护，否则会被当成功能没生效");
        assertEquals(0, result.getLateOrderCount());
    }

    @Test
    @DisplayName("建议日已过：OVERDUE 且计入 lateOrderCount")
    void overdueWhenSuggestedInPast() {
        // 需求日 今天+3、提前期 10 → 建议日 今天−7，已经该下单了
        demand(LEAD10, "LT-LEAD10", LocalDate.now().plusDays(3), "100");

        MrpResult result = mrpPlanService.netDemand(from, to);
        MrpLine row = result.getBuyLines().get(0);

        assertEquals(LocalDate.now().minusDays(7), row.getSuggestedOrderDate());
        assertEquals("OVERDUE", row.getOrderDateState());
        assertEquals(1, result.getLateOrderCount());
    }

    @Test
    @DisplayName("临近窗口：建议日=今天 与 今天+3 均为 SOON，今天+4 转 NORMAL")
    void soonBoundaries() {
        // 提前期统一 10：需求日 今天+10 / +13 / +14 → 建议日 今天 / 今天+3 / 今天+4
        demand(LEAD10, "LT-LEAD10", LocalDate.now().plusDays(10), "100");
        demand(LEAD10, "LT-LEAD10", LocalDate.now().plusDays(13), "100");
        demand(LEAD10, "LT-LEAD10", LocalDate.now().plusDays(14), "100");

        MrpResult result = mrpPlanService.netDemand(from, to);
        Map<LocalDate, String> states = new LinkedHashMap<>();
        for (MrpLine row : result.getBuyLines()) {
            states.put(row.getSuggestedOrderDate(), row.getOrderDateState());
        }

        assertEquals("SOON", states.get(LocalDate.now()), "今天下单也算临近");
        assertEquals("SOON", states.get(LocalDate.now().plusDays(3)), "窗口含端点");
        assertEquals("NORMAL", states.get(LocalDate.now().plusDays(4)), "第 4 天才转正常");
        assertEquals(0, result.getLateOrderCount(), "临期不是逾期");
    }

    // ---------------------------------------------------------------- 不该判定的场景

    @Test
    @DisplayName("已满足的行：建议日照显示，但 state 为 null、不计入逾期")
    void satisfiedRowShowsDateWithoutState() {
        demand(LEAD10, "LT-LEAD10", LocalDate.now().plusDays(3), "100");
        SupplyStub.stock.put(LEAD10, new BigDecimal("500"));

        MrpResult result = mrpPlanService.netDemand(from, to);
        MrpLine row = result.getBuyLines().get(0);

        assertEquals(0, row.getNetQty().signum(), "库存够，无缺口");
        assertEquals(LocalDate.now().minusDays(7), row.getSuggestedOrderDate(),
                "日期照显示：计划员仍要知道「假如要买，什么时候该下单」");
        assertNull(row.getOrderDateState(),
                "不买就没有行动意义；标红会出现「红了一片但都不用管」，统计卡也对不上");
        assertEquals(0, result.getLateOrderCount());
    }

    @Test
    @DisplayName("缺需求日：建议日 null，既不算未维护也不算逾期")
    void missingDueDateYieldsNothing() {
        demand(LEAD10, "LT-LEAD10", null, "100");

        MrpResult result = mrpPlanService.netDemand(from, to);
        MrpLine row = result.getBuyLines().get(0);

        assertNull(row.getEarliestDate(), "夹具本身就是无需求日");
        assertNull(row.getSuggestedOrderDate(), "没有需求日就没有基准日");
        assertNull(row.getOrderDateState());
        assertEquals(0, result.getLeadTimeMissingCount(),
                "提前期是维护好的，缺的是需求日——两件事不能混成一个提示");
        assertEquals(0, result.getLateOrderCount());
        assertEquals(0, new BigDecimal("100").compareTo(row.getNetQty()), "缺口本身照常算");
    }

    @Test
    @DisplayName("自制件不给提前期偏移（开工时机归 APS 倒排，MRP 不掺和）")
    void makeItemsHaveNoOffset() {
        insertRouting(ROUTING, "RT-LT", MAN);
        BomLineRequest line = new BomLineRequest();
        line.setComponentMaterialId(LEAD10);
        line.setQtyPer(new BigDecimal("2"));
        line.setLossRate(BigDecimal.ZERO);
        createBom("BOM-LT-MAN", MAN, ROUTING, line);
        demand(MAN, "LT-MAN", LocalDate.now().plusDays(3), "50");

        MrpResult result = mrpPlanService.netDemand(from, to);
        MrpLine makeRow = byId(result.getMakeLines()).get(MAN);
        MrpLine buyRow = byId(result.getBuyLines()).get(LEAD10);

        assertNull(makeRow.getLeadTimeDays(), "自制件回 null，不是 0");
        assertNull(makeRow.getSuggestedOrderDate());
        assertNull(makeRow.getOrderDateState());

        assertNotNull(buyRow.getSuggestedOrderDate(), "组件照常给建议日");
        assertEquals(LocalDate.now().minusDays(7), buyRow.getSuggestedOrderDate(),
                "组件需求日继承成品（今天+3），提前期 10 → 今天−7");
    }

    @Test
    @DisplayName("毛需求模式不算下单时机：字段全 null、统计为 0")
    void grossModeHasNoOffset() {
        demand(LEAD10, "LT-LEAD10", LocalDate.now().plusDays(3), "100");

        MrpResult result = mrpPlanService.salesDemand(from, to);
        MrpLine row = result.getBuyLines().get(0);

        assertNull(row.getLeadTimeDays(), "毛需求没抵供给，「该不该下单」还没有结论");
        assertNull(row.getSuggestedOrderDate());
        assertNull(row.getOrderDateState());
        assertEquals(0, result.getLateOrderCount());
        assertEquals(0, result.getLeadTimeMissingCount());
    }

    @Test
    @DisplayName("统计恒等：lateOrderCount = OVERDUE 行数，leadTimeMissingCount = 有缺口且提前期未维护的行数")
    void countsMatchRows() {
        // LEAD10：三行，其中两行过期、一行正常
        demand(LEAD10, "LT-LEAD10", LocalDate.now().plusDays(3), "100");   // 建议 今天−7 → OVERDUE
        demand(LEAD10, "LT-LEAD10", LocalDate.now().plusDays(5), "100");   // 建议 今天−5 → OVERDUE
        demand(LEAD10, "LT-LEAD10", LocalDate.now().plusDays(40), "100");  // 建议 今天+30 → NORMAL
        // NOLEAD：两行，有缺口且提前期未维护
        demand(NOLEAD, "LT-NOLEAD", LocalDate.now().plusDays(3), "100");
        demand(NOLEAD, "LT-NOLEAD", LocalDate.now().plusDays(6), "100");

        MrpResult result = mrpPlanService.netDemand(from, to);

        long overdue = result.getBuyLines().stream()
                .filter(l -> "OVERDUE".equals(l.getOrderDateState())).count();
        long missing = result.getBuyLines().stream()
                .filter(l -> l.getLeadTimeDays() == null && l.getNetQty() != null && l.getNetQty().signum() > 0)
                .count();

        assertEquals(2, overdue, "前置条件：两行过期");
        assertEquals(overdue, result.getLateOrderCount().longValue(), "卡片数字必须等于标红行数");
        assertEquals(2, missing, "前置条件：两行未维护且有缺口");
        assertEquals(missing, result.getLeadTimeMissingCount().longValue(),
                "未维护提示的行数必须等于实际显示「—」且有缺口的行数");
    }

    // ---------------------------------------------------------------- 辅助

    private void demand(Long materialId, String code, LocalDate deliveryDate, String qty) {
        SalesDemandLine line = new SalesDemandLine();
        line.setOrderNo("SO-LT-" + code + "-" + (deliveryDate == null ? "NA" : deliveryDate));
        line.setItemId(materialId);
        line.setMaterialId(materialId);
        line.setMaterialCode(code);
        line.setMaterialName("提前期测试物料");
        line.setUnit("件");
        line.setOpenQty(new BigDecimal(qty));
        line.setDeliveryDate(deliveryDate);
        DemandStub.lines.add(line);
    }

    private void insertRouting(Long id, String code, Long productId) {
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, '1.0', ?, 'ACTIVE', 0, FALSE)",
                id, "RT" + id, code, code, productId);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, version, deleted) "
                        + "VALUES (?, 1, ?, ?, 10, 'OP10', '加工', 0, FALSE)",
                id + 100, "OP" + (id + 100), id);
    }

    private void createBom(String code, Long productId, Long routingId, BomLineRequest... lines) {
        BomCreateRequest req = new BomCreateRequest();
        req.setCode(code);
        req.setBomVersion("1.0");
        req.setProductMaterialId(productId);
        req.setRoutingId(routingId);
        req.setBaseQty(BigDecimal.ONE);
        req.setItems(List.of(lines));
        Long id = bomService.create(req).getHeader().getId();
        bomService.publish(id);
    }

    private Map<Long, MrpLine> byId(List<MrpLine> lines) {
        return lines.stream().collect(Collectors.toMap(MrpLine::getMaterialId, Function.identity()));
    }

    private void insertMaterial(Long erpMaterialId, String code, String name, int leadTimeDays) {
        jdbc.update("DELETE FROM md_material WHERE erp_material_id = ?", erpMaterialId);
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "purchase_price, safety_stock, lead_time_days, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, '件', 1, 0, ?, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name, leadTimeDays);
    }

    @TestConfiguration
    static class DemandStub {

        static final List<SalesDemandLine> lines = new ArrayList<>();

        static void reset() {
            lines.clear();
        }

        @Bean
        @Primary
        SalesDemandPort stubSalesDemandPort() {
            return (from, to) -> new ArrayList<>(lines);
        }
    }

    @TestConfiguration
    static class SupplyStub {

        static final Map<Long, BigDecimal> stock = new HashMap<>();

        static void reset() {
            stock.clear();
        }

        @Bean
        @Primary
        MaterialStockSummaryPort stubStockSummaryPort() {
            return ids -> {
                Map<Long, BigDecimal> copy = new LinkedHashMap<>();
                for (Long id : ids) {
                    copy.put(id, stock.getOrDefault(id, BigDecimal.ZERO));
                }
                return copy;
            };
        }

        /** 本类不关心在途分档，统一回空桶（分档路径仍生效，只是没有在途） */
        @Bean
        @Primary
        MaterialInTransitPort stubInTransitPort() {
            return ids -> new LinkedHashMap<>();
        }
    }

    @TestConfiguration
    static class DatedStub {

        static void reset() {
            // 本类固定回空桶，无状态可清
        }

        @Bean
        @Primary
        MaterialInTransitDatedPort stubDatedPort() {
            return ids -> List.<MaterialInTransitDatedPort.InTransitBucket>of();
        }
    }
}
