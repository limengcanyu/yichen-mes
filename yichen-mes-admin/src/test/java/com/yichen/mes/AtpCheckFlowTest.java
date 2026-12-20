package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.execution.dto.AtpCheckLine;
import com.yichen.mes.execution.dto.AtpCheckRequest;
import com.yichen.mes.execution.dto.AtpCheckResult;
import com.yichen.mes.execution.dto.AtpLineResult;
import com.yichen.mes.execution.dto.CtpMaterial;
import com.yichen.mes.execution.service.AtpCheckService;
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
 * M27 交期承诺：ATP 投影 + CTP 有限产能正排。
 *
 * <p>夹具三条口径（与 M26 {@code RoughCutCapacityTest} 一致，改动前对照着看）：
 * <ul>
 *   <li>日历 {@code '1111111'} + 480 分钟：每天都算工作日，否则「今天 + N 天」撞周末随机失败；</li>
 *   <li>所有日期相对 {@code LocalDate.now()}；</li>
 *   <li>号段 9_996_*（9_995_* 是 RCCP 的，别复用）。</li>
 * </ul>
 *
 * <p>CTP 的工时 = 数量 × 工序标准工时，向上取整；产能 = 单工位日历分钟 × capacity。
 * 因此「100 件 × 10 分钟 = 1000 分钟」要占 3 天（480 + 480 + 40）。
 */
@Import({AtpCheckFlowTest.DemandStub.class, AtpCheckFlowTest.SupplyStub.class,
        AtpCheckFlowTest.DatedStub.class})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AtpCheckFlowTest extends PostgresIntegrationTest {

    private static final long CAL = 9_996_100L;
    private static final long ST_CNC = 9_996_101L;

    /** 产品 / 子件：跨用例复用，每次 clean 后重建 */
    private static final long P = 9_996_001L;
    private static final long C = 9_996_002L;

    @Autowired
    private AtpCheckService atpCheckService;

    @Autowired
    private BomService bomService;

    private final LocalDate today = LocalDate.now();

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        DemandStub.reset();
        SupplyStub.reset();
        DatedStub.reset();
        clean();
        insertCalendar(CAL);
        insertStation(ST_CNC, "ATP-CNC-1", "CNC", "IDLE", 1);
        insertMaterial(P, "ATP-P1", "承诺成品", "0", 0);
        insertMaterial(C, "ATP-C1", "承诺组件", "0", 3);
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(1L);
        TenantContext.clear();
    }

    // ================================================================ 参数校验

    @Test
    @DisplayName("空行被拒")
    void rejectEmptyLines() {
        AtpCheckRequest req = new AtpCheckRequest();
        BusinessException ex = assertThrows(BusinessException.class, () -> atpCheckService.check(req));
        assertTrue(ex.getMessage().contains("至少"), ex.getMessage());
    }

    @Test
    @DisplayName("超过 20 行被拒")
    void rejectTooManyLines() {
        AtpCheckRequest req = new AtpCheckRequest();
        for (int i = 0; i < 21; i++) {
            req.getLines().add(line(P, "1", today.plusDays(1)));
        }
        BusinessException ex = assertThrows(BusinessException.class, () -> atpCheckService.check(req));
        assertTrue(ex.getMessage().contains("最多"), ex.getMessage());
    }

    @Test
    @DisplayName("mode 非法被拒")
    void rejectBadMode() {
        AtpCheckRequest req = new AtpCheckRequest();
        req.setMode("SOMETIME");
        req.getLines().add(line(P, "1", today.plusDays(1)));
        assertThrows(BusinessException.class, () -> atpCheckService.check(req));
    }

    // ================================================================ ATP

    @Test
    @DisplayName("现有量就够：按期可承诺，绑定原因是期望日")
    void onHandEnough() {
        SupplyStub.stock.put(P, new BigDecimal("100"));

        AtpLineResult r = one("ATP_ONLY", line(P, "30", today.plusDays(3)));

        assertTrue(r.isFeasible());
        assertTrue(r.isOnTime());
        assertEquals("DUE_DATE_OK", r.getBinding());
        assertEquals(today, r.getPromiseDate());
        assertEquals(0, r.getAtp().getOnHand().compareTo(new BigDecimal("100")));
        assertTrue(r.getBindingDetail().contains("已可满足"), r.getBindingDetail());
    }

    @Test
    @DisplayName("单笔在途 5 天后到货、期望日在 10 天后：承诺日 = 到货日，仍按期")
    void inTransitArrivesBeforeRequest() {
        LocalDate arrive = today.plusDays(5);
        DatedStub.buckets.add(bucket(P, arrive, "100"));

        AtpLineResult r = one("ATP_ONLY", line(P, "30", today.plusDays(10)));

        assertTrue(r.isFeasible());
        assertTrue(r.isOnTime());
        assertEquals(arrive, r.getPromiseDate());
        assertEquals("DUE_DATE_OK", r.getBinding());
    }

    @Test
    @DisplayName("在途晚于期望日：可承诺但延期，绑定原因是库存")
    void inTransitLaterThanRequest() {
        LocalDate arrive = today.plusDays(5);
        DatedStub.buckets.add(bucket(P, arrive, "100"));

        AtpLineResult r = one("ATP_ONLY", line(P, "30", today.plusDays(2)));

        assertTrue(r.isFeasible());
        assertFalse(r.isOnTime());
        assertEquals(arrive, r.getPromiseDate());
        assertEquals("STOCK", r.getBinding());
        assertTrue(r.getBindingDetail().contains("靠新增供给补齐"), r.getBindingDetail());
    }

    @Test
    @DisplayName("已承诺销售行不能透支：第 5 天的 30 件把承诺日推到第 8 天")
    void committedSalesLinePushesPromise() {
        DatedStub.buckets.add(bucket(P, today.plusDays(2), "40"));
        DatedStub.buckets.add(bucket(P, today.plusDays(8), "40"));
        DemandStub.lines.add(sales(9_996_301L, P, today.plusDays(5), "30"));

        AtpLineResult r = one("ATP_ONLY", line(P, "50", today.plusDays(1)));

        assertTrue(r.isFeasible());
        assertEquals(today.plusDays(8), r.getPromiseDate());
        // 最深缺口出现在第 5–7 天：40 − 30 − 50 = −40
        assertEquals(0, r.getAtp().getProjection().stream()
                .filter(p -> p.getDate().equals(today.plusDays(5)))
                .findFirst().orElseThrow().getBalance().compareTo(new BigDecimal("-40")));
    }

    @Test
    @DisplayName("excludeSalesItemId 把自己那行排除后，同一物料就能按期承诺")
    void excludeOwnSalesLine() {
        LocalDate arrive = today.plusDays(2);
        DatedStub.buckets.add(bucket(P, arrive, "50"));
        DemandStub.lines.add(sales(9_996_302L, P, today.plusDays(5), "30"));

        AtpLineResult withSelf = one("ATP_ONLY", line(P, "40", today.plusDays(1)));
        assertFalse(withSelf.isFeasible(), "50 − 30 − 40 在第 5 天变负，窗口内无新供给");
        assertEquals("BEYOND_HORIZON", withSelf.getBinding());

        AtpCheckRequest req = request("ATP_ONLY", line(P, "40", today.plusDays(1)));
        req.setExcludeSalesItemId(9_996_302L);
        AtpLineResult without = atpCheckService.check(req).getLines().get(0);

        assertTrue(without.isFeasible());
        assertEquals(arrive, without.getPromiseDate());
    }

    @Test
    @DisplayName("没有交期的在途只点名、不参与承诺")
    void undatedInTransitIsListedNotCommitted() {
        DatedStub.buckets.add(bucket(P, null, "100"));

        AtpLineResult r = one("ATP_ONLY", line(P, "30", today.plusDays(3)));

        assertFalse(r.isFeasible(), "无日期供给不能变成假承诺");
        assertEquals("BEYOND_HORIZON", r.getBinding());
        assertEquals(1, r.getUndatedSupply().size());
        assertEquals("PURCHASE_IN_TRANSIT", r.getUndatedSupply().get(0).getSource());
        assertEquals(0, r.getAtp().getUndatedSupplyQty().compareTo(new BigDecimal("100")));
    }

    @Test
    @DisplayName("未结工单余量按交期供货；没有交期的工单单列")
    void workOrderRemainderAsSupply() {
        long routing = 9_996_110L;
        insertRouting(routing, "ATP-R1", P);
        insertOrder(9_996_201L, "WO-ATP-1", routing, P, "100", "RELEASED", today.plusDays(3));
        insertOrder(9_996_202L, "WO-ATP-2", routing, P, "80", "RELEASED", null);
        jdbc.update("UPDATE wo_order SET produced_qty = 40 WHERE id = 996201");

        AtpLineResult r = one("ATP_ONLY", line(P, "50", today.plusDays(4)));

        assertTrue(r.isFeasible());
        assertEquals(today.plusDays(3), r.getPromiseDate());
        // 100 − 40 = 60 有交期；80 无交期 → 只点名
        assertEquals(1, r.getUndatedSupply().size());
        assertEquals("WORK_ORDER", r.getUndatedSupply().get(0).getSource());
        assertEquals("WO-ATP-2", r.getUndatedSupply().get(0).getDocNo());
    }

    // ================================================================ CTP

    @Test
    @DisplayName("ATP_ONLY：没有 BOM / 没有供给就明确给不出，不编日期")
    void atpOnlyGivesNothing() {
        AtpLineResult r = one("ATP_ONLY", line(P, "30", today.plusDays(3)));

        assertFalse(r.isFeasible());
        assertNull(r.getPromiseDate());
        assertNull(r.getCtp());
        assertEquals("BEYOND_HORIZON", r.getBinding());
    }

    @Test
    @DisplayName("CTP 被材料拖住：子件第 5 天到货 → 材料齐套日 5，产能当天装完")
    void ctpBoundByMaterial() {
        long routing = 9_996_120L;
        insertRouting(routing, "ATP-R2", P);
        insertOp(9_996_121L, routing, 10, "CNC", "10");
        createBom("ATP-B1", P, routing, component(C, "1"));
        LocalDate arrive = today.plusDays(5);
        DatedStub.buckets.add(bucket(C, arrive, "100"));

        AtpLineResult r = one("AUTO", line(P, "30", today.plusDays(2)));

        assertNotNull(r.getCtp(), r.getNotes().toString());
        assertTrue(r.isFeasible());
        assertEquals("MATERIAL", r.getBinding());
        assertEquals(arrive, r.getCtp().getMaterialReadyDate());
        assertEquals(arrive, r.getPromiseDate(), "30 件 × 10 分钟 = 300 < 480，当天装完");
        assertEquals(1, r.getCtp().getMaterials().size());
        CtpMaterial m = r.getCtp().getMaterials().get(0);
        assertEquals(C, m.getComponentMaterialId());
        assertEquals(0, m.getRequiredQty().compareTo(new BigDecimal("30")));
        assertEquals(arrive, m.getReadyDate());
        assertEquals("IN_TRANSIT", m.getSource());
        assertTrue(r.getBindingDetail().contains("材料齐套日"), r.getBindingDetail());
    }

    @Test
    @DisplayName("CTP 被产能拖住：材料今天齐、1000 分钟要占 3 天")
    void ctpBoundByCapacity() {
        long routing = 9_996_130L;
        insertRouting(routing, "ATP-R3", P);
        insertOp(9_996_131L, routing, 10, "CNC", "10");
        createBom("ATP-B2", P, routing, component(C, "1"));
        SupplyStub.stock.put(C, new BigDecimal("1000"));

        AtpLineResult r = one("AUTO", line(P, "100", today.plusDays(1)));

        assertNotNull(r.getCtp(), r.getNotes().toString());
        assertTrue(r.isFeasible());
        assertEquals("CAPACITY", r.getBinding());
        assertEquals(today, r.getCtp().getMaterialReadyDate());
        assertEquals(today.plusDays(2), r.getPromiseDate(), "480 + 480 + 40");
        assertEquals(1, r.getCtp().getSteps().size());
        assertEquals(3, r.getCtp().getSteps().get(0).getSlices().size());
        assertEquals(480L, r.getCtp().getSteps().get(0).getSlices().get(0).getMinutes());
        assertEquals(40L, r.getCtp().getSteps().get(0).getSlices().get(2).getMinutes());
    }

    @Test
    @DisplayName("工序没填资源组：进 unassigned，不给假日期")
    void operationWithoutStationType() {
        long routing = 9_996_140L;
        insertRouting(routing, "ATP-R4", P);
        insertOp(9_996_141L, routing, 10, null, "10");
        createBom("ATP-B3", P, routing, component(C, "1"));
        SupplyStub.stock.put(C, new BigDecimal("1000"));

        AtpLineResult r = one("AUTO", line(P, "30", today.plusDays(1)));

        assertNotNull(r.getCtp());
        assertFalse(r.isFeasible());
        assertEquals(1, r.getCtp().getUnassigned().size());
        assertEquals("NO_STATION_TYPE", r.getCtp().getUnassigned().get(0).getReason());
        assertEquals("CAPACITY", r.getBinding());
    }

    @Test
    @DisplayName("子件窗口内没有任何供给：整单判不可行，并点名材料")
    void componentWithoutAnySupply() {
        long routing = 9_996_150L;
        insertRouting(routing, "ATP-R5", P);
        insertOp(9_996_151L, routing, 10, "CNC", "10");
        createBom("ATP-B4", P, routing, component(C, "1"));

        AtpLineResult r = one("AUTO", line(P, "30", today.plusDays(1)));

        assertNotNull(r.getCtp());
        assertFalse(r.isFeasible());
        assertNull(r.getCtp().getPromiseDate());
        assertEquals("MATERIAL", r.getBinding());
        assertTrue(r.getCtp().getMaterials().get(0).isUnreliable());
        assertEquals("NONE", r.getCtp().getMaterials().get(0).getSource());
        assertTrue(r.getMaterialWarnings().stream().anyMatch(w -> w.contains("ATP-C1")),
                r.getMaterialWarnings().toString());
    }

    @Test
    @DisplayName("CTP_ONLY 不吃 ATP 短路：现有量够也要按产能推一遍")
    void ctpOnlyIgnoresAtpShortCircuit() {
        long routing = 9_996_160L;
        insertRouting(routing, "ATP-R6", P);
        insertOp(9_996_161L, routing, 10, "CNC", "10");
        createBom("ATP-B5", P, routing, component(C, "1"));
        SupplyStub.stock.put(P, new BigDecimal("100"));
        SupplyStub.stock.put(C, new BigDecimal("100"));

        AtpLineResult auto = one("AUTO", line(P, "30", today.plusDays(3)));
        assertEquals("DUE_DATE_OK", auto.getBinding());
        assertNull(auto.getCtp(), "AUTO 下 ATP 达标就不该再算产能");

        AtpLineResult forced = one("CTP_ONLY", line(P, "30", today.plusDays(3)));
        assertNotNull(forced.getCtp());
        assertEquals("CAPACITY", forced.getBinding());
        assertEquals(today, forced.getCtp().getMaterialReadyDate());
    }

    @Test
    @DisplayName("材料不齐时连齐套日都不给，避免被读成「今天齐套」")
    void infeasibleMaterialGivesNoReadyDate() {
        long routing = 9_996_170L;
        insertRouting(routing, "ATP-R7", P);
        insertOp(9_996_171L, routing, 10, "CNC", "10");
        createBom("ATP-B6", P, routing, component(C, "1"));

        AtpLineResult r = one("AUTO", line(P, "30", today.plusDays(1)));

        assertFalse(r.isFeasible());
        assertNull(r.getCtp().getMaterialReadyDate());
        assertNull(r.getCtp().getPromiseDate());
    }

    @Test
    @DisplayName("多行一起查：各行独立评估，互不占量")
    void multipleLinesIndependent() {
        SupplyStub.stock.put(P, new BigDecimal("50"));

        AtpCheckResult result = atpCheckService.check(request("ATP_ONLY",
                line(P, "40", today.plusDays(1)), line(P, "40", today.plusDays(1))));

        assertEquals(2, result.getLines().size());
        assertEquals("ATP_ONLY", result.getMode());
        assertTrue(result.getLines().stream().allMatch(AtpLineResult::isFeasible),
                "两行都按「现有 50 − 自己 40」评估，互不扣减");
    }

    // ================================================================ 辅助

    private static AtpCheckLine line(Long materialId, String qty, LocalDate requestDate) {
        AtpCheckLine l = new AtpCheckLine();
        l.setMaterialId(materialId);
        l.setQty(new BigDecimal(qty));
        l.setRequestDate(requestDate);
        return l;
    }

    private static AtpCheckRequest request(String mode, AtpCheckLine... lines) {
        AtpCheckRequest req = new AtpCheckRequest();
        req.setMode(mode);
        req.getLines().addAll(List.of(lines));
        return req;
    }

    private AtpLineResult one(String mode, AtpCheckLine line) {
        return atpCheckService.check(request(mode, line)).getLines().get(0);
    }

    private static MaterialInTransitDatedPort.InTransitBucket bucket(Long materialId, LocalDate due, String qty) {
        return new MaterialInTransitDatedPort.InTransitBucket(materialId, due, new BigDecimal(qty));
    }

    private static SalesDemandLine sales(Long itemId, Long materialId, LocalDate delivery, String qty) {
        SalesDemandLine line = new SalesDemandLine();
        line.setOrderNo("SO-ATP-" + itemId);
        line.setItemId(itemId);
        line.setMaterialId(materialId);
        line.setMaterialCode("ATP-P1");
        line.setMaterialName("承诺成品");
        line.setUnit("件");
        line.setOpenQty(new BigDecimal(qty));
        line.setDeliveryDate(delivery);
        return line;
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

    /** stationType 传 null 用来模拟「工序没维护资源组」 */
    private void insertOp(long id, long routingId, int seq, String stationType, String stdMinutes) {
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, station_type, "
                        + "std_minutes, is_key_operation, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, ?, ?, CAST(? AS VARCHAR), ?, FALSE, 'ENABLED', 0, FALSE)",
                id, "OP" + id, routingId, seq, "OP" + seq, "工序" + seq, stationType,
                new BigDecimal(stdMinutes));
    }

    private void insertOrder(long id, String docNo, long routingId, Long productMaterialId, String planQty,
                             String status, LocalDate due) {
        jdbc.update("INSERT INTO wo_order (id, tenant_id, doc_no, routing_id, product_material_id, plan_qty, "
                        + "produced_qty, scrap_qty, status, due_time, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, ?, 0, 0, ?, CAST(? AS TIMESTAMP), 0, FALSE)",
                id, docNo, routingId, productMaterialId, new BigDecimal(planQty), status,
                due == null ? null : Timestamp.valueOf(due.atTime(17, 0)));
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

    private void insertMaterial(Long erpMaterialId, String code, String name, String safetyStock, int leadTimeDays) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "purchase_price, safety_stock, lead_time_days, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, '件', 1, ?, ?, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name, new BigDecimal(safetyStock), leadTimeDays);
    }

    private void clean() {
        jdbc.update("DELETE FROM wo_order WHERE id BETWEEN 999600000 AND 999699999");
        jdbc.update("DELETE FROM base_operation WHERE routing_id BETWEEN 999600000 AND 999699999");
        jdbc.update("DELETE FROM base_routing WHERE id BETWEEN 999600000 AND 999699999");
        jdbc.update("DELETE FROM base_station WHERE id BETWEEN 999600000 AND 999699999");
        jdbc.update("DELETE FROM base_calendar WHERE id BETWEEN 999600000 AND 999699999");
        jdbc.update("DELETE FROM base_bom_line WHERE bom_id IN (SELECT id FROM base_bom WHERE code LIKE 'ATP-B%')");
        jdbc.update("DELETE FROM base_bom WHERE code LIKE 'ATP-B%'");
        jdbc.update("DELETE FROM md_material WHERE erp_material_id BETWEEN 999600000 AND 999699999");
    }

    // ---------------------------------------------------------------- stub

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

        /** 现库存：缺省 0（回 0 而不是不回，避免被判「库存未知」） */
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

        @Bean
        @Primary
        MaterialInTransitPort stubInTransitPort() {
            return ids -> new LinkedHashMap<>();
        }
    }

    @TestConfiguration
    static class DatedStub {

        static final List<MaterialInTransitDatedPort.InTransitBucket> buckets = new ArrayList<>();

        static void reset() {
            buckets.clear();
        }

        @Bean
        @Primary
        MaterialInTransitDatedPort stubDatedPort() {
            return ids -> new ArrayList<>(buckets);
        }
    }
}
