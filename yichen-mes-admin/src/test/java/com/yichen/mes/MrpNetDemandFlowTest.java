package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.execution.dto.MrpLine;
import com.yichen.mes.execution.dto.MrpResult;
import com.yichen.mes.execution.service.MrpPlanService;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M24-B MRP 净需求抵减。
 *
 * <p>夹具（号段 9_990_*，勿与其它测试类复用）：
 * <pre>
 * FG-A(成品) ─┬─ SA(半成品, 自制) ×2 ── RAW1 ×3
 *             └─ RAW2(采购)     ×1
 * </pre>
 * 订单 FG-A 10 → 自制 FG-A 10 / SA 20，采购 RAW1 60 / RAW2 10。
 */
@Import(MrpNetDemandFlowTest.SupplyStub.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MrpNetDemandFlowTest extends PostgresIntegrationTest {

    private static final Long FG_A = 9_990_001L;
    private static final Long SA = 9_990_002L;
    private static final Long RAW1 = 9_990_003L;
    private static final Long RAW2 = 9_990_004L;
    private static final Long RT_A = 9_990_010L;

    @Autowired
    private MrpPlanService mrpPlanService;

    @Autowired
    private BomService bomService;

    private final LocalDate from = LocalDate.of(2026, 12, 19);
    private final LocalDate to = LocalDate.of(2027, 1, 18);

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        DemandStub.reset();
        SupplyStub.reset();
        jdbc.update("DELETE FROM base_bom_line");
        jdbc.update("DELETE FROM base_bom");
        jdbc.update("DELETE FROM base_operation WHERE routing_id = ?", RT_A);
        jdbc.update("DELETE FROM base_routing WHERE id = ?", RT_A);
        jdbc.update("DELETE FROM wo_order WHERE doc_no LIKE 'WO-NET-%'");
        jdbc.update("DELETE FROM md_material WHERE erp_material_id IN (?,?,?,?)", FG_A, SA, RAW1, RAW2);

        insertMaterial(FG_A, "NT-FG-A", "净需求成品A", "台");
        insertMaterial(SA, "NT-SA", "净需求半成品", "件");
        insertMaterial(RAW1, "NT-RAW1", "净需求原料1", "件");
        insertMaterial(RAW2, "NT-RAW2", "净需求原料2", "件");

        insertRouting(RT_A, "RT-NT-A", FG_A);
        createBom("BOM-NT-SA", SA, null, line(RAW1, "3", "0"));
        createBom("BOM-NT-FG-A", FG_A, RT_A, line(SA, "2", "0"), line(RAW2, "1", "0"));
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(1L);
        DemandStub.reset();
        SupplyStub.reset();
        TenantContext.clear();
    }

    @Test
    @DisplayName("净需求抵减：自制件抵库存+在制，采购件抵库存+在途，互不串用")
    void subtractsSupplyByKind() {
        DemandStub.lines.add(demand("SO-NET-001", 1L, FG_A, "10", LocalDate.of(2026, 12, 25)));
        SupplyStub.stock.put(FG_A, new BigDecimal("4"));
        SupplyStub.stock.put(RAW1, new BigDecimal("20"));
        SupplyStub.stock.put(RAW2, new BigDecimal("1"));
        SupplyStub.inTransit.put(RAW1, new BigDecimal("15"));
        workOrder(9_990_101L, FG_A, "RELEASED", "5", "2", "1"); // 余 5-2-1 = 2

        MrpResult result = mrpPlanService.netDemand(from, to);

        assertTrue(result.isNetMode());
        assertFalse(result.isStockUnknown());
        Map<Long, MrpLine> make = byId(result.getMakeLines());
        Map<Long, MrpLine> buy = byId(result.getBuyLines());

        assertEquals(0, new BigDecimal("10").compareTo(make.get(FG_A).getDemandQty()));
        assertEquals(0, new BigDecimal("4").compareTo(make.get(FG_A).getStockQty()));
        assertEquals(0, new BigDecimal("2").compareTo(make.get(FG_A).getWipQty()), "在制余量 = 5-2-1");
        assertEquals(0, new BigDecimal("6").compareTo(make.get(FG_A).getSupplyQty()));
        assertEquals(0, new BigDecimal("4").compareTo(make.get(FG_A).getNetQty()), "10 - (4+2)");
        assertNull(make.get(FG_A).getInTransitQty(), "自制件不抵在途，字段应是 null 而不是 0");

        assertEquals(0, new BigDecimal("20").compareTo(make.get(SA).getNetQty()), "SA 无库存无在制");
        assertEquals(0, BigDecimal.ZERO.compareTo(make.get(SA).getStockQty()), "没台账 = 0");

        assertEquals(0, new BigDecimal("20").compareTo(buy.get(RAW1).getStockQty()));
        assertEquals(0, new BigDecimal("15").compareTo(buy.get(RAW1).getInTransitQty()));
        assertEquals(0, new BigDecimal("25").compareTo(buy.get(RAW1).getNetQty()), "60 - (20+15)");
        assertNull(buy.get(RAW1).getWipQty(), "采购件不抵在制，字段应是 null 而不是 0");

        assertEquals(0, new BigDecimal("9").compareTo(buy.get(RAW2).getNetQty()), "10 - (1+0)");
        assertEquals(4, result.getShortageCount(), "四个物料都有缺口");
        assertEquals(0, result.getSatisfiedCount());
    }

    @Test
    @DisplayName("在制只算已下达工单，计划量单独统计：SCHEDULED 进计划量，COMPLETED/CANCELED 都不算")
    void countsOnlyReleasedWorkOrders() {
        DemandStub.lines.add(demand("SO-NET-002", 1L, FG_A, "15", LocalDate.of(2026, 12, 25)));
        workOrder(9_990_111L, FG_A, "RELEASED", "5", "0", "0");
        workOrder(9_990_112L, FG_A, "IN_PROGRESS", "4", "1", "0"); // 余 3
        workOrder(9_990_113L, FG_A, "ON_HOLD", "2", "0", "0");
        workOrder(9_990_114L, FG_A, "SCHEDULED", "10", "0", "0");  // 未下达，只算计划量
        workOrder(9_990_115L, FG_A, "COMPLETED", "3", "3", "0");   // 已完工，不算
        workOrder(9_990_116L, FG_A, "CANCELED", "8", "0", "0");    // 已取消，不算

        MrpResult result = mrpPlanService.netDemand(from, to);
        MrpLine fg = byId(result.getMakeLines()).get(FG_A);

        assertEquals(0, new BigDecimal("10").compareTo(fg.getWipQty()), "5 + 3 + 2，未下达/已完工/已取消不算在制");
        assertEquals(0, new BigDecimal("10").compareTo(fg.getPlannedQty()), "SCHEDULED 那条进计划量（M24-C 起算供给）");
        assertEquals(0, new BigDecimal("0").compareTo(fg.getNetQty()), "15 - (10 + 10) 截断为 0");
    }

    @Test
    @DisplayName("在制余量扣完工与报废，负数截断为 0（脏数据不能让供给变负）")
    void clampsWipRemainder() {
        DemandStub.lines.add(demand("SO-NET-003", 1L, FG_A, "5", LocalDate.of(2026, 12, 25)));
        workOrder(9_990_121L, FG_A, "RELEASED", "5", "4", "1");  // 余 0
        workOrder(9_990_122L, FG_A, "IN_PROGRESS", "10", "12", "0"); // 超报，余 -2 → 丢掉

        MrpResult result = mrpPlanService.netDemand(from, to);
        MrpLine fg = byId(result.getMakeLines()).get(FG_A);

        assertEquals(0, BigDecimal.ZERO.compareTo(fg.getWipQty()));
        assertEquals(0, new BigDecimal("5").compareTo(fg.getNetQty()));
    }

    @Test
    @DisplayName("供给大于毛需求：净需求 0，供给合计保留原值（页面要能看出超供）")
    void keepsSupplyWhenOverSupplied() {
        DemandStub.lines.add(demand("SO-NET-004", 1L, FG_A, "1", LocalDate.of(2026, 12, 23)));
        SupplyStub.stock.put(RAW1, new BigDecimal("100"));

        MrpResult result = mrpPlanService.netDemand(from, to);
        MrpLine raw1 = byId(result.getBuyLines()).get(RAW1);

        assertEquals(0, new BigDecimal("6").compareTo(raw1.getDemandQty()), "1 × 2 × 3");
        assertEquals(0, new BigDecimal("100").compareTo(raw1.getSupplyQty()));
        assertEquals(0, BigDecimal.ZERO.compareTo(raw1.getNetQty()), "净需求下限 0，不能出现负数");
        assertEquals(1, result.getSatisfiedCount());
    }

    @Test
    @DisplayName("库存未知：全部行净需求置 null（不能当 0 抵减，也不能用毛需求顶替）")
    void marksStockUnknown() {
        DemandStub.lines.add(demand("SO-NET-005", 1L, FG_A, "5", LocalDate.of(2026, 12, 25)));
        SupplyStub.stockUnknown = true;

        MrpResult result = mrpPlanService.netDemand(from, to);

        assertTrue(result.isStockUnknown());
        assertNull(byId(result.getMakeLines()).get(FG_A).getNetQty());
        assertNull(byId(result.getBuyLines()).get(RAW1).getNetQty());
        assertEquals("STOCK", byId(result.getBuyLines()).get(RAW1).getUnknownReason());
        assertEquals(4, result.getUnknownCount());
        assertEquals(0, result.getShortageCount());
    }

    @Test
    @DisplayName("在途未知：只影响采购件，自制件照常抵库存与在制")
    void marksInTransitUnknownOnlyForBuy() {
        DemandStub.lines.add(demand("SO-NET-006", 1L, FG_A, "10", LocalDate.of(2026, 12, 25)));
        SupplyStub.stock.put(FG_A, new BigDecimal("4"));
        SupplyStub.inTransitFails = true;
        workOrder(9_990_131L, FG_A, "RELEASED", "2", "0", "0");

        MrpResult result = mrpPlanService.netDemand(from, to);

        assertTrue(result.isInTransitUnknown());
        assertFalse(result.isStockUnknown());
        assertEquals(0, new BigDecimal("4").compareTo(byId(result.getMakeLines()).get(FG_A).getNetQty()),
                "自制件不受在途影响：10 - (4+2)");
        assertNull(byId(result.getBuyLines()).get(RAW1).getNetQty());
        assertEquals("IN_TRANSIT", byId(result.getBuyLines()).get(RAW1).getUnknownReason());
        assertEquals(2, result.getUnknownCount());
    }

    @Test
    @DisplayName("在途只按采购件查询：自制件 id 不能发给 ERP")
    void queriesInTransitForBuyLinesOnly() {
        DemandStub.lines.add(demand("SO-NET-007", 1L, FG_A, "3", LocalDate.of(2026, 12, 24)));

        mrpPlanService.netDemand(from, to);

        assertTrue(SupplyStub.inTransitCalls.contains(RAW1));
        assertFalse(SupplyStub.inTransitCalls.contains(FG_A), "自制件不应出现在在途查询里");
        assertFalse(SupplyStub.inTransitCalls.contains(SA), "半成品是自制件，不应查在途");
    }

    @Test
    @DisplayName("毛需求接口不受影响：netMode=false 且供给字段全空")
    void grossDemandUnchanged() {
        DemandStub.lines.add(demand("SO-NET-008", 1L, FG_A, "5", LocalDate.of(2026, 12, 25)));
        SupplyStub.stock.put(FG_A, new BigDecimal("99"));

        MrpResult result = mrpPlanService.salesDemand(from, to);
        MrpLine fg = byId(result.getMakeLines()).get(FG_A);

        assertFalse(result.isNetMode());
        assertNull(fg.getNetQty());
        assertNull(fg.getStockQty());
        assertEquals(0, new BigDecimal("5").compareTo(fg.getDemandQty()));
        assertTrue(SupplyStub.inTransitCalls.isEmpty(), "毛需求不该查在途");
    }

    // ---------------------------------------------------------------- 辅助

    private SalesDemandLine demand(String orderNo, Long itemId, Long materialId, String qty,
                                   LocalDate deliveryDate) {
        SalesDemandLine line = new SalesDemandLine();
        line.setOrderNo(orderNo);
        line.setItemId(itemId);
        line.setMaterialId(materialId);
        line.setMaterialCode("NT-" + materialId);
        line.setMaterialName("净需求测试物料");
        line.setUnit("件");
        line.setOpenQty(new BigDecimal(qty));
        line.setDeliveryDate(deliveryDate);
        return line;
    }

    private Map<Long, MrpLine> byId(List<MrpLine> lines) {
        return lines.stream().collect(Collectors.toMap(MrpLine::getMaterialId, Function.identity()));
    }

    private void workOrder(Long id, Long materialId, String status,
                           String plan, String produced, String scrap) {
        jdbc.update("INSERT INTO wo_order (id, tenant_id, doc_no, product_material_id, routing_id, plan_qty, "
                        + "produced_qty, scrap_qty, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?, 0, FALSE)",
                id, "WO-NET-" + id, materialId, RT_A,
                new BigDecimal(plan), new BigDecimal(produced), new BigDecimal(scrap), status);
    }

    private Long createBom(String code, Long productId, Long routingId, BomLineRequest... lines) {
        BomCreateRequest req = new BomCreateRequest();
        req.setCode(code);
        req.setBomVersion("1.0");
        req.setProductMaterialId(productId);
        req.setRoutingId(routingId);
        req.setBaseQty(BigDecimal.ONE);
        req.setItems(List.of(lines));
        Long id = bomService.create(req).getHeader().getId();
        bomService.publish(id);
        return id;
    }

    private BomLineRequest line(Long materialId, String qty, String lossRate) {
        BomLineRequest line = new BomLineRequest();
        line.setComponentMaterialId(materialId);
        line.setQtyPer(new BigDecimal(qty));
        line.setLossRate(new BigDecimal(lossRate));
        return line;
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

    private void insertMaterial(Long erpMaterialId, String code, String name, String unit) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "version, deleted) VALUES (?, 1, ?, ?, ?, ?, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name, unit);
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
        static boolean stockUnknown;
        static final Map<Long, BigDecimal> inTransit = new HashMap<>();
        static boolean inTransitFails;
        static final List<Long> inTransitCalls = new ArrayList<>();

        static void reset() {
            stock.clear();
            stockUnknown = false;
            inTransit.clear();
            inTransitFails = false;
            inTransitCalls.clear();
        }

        @Bean
        @Primary
        MaterialStockSummaryPort stubStockSummaryPort() {
            return ids -> {
                if (stockUnknown) {
                    return null;
                }
                Map<Long, BigDecimal> copy = new LinkedHashMap<>();
                for (Long id : ids) {
                    if (stock.containsKey(id)) {
                        copy.put(id, stock.get(id));
                    }
                }
                return copy;
            };
        }

        @Bean
        @Primary
        MaterialInTransitPort stubInTransitPort() {
            return ids -> {
                inTransitCalls.addAll(ids);
                if (inTransitFails) {
                    throw new IllegalStateException("ERP 在途查询超时（测试模拟）");
                }
                Map<Long, BigDecimal> copy = new LinkedHashMap<>();
                for (Long id : ids) {
                    if (inTransit.containsKey(id)) {
                        copy.put(id, inTransit.get(id));
                    }
                }
                return copy;
            };
        }
    }
}
