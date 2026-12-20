package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.execution.dto.RcpCell;
import com.yichen.mes.execution.dto.RcpUnassigned;
import com.yichen.mes.execution.dto.RcpView;
import com.yichen.mes.execution.service.RoughCutService;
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
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M26 粗能力（RCCP）：净需求 / 已落单未排程工单 → 资源组 × 日期的负荷。
 *
 * <p>夹具口径：
 * <ul>
 *   <li>日历 {@code '1111111'} + 480 分钟：<b>每天都算工作日</b>，否则「今天 + N 天」撞周末会让断言随机失败；</li>
 *   <li>所有日期相对 {@code LocalDate.now()}，硬编码会在跑测试那天之后失效；</li>
 *   <li>号段 9_995_*，勿与其它测试类复用（{@code MrpDatedInTransitTest} 用 9_994_*）。</li>
 * </ul>
 */
@Import({RoughCutCapacityTest.DemandStub.class, RoughCutCapacityTest.SupplyStub.class,
        RoughCutCapacityTest.DatedStub.class})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RoughCutCapacityTest extends PostgresIntegrationTest {

    private static final long CAL = 9_995_100L;
    private static final long ST_CNC = 9_995_101L;
    private static final long ST_CNC_DOWN = 9_995_102L;

    @Autowired
    private RoughCutService roughCutService;

    @Autowired
    private BomService bomService;

    private final LocalDate today = LocalDate.now();
    private final LocalDate from = LocalDate.now();
    private final LocalDate to = LocalDate.now().plusDays(13);

    /** 需求日：全部是工作日 */
    private final LocalDate due3 = LocalDate.now().plusDays(3);

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        DemandStub.reset();
        SupplyStub.reset();
        DatedStub.reset();
        clean();
        insertCalendar(CAL);
        insertStation(ST_CNC, "RCP-CNC-1", "CNC", "IDLE", 1);
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(1L);
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 1. 单日装完

    @Test
    @DisplayName("净需求 10 件 × 10 分钟 = 100 分钟，全落在需求日，不超载")
    void singleDemandFitsOneDay() {
        long routing = 9_995_110L;
        insertRouting(routing, "RCP-R1", 9_995_001L);
        insertOp(9_995_111L, routing, 10, "CNC", "10", true);
        insertMaterial(9_995_001L, "RCP-P1", "粗能力成品1", "0");
        insertMaterial(9_995_100L, "RCP-C1", "组件1", "0");
        createBom("RCP-B1", 9_995_001L, routing, component(9_995_100L, "1"));
        SupplyStub.stock.put(9_995_100L, new BigDecimal("10000"));
        demand(9_995_001L, "RCP-P1", due3, "10");

        RcpView view = roughCutService.load(from, to, false, false);

        RcpCell cell = cell(view, "CNC", due3);
        assertEquals(100L, cell.getLoadMinutes(), "10 件 × 10 分钟");
        assertEquals(480L, cell.getCapacityMinutes(), "全天 480 分钟");
        assertFalse(cell.getOverloaded());
        assertEquals(1, view.getSummary().getDemandCount());
        assertEquals(0, view.getSummary().getNoRoutingCount());
    }

    // ---------------------------------------------------------------- 2. 窗口外与逾期

    @Test
    @DisplayName("1000 分钟倒推穿出窗口：两格装 960，剩 40 分钟记「窗口外 + 已逾期」")
    void loadBeyondWindowIsCountedNotDropped() {
        long routing = 9_995_120L;
        insertRouting(routing, "RCP-R2", 9_995_002L);
        insertOp(9_995_121L, routing, 10, "CNC", "10", false);
        insertMaterial(9_995_002L, "RCP-P2", "粗能力成品2", "0");
        insertMaterial(9_995_100L, "RCP-C1", "组件1", "0");
        createBom("RCP-B2", 9_995_002L, routing, component(9_995_100L, "1"));
        SupplyStub.stock.put(9_995_100L, new BigDecimal("10000"));
        demand(9_995_002L, "RCP-P2", today.plusDays(1), "100");
        SupplyStub.stock.put(9_995_002L, BigDecimal.ZERO);

        RcpView view = roughCutService.load(today, today.plusDays(1), false, false);

        assertEquals(40L, view.getSummary().getOutOfWindowMinutes(), "1000 - 480 - 480");
        assertEquals(40L, view.getSummary().getOverdueMinutes(), "窗口外那段在昨天，已过开工日");
        assertEquals(1, view.getSummary().getOverdueDemandCount());
        assertEquals(2, view.getSummary().getCellCount(), "today 与明天两格，昨天不在窗口内");
    }

    // ---------------------------------------------------------------- 3. 跨需求叠加超载

    @Test
    @DisplayName("两张工单各 300 分钟压到同一天 → 600 分钟 > 480，格子超载（不能压成 100%）")
    void twoOrdersOnSameDayOverload() {
        long routing = 9_995_130L;
        insertRouting(routing, "RCP-R3", 9_995_003L);
        insertOp(9_995_131L, routing, 10, "CNC", "10", false);
        insertMaterial(9_995_003L, "RCP-P3", "粗能力成品3", "0");
        insertOrder(9_995_301L, "WO-RCP-301", routing, 9_995_003L, "30", "SCHEDULED", due3);
        insertOrder(9_995_302L, "WO-RCP-302", routing, 9_995_003L, "30", "SCHEDULED", due3);

        RcpView view = roughCutService.load(from, to, false, true);

        RcpCell cell = cell(view, "CNC", due3);
        assertEquals(600L, cell.getLoadMinutes(), "两单各 30 × 10");
        assertEquals(480L, cell.getCapacityMinutes());
        assertTrue(cell.getOverloaded(), "600 > 480");
        assertTrue(cell.getUtilization().compareTo(new BigDecimal("1.25")) == 0,
                "利用率必须能超过 100%，实际 " + cell.getUtilization());
        assertEquals(1, view.getSummary().getOverloadedCells());
        assertEquals(2, view.getSummary().getDemandCount());
    }

    // ---------------------------------------------------------------- 4. 同一单当日不超

    @Test
    @DisplayName("同一产品 3 道工序压同一天：本单当日被排到 480 就顺延，单内不会超 100%")
    void sameOrderNeverExceedsDailyCapacity() {
        long routing = 9_995_140L;
        insertRouting(routing, "RCP-R4", 9_995_004L);
        insertOp(9_995_141L, routing, 10, "CNC", "20", false);
        insertOp(9_995_142L, routing, 20, "CNC", "20", false);
        insertOp(9_995_143L, routing, 30, "CNC", "20", false);
        insertMaterial(9_995_004L, "RCP-P4", "粗能力成品4", "0");
        insertMaterial(9_995_100L, "RCP-C1", "组件1", "0");
        createBom("RCP-B4", 9_995_004L, routing, component(9_995_100L, "1"));
        SupplyStub.stock.put(9_995_100L, new BigDecimal("10000"));
        demand(9_995_004L, "RCP-P4", due3, "10");

        RcpView view = roughCutService.load(from, to, false, false);

        assertEquals(480L, cell(view, "CNC", due3).getLoadMinutes(), "三道工序 600 分钟里的前 480");
        assertEquals(120L, cell(view, "CNC", due3.minusDays(1)).getLoadMinutes(), "剩 120 顺延到前一天");
        assertEquals(0, view.getSummary().getOverloadedCells(), "单内叠加已被本单当日占用扣住");
    }

    // ---------------------------------------------------------------- 5. 已下达从今天正排

    @Test
    @DisplayName("已下达工单 500 分钟、交期就是今天 → 从今天正排跨到明天，计入「赶不上交期」")
    void releasedOrderSchedulesForwardAndFlagsLate() {
        long routing = 9_995_150L;
        insertRouting(routing, "RCP-R5", 9_995_005L);
        insertOp(9_995_151L, routing, 10, "CNC", "10", false);
        insertMaterial(9_995_005L, "RCP-P5", "粗能力成品5", "0");
        insertOrder(9_995_351L, "WO-RCP-351", routing, 9_995_005L, "50", "RELEASED", today);
        insertTask(9_995_451L, 9_995_351L, 9_995_151L, 10, "50", "PENDING");

        RcpView view = roughCutService.load(from, to, false, true);

        assertEquals(500L, view.getSummary().getTotalLoadMinutes(), "50 件 × 10 分钟");
        assertEquals(480L, cell(view, "CNC", today).getLoadMinutes(), "今天先排满");
        assertEquals(20L, cell(view, "CNC", today.plusDays(1)).getLoadMinutes(), "剩 20 排明天");
        assertEquals(1, view.getSummary().getLateOrderCount(), "明天才完 → 晚于交期");
        assertEquals(1, view.getSummary().getReleasedTaskCount());
    }

    // ---------------------------------------------------------------- 6. 已排程工序不重复计入

    @Test
    @DisplayName("APPLIED 方案已覆盖 seq10 → 粗能力只算没被覆盖的 seq20（按工序差集，不按工单）")
    void scheduledOperationsAreExcluded() {
        long routing = 9_995_160L;
        insertRouting(routing, "RCP-R6", 9_995_006L);
        insertOp(9_995_161L, routing, 10, "CNC", "10", false);
        insertOp(9_995_162L, routing, 20, "CNC", "20", false);
        insertMaterial(9_995_006L, "RCP-P6", "粗能力成品6", "0");
        insertOrder(9_995_361L, "WO-RCP-361", routing, 9_995_006L, "10", "SCHEDULED", due3);
        insertAppliedPlan(9_995_501L, 9_995_361L, 9_995_161L, 10);

        RcpView view = roughCutService.load(from, to, false, true);

        assertEquals(200L, view.getSummary().getTotalLoadMinutes(),
                "只剩 seq20 的 10 × 20；seq10 已被排程占掉，不能再算一次");
        assertEquals(1, view.getSummary().getUnscheduledOrderCount());
    }

    // ---------------------------------------------------------------- 7. 无工位类型

    @Test
    @DisplayName("工序没填工位类型 → 记 NO_STATION_TYPE，分钟数不能静默丢弃")
    void operationWithoutStationTypeIsReported() {
        long routing = 9_995_170L;
        insertRouting(routing, "RCP-R7", 9_995_007L);
        insertOp(9_995_171L, routing, 10, null, "10", false);
        insertMaterial(9_995_007L, "RCP-P7", "粗能力成品7", "0");
        insertMaterial(9_995_100L, "RCP-C1", "组件1", "0");
        createBom("RCP-B7", 9_995_007L, routing, component(9_995_100L, "1"));
        SupplyStub.stock.put(9_995_100L, new BigDecimal("10000"));
        demand(9_995_007L, "RCP-P7", due3, "10");

        RcpView view = roughCutService.load(from, to, false, false);

        assertEquals(0L, view.getSummary().getTotalLoadMinutes());
        assertEquals(1, view.getSummary().getUnassignedCount());
        assertEquals(100L, view.getSummary().getUnassignedMinutes());
        RcpUnassigned row = view.getUnassigned().get(0);
        assertEquals("NO_STATION_TYPE", row.getReason());
        assertEquals(10, row.getOperationSeq());
        assertEquals("工序未填工位类型", row.getReasonText());
    }

    // ---------------------------------------------------------------- 8. 类型没有可用工位

    @Test
    @DisplayName("工序要 WELD，但车间只有 CNC → NO_AVAILABLE_STATION（不是「负荷 0」）")
    void stationTypeWithoutStationIsReported() {
        long routing = 9_995_180L;
        insertRouting(routing, "RCP-R8", 9_995_008L);
        insertOp(9_995_181L, routing, 10, "WELD", "10", false);
        insertMaterial(9_995_008L, "RCP-P8", "粗能力成品8", "0");
        insertMaterial(9_995_100L, "RCP-C1", "组件1", "0");
        createBom("RCP-B8", 9_995_008L, routing, component(9_995_100L, "1"));
        SupplyStub.stock.put(9_995_100L, new BigDecimal("10000"));
        demand(9_995_008L, "RCP-P8", due3, "10");

        RcpView view = roughCutService.load(from, to, false, false);

        assertEquals(1, view.getSummary().getGroupCount(), "只有 CNC 一个资源组");
        assertEquals("NO_AVAILABLE_STATION", view.getUnassigned().get(0).getReason());
        assertEquals(0L, view.getSummary().getTotalLoadMinutes());
    }

    // ---------------------------------------------------------------- 9. 只看关键工序

    @Test
    @DisplayName("onlyKey=true 只算关键工序：600 → 100 分钟")
    void onlyKeyFiltersOperations() {
        long routing = 9_995_190L;
        insertRouting(routing, "RCP-R9", 9_995_009L);
        insertOp(9_995_191L, routing, 10, "CNC", "10", true);
        insertOp(9_995_192L, routing, 20, "CNC", "50", false);
        insertMaterial(9_995_009L, "RCP-P9", "粗能力成品9", "0");
        insertMaterial(9_995_100L, "RCP-C1", "组件1", "0");
        createBom("RCP-B9", 9_995_009L, routing, component(9_995_100L, "1"));
        SupplyStub.stock.put(9_995_100L, new BigDecimal("10000"));
        demand(9_995_009L, "RCP-P9", due3, "10");

        RcpView keyOnly = roughCutService.load(from, to, true, false);
        RcpView all = roughCutService.load(from, to, false, false);

        assertEquals(100L, keyOnly.getSummary().getTotalLoadMinutes(), "只剩关键工序 10 件 × 10");
        assertEquals(600L, all.getSummary().getTotalLoadMinutes(), "两道工序全算");
        assertEquals(0, keyOnly.getSummary().getUnassignedCount(), "被主动筛掉不算未定位");
    }

    // ---------------------------------------------------------------- 10. 只算净需求

    @Test
    @DisplayName("includeUnscheduled=false → 已落单工单不计入，格子照出但负荷为 0")
    void excludeUnscheduledOrders() {
        long routing = 9_995_195L;
        insertRouting(routing, "RCP-R10", 9_995_010L);
        insertOp(9_995_196L, routing, 10, "CNC", "10", false);
        insertMaterial(9_995_010L, "RCP-P10", "粗能力成品10", "0");
        insertOrder(9_995_395L, "WO-RCP-395", routing, 9_995_010L, "50", "SCHEDULED", due3);

        RcpView view = roughCutService.load(from, to, false, false);

        assertEquals(0, view.getSummary().getDemandCount());
        assertEquals(0L, view.getSummary().getTotalLoadMinutes());
        assertTrue(view.getSummary().getCellCount() > 0, "没有负荷也要出格子，否则页面看着像「没这组」");
    }

    // ---------------------------------------------------------------- 11. 参数

    @Test
    @DisplayName("查询跨度超过 62 天 → 10001")
    void tooLongRangeRejected() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> roughCutService.load(today, today.plusDays(63), false, null));
        assertEquals(10001, ex.getCode());
    }

    // ---------------------------------------------------------------- 辅助

    private RcpCell cell(RcpView view, String type, LocalDate date) {
        return view.getCells().stream()
                .filter(c -> type.equals(c.getStationType()) && date.equals(c.getDate()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有格子：" + type + "@" + date
                        + "，实际 " + view.getCells().stream()
                        .map(c -> c.getStationType() + "@" + c.getDate()).toList()));
    }

    private void demand(Long materialId, String code, LocalDate deliveryDate, String qty) {
        SalesDemandLine line = new SalesDemandLine();
        line.setOrderNo("SO-RCP-" + code + "-" + deliveryDate);
        line.setItemId(materialId);
        line.setMaterialId(materialId);
        line.setMaterialCode(code);
        line.setMaterialName("粗能力物料");
        line.setUnit("件");
        line.setOpenQty(new BigDecimal(qty));
        line.setDeliveryDate(deliveryDate);
        DemandStub.lines.add(line);
    }

    private void insertCalendar(long id) {
        jdbc.update("INSERT INTO base_calendar (id, tenant_id, code, name, work_days, day_start, day_minutes, "
                + "is_default, status, version, deleted) VALUES (?, 1, ?, ?, '1111111', '08:00', 480, FALSE, "
                + "'ENABLED', 0, FALSE)", id, "CAL" + id, "全周班");
    }

    private void insertStation(long id, String code, String stationType, String status, int capacity) {
        jdbc.update("INSERT INTO base_station (id, tenant_id, line_id, code, name, station_type, is_key_station, "
                        + "status, calendar_id, capacity, version, deleted) VALUES (?, 1, 1, ?, ?, ?, FALSE, ?, ?, ?, 0, FALSE)",
                id, code, code, stationType, status, CAL, capacity);
    }

    private void insertRouting(long id, String code, long productId) {
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, '1.0', ?, 'ACTIVE', 0, FALSE)",
                id, "RT" + id, code, code, productId);
    }

    private void insertOp(long id, long routingId, int seq, String stationType, String stdMinutes, boolean key) {
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, station_type, "
                        + "std_minutes, is_key_operation, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?, ?, 'ENABLED', 0, FALSE)",
                id, "OP" + id, routingId, seq, "OP" + seq, "工序" + seq, stationType,
                new BigDecimal(stdMinutes), key);
    }

    private void insertOrder(long id, String docNo, long routingId, Long productMaterialId, String planQty,
                             String status, LocalDate due) {
        jdbc.update("INSERT INTO wo_order (id, tenant_id, doc_no, routing_id, product_material_id, plan_qty, "
                        + "produced_qty, scrap_qty, status, due_time, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, ?, 0, 0, ?, ?, 0, FALSE)",
                id, docNo, routingId, productMaterialId, new BigDecimal(planQty), status,
                due == null ? null : Timestamp.valueOf(due.atTime(17, 0)));
    }

    private void insertTask(long id, long orderId, long operationId, int seq, String planQty, String status) {
        jdbc.update("INSERT INTO wo_operation_task (id, tenant_id, work_order_id, operation_id, seq, plan_qty, "
                        + "qualified_qty, scrap_qty, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, ?, 0, 0, ?, 0, FALSE)",
                id, orderId, operationId, seq, new BigDecimal(planQty), status);
    }

    private void insertAppliedPlan(long planId, long orderId, long operationId, int seq) {
        jdbc.update("INSERT INTO wo_schedule_plan (id, tenant_id, doc_no, anchor_time, plan_status, order_count, "
                + "item_count, direction, version) VALUES (?, 1, ?, now(), 'APPLIED', 1, 1, 'FORWARD', 0)",
                planId, "SP" + planId);
        jdbc.update("INSERT INTO wo_schedule_plan_item (id, tenant_id, plan_id, work_order_id, seq, operation_id, "
                        + "item_status, version) VALUES (?, 1, ?, ?, ?, ?, 'SCHEDULED', 0)",
                planId + 1, planId, orderId, seq, operationId);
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

    private BomLineRequest component(Long materialId, String qty) {
        BomLineRequest line = new BomLineRequest();
        line.setComponentMaterialId(materialId);
        line.setQtyPer(new BigDecimal(qty));
        line.setLossRate(BigDecimal.ZERO);
        return line;
    }

    private void insertMaterial(Long erpMaterialId, String code, String name, String safetyStock) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "purchase_price, safety_stock, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, '件', 1, ?, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name, new BigDecimal(safetyStock));
    }

    private void clean() {
        jdbc.update("DELETE FROM wo_schedule_plan_item WHERE plan_id BETWEEN 999500000 AND 999599999");
        jdbc.update("DELETE FROM wo_schedule_plan WHERE id BETWEEN 999500000 AND 999599999");
        jdbc.update("DELETE FROM wo_operation_task WHERE work_order_id BETWEEN 999500000 AND 999599999");
        jdbc.update("DELETE FROM wo_order WHERE id BETWEEN 999500000 AND 999599999");
        jdbc.update("DELETE FROM base_operation WHERE routing_id BETWEEN 999500000 AND 999599999");
        jdbc.update("DELETE FROM base_routing WHERE id BETWEEN 999500000 AND 999599999");
        jdbc.update("DELETE FROM base_station WHERE id BETWEEN 999500000 AND 999599999");
        jdbc.update("DELETE FROM base_calendar WHERE id BETWEEN 999500000 AND 999599999");
        jdbc.update("DELETE FROM base_bom_line WHERE bom_id IN (SELECT id FROM base_bom WHERE code LIKE 'RCP-B%')");
        jdbc.update("DELETE FROM base_bom WHERE code LIKE 'RCP-B%'");
        jdbc.update("DELETE FROM md_material WHERE erp_material_id BETWEEN 999500000 AND 999599999");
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

        /** 现库存：缺省 0（回 0 而不是不回，避免净需求被判「库存未知」） */
        static final Map<Long, BigDecimal> stock = new HashMap<>();

        static final Map<Long, BigDecimal> transit = new HashMap<>();

        static void reset() {
            stock.clear();
            transit.clear();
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

        @Bean
        @Primary
        MaterialInTransitPort stubInTransitPort() {
            return ids -> {
                Map<Long, BigDecimal> copy = new LinkedHashMap<>();
                for (Long id : ids) {
                    if (transit.containsKey(id)) {
                        copy.put(id, transit.get(id));
                    }
                }
                return copy;
            };
        }
    }

    @TestConfiguration
    static class DatedStub {

        static void reset() {
            // 本测试不造分档在途，恒返回空
        }

        @Bean
        @Primary
        MaterialInTransitDatedPort stubDatedPort() {
            return ids -> List.<MaterialInTransitDatedPort.InTransitBucket>of();
        }
    }
}
