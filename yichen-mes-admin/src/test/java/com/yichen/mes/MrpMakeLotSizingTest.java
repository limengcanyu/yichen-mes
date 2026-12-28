package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.execution.dto.MrpLine;
import com.yichen.mes.execution.dto.MrpReleaseRequest;
import com.yichen.mes.execution.dto.MrpReleaseResult;
import com.yichen.mes.execution.dto.MrpResult;
import com.yichen.mes.execution.procurement.PurchaseRequisitionPort;
import com.yichen.mes.execution.procurement.RequisitionPushCommand;
import com.yichen.mes.execution.procurement.RequisitionPushResult;
import com.yichen.mes.execution.service.MrpPlanService;
import com.yichen.mes.execution.service.MrpReleaseService;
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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M117：MRP 自制件生产批量取整（最小生产量 + 生产舍入倍数，镜像 ERP {@code base_material} M117 V97）。
 *
 * <p>与 M115 采购侧同构，但有四处不同，本类逐条锁死：
 * <ol>
 *   <li><b>两套字段不复用</b>：自有 BOM 的物料会从采购件切成自制件，同一物料采购起订 500、生产最小 20
 *       是正常配置；共用一个字段就会互相污染。</li>
 *   <li><b>顺序同采购</b>：先按舍入倍数向上取整、再抬到最小生产量。反序会把「需求 37、最小 60、舍入 10」
 *       算成 70（产线要多干 10 件纯属浪费）。</li>
 *   <li><b>只影响自制件</b>：采购行读的是 {@code min_order_qty/order_multiple}，一个字段都不看生产两参。</li>
 *   <li><b>消耗侧同口径</b>：{'lotSizingQty'} 在落单时变成工单 {@code plan_qty}，净需求仍原样留在明细上。</li>
 * </ol>
 *
 * <p>夹具（号段 9_994_*，勿与其它测试类复用）：
 * <pre>
 * MK-FG(成品, BOM + 路线, 自制) ── MK-COMP(采购)   用量 2
 * MK-BUY(采购, 无 BOM)                              直接造采购需求
 * </pre>
 */
@Import({MrpMakeLotSizingTest.DemandStub.class, MrpMakeLotSizingTest.SupplyStub.class,
        MrpMakeLotSizingTest.PortStub.class})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MrpMakeLotSizingTest extends PostgresIntegrationTest {

    private static final Long FG = 9_994_001L;
    private static final Long COMP = 9_994_002L;
    private static final Long BUY = 9_994_003L;
    private static final Long ROUTING = 9_994_010L;

    private static final LocalDate NEAR = LocalDate.now().plusDays(3);

    @Autowired
    private MrpPlanService mrpPlanService;

    @Autowired
    private MrpReleaseService mrpReleaseService;

    @Autowired
    private BomService bomService;

    private final LocalDate from = LocalDate.now();

    private final LocalDate to = LocalDate.now().plusDays(60);

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        DemandStub.reset();
        SupplyStub.reset();
        PortStub.reset();

        insertMaterial(FG, "MK-FG", "生产批量成品");
        insertMaterial(COMP, "MK-COMP", "生产批量组件");
        insertMaterial(BUY, "MK-BUY", "生产批量直购件");
        insertRouting(ROUTING, "RT-MK", FG);
        createBom("BOM-MK-FG", FG, ROUTING, line(COMP, "2"));
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(1L);
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 取整算法

    @Test
    @DisplayName("T1 生产两参未设置：自制建议量 = 净需求，回显 null，采购两参不参与")
    void noMakeParamsKeepsNetQty() {
        demand(FG, "37", NEAR);
        // 采购两参置了，自制件不能读它们
        setBuyLot(FG, "500", "300");

        MrpLine row = makeLine(FG);

        assertEquals(0, new BigDecimal("37").compareTo(row.getNetQty()), "净需求不变");
        assertEquals(0, new BigDecimal("37").compareTo(row.getLotSizingQty()), "未设置时建议量 = 净需求");
        assertFalse(Boolean.TRUE.equals(row.getLotSizeRounded()));
        assertEquals(0, row.getLotExcessQty().signum());
        assertNull(row.getMinProductionQty(), "未设置回 null，页面显示「—」而不是「最小 0」");
        assertNull(row.getProductionRounding());
    }

    @Test
    @DisplayName("T2 只有生产舍入倍数（37 / 舍入 10）：建议 40，多产 3")
    void roundingRoundsUp() {
        demand(FG, "37", NEAR);
        setMakeLot(FG, "0", "10");

        MrpLine row = makeLine(FG);

        assertEquals(0, new BigDecimal("37").compareTo(row.getNetQty()), "净需求仍是缺口事实");
        assertEquals(0, new BigDecimal("40").compareTo(row.getLotSizingQty()));
        assertEquals(0, new BigDecimal("3").compareTo(row.getLotExcessQty()));
        assertTrue(row.getLotSizeRounded());
        assertNull(row.getMinProductionQty(), "最小生产量未设置不去显");
        assertEquals(0, new BigDecimal("10").compareTo(row.getProductionRounding()));
    }

    @Test
    @DisplayName("T3 只有最小生产量（37 / 最小 60）：建议 60，多产 23")
    void minProductionRaises() {
        demand(FG, "37", NEAR);
        setMakeLot(FG, "60", "0");

        MrpLine row = makeLine(FG);

        assertEquals(0, new BigDecimal("60").compareTo(row.getLotSizingQty()));
        assertEquals(0, new BigDecimal("23").compareTo(row.getLotExcessQty()));
        assertEquals(0, new BigDecimal("60").compareTo(row.getMinProductionQty()));
        assertNull(row.getProductionRounding());
    }

    @Test
    @DisplayName("T4 两者都有（37 / 最小 65 / 舍入 10）：先舍入得 40 再抬到 65；反序会得 70")
    void roundingFirstThenMinProduction() {
        demand(FG, "37", NEAR);
        // 最小生产量刻意取 65（不是 10 的倍数）：若夹具用 60，正序反序都得 60，这条断言就没有区分力
        setMakeLot(FG, "65", "10");

        MrpLine row = makeLine(FG);

        assertEquals(0, new BigDecimal("65").compareTo(row.getLotSizingQty()),
                "先 ceil(37/10)*10 = 40，再抬到最小 65；若先抬 65 再舍入会得 70");
        assertEquals(0, new BigDecimal("10").compareTo(row.getProductionRounding()));
    }

    @Test
    @DisplayName("T5 舍入倍数大于最小生产量（37 / 最小 20 / 舍入 50）：舍入为准，得 50")
    void roundingCoversMinProduction() {
        demand(FG, "37", NEAR);
        setMakeLot(FG, "20", "50");

        MrpLine row = makeLine(FG);

        assertEquals(0, new BigDecimal("50").compareTo(row.getLotSizingQty()));
        assertTrue(row.getLotExcessQty().signum() > 0);
    }

    @Test
    @DisplayName("T6 需求正好是舍入整数倍（60 / 舍入 30 / 最小 20）：得 60，不额外加一批")
    void exactRoundingStays() {
        demand(FG, "60", NEAR);
        setMakeLot(FG, "20", "30");

        MrpLine row = makeLine(FG);

        assertEquals(0, new BigDecimal("60").compareTo(row.getLotSizingQty()));
        assertFalse(Boolean.TRUE.equals(row.getLotSizeRounded()), "正好整除不算取整，页面不显示标签");
        assertEquals(0, row.getLotExcessQty().signum());
    }

    @Test
    @DisplayName("T7 采购件不受生产参数影响：只配生产两参的采购行建议量 = 净需求")
    void buyLineIgnoresMakeParams() {
        demand(BUY, "37", NEAR);
        setMakeLot(BUY, "500", "300");

        MrpLine row = buyLine(BUY);

        assertEquals(0, new BigDecimal("37").compareTo(row.getLotSizingQty()), "采购件只认起订/整箱");
        assertFalse(Boolean.TRUE.equals(row.getLotSizeRounded()));
        assertNull(row.getMinOrderQty(), "采购两参没配，不能借生产两参顶上");
        assertNull(row.getOrderMultiple());
    }

    @Test
    @DisplayName("T8 已满足的自制行不被最小生产量抬起来：净需求 0 → 建议 0")
    void satisfiedMakeLineStaysZero() {
        demand(FG, "10", NEAR);
        SupplyStub.stock.put(FG, new BigDecimal("50"));
        setMakeLot(FG, "60", "10");

        MrpLine row = makeLine(FG);

        assertEquals(0, row.getNetQty().signum());
        assertEquals(0, row.getLotSizingQty().signum(), "不能因为最小生产 60 就把已满足的行报成 60");
        assertFalse(Boolean.TRUE.equals(row.getLotSizeRounded()));
    }

    // ---------------------------------------------------------------- 落单与汇总

    @Test
    @DisplayName("T9 自制落单用工单建议量：plan_qty = 40，备注写明取整依据，净需求仍 37")
    void releaseMakeUsesLotSizingQty() {
        demand(FG, "37", NEAR);
        setMakeLot(FG, "0", "10");

        MrpReleaseResult result = mrpReleaseService.release(request());

        assertEquals("SUCCESS", result.getStatus());
        assertEquals(1, result.getMakeOrders().size());
        assertEquals(0, new BigDecimal("40").compareTo(result.getMakeOrders().get(0).getQuantity()),
                "工单量按建议开工量 40，不是净需求 37");
        assertEquals(1, result.getMakeOrders().size(), "只落一张工单");

        String woNo = result.getMakeOrders().get(0).getWorkOrderNo();
        BigDecimal planQty = jdbc.queryForObject(
                "SELECT plan_qty FROM wo_order WHERE doc_no = ?", BigDecimal.class, woNo);
        assertEquals(0, new BigDecimal("40").compareTo(planQty), "库里工单计划量必须是 40");

        String remark = jdbc.queryForObject(
                "SELECT remark FROM wo_order WHERE doc_no = ?", String.class, woNo);
        assertTrue(remark.contains("净需求 37"), remark);
        assertTrue(remark.contains("舍入 10"), remark);
        assertTrue(remark.contains("取整为 40"), remark);
    }

    @Test
    @DisplayName("T10 两类件同批：采购按起订/整箱、自制按最小生产量各自取整，互不串用")
    void bothKindsUseOwnParams() {
        demand(FG, "37", NEAR);
        demand(BUY, "37", NEAR);
        setMakeLot(FG, "0", "10");
        setBuyLot(BUY, "500", "300");

        MrpResult result = mrpPlanService.netDemand(from, to);

        MrpLine makeRow = byId(result.getMakeLines()).get(FG);
        assertEquals(0, new BigDecimal("40").compareTo(makeRow.getLotSizingQty()), "自制按舍入 10 得 40");
        MrpLine buyRow = byId(result.getBuyLines()).get(BUY);
        assertEquals(0, new BigDecimal("500").compareTo(buyRow.getLotSizingQty()), "采购按起订 500");
    }

    @Test
    @DisplayName("T11 汇总分两段：自制只在 makeLot 两字段、采购只在 lot 两字段")
    void resultSummarizesMakeLotSeparately() {
        demand(FG, "37", NEAR);
        setMakeLot(FG, "60", "10");

        MrpResult result = mrpPlanService.netDemand(from, to);

        assertEquals(1, result.getMakeLotRoundedCount(), "自制取整行数");
        assertEquals(0, new BigDecimal("23").compareTo(result.getMakeLotExcessTotal()), "60 − 37 = 23");
        assertEquals(0, result.getLotRoundedCount(), "采购侧计数不能被自制行污染");
        assertEquals(0, result.getLotExcessTotal().signum());
    }

    @Test
    @DisplayName("T12 快照指纹跟建议量走：改生产舍入倍数后同一份计划的指纹必须变")
    void snapshotHashTracksMakeLotSizing() {
        demand(FG, "37", NEAR);
        mrpReleaseService.release(request());
        String before = jdbc.queryForObject(
                "SELECT snapshot_hash FROM mrp_release ORDER BY created_time DESC LIMIT 1", String.class);

        // 37 → 舍入 10 → 建议 40；指纹若只看净需求，改参数后仍是同一个值
        setMakeLot(FG, "0", "10");
        mrpReleaseService.release(request());
        String after = jdbc.queryForObject(
                "SELECT snapshot_hash FROM mrp_release ORDER BY created_time DESC LIMIT 1", String.class);

        assertNotEquals(before, after, "指纹必须反映开工量（净需求 37 没变、建议量 37→40 变了）");
    }

    // ---------------------------------------------------------------- 辅助

    private MrpLine makeLine(Long materialId) {
        MrpResult result = mrpPlanService.netDemand(from, to);
        MrpLine row = byId(result.getMakeLines()).get(materialId);
        assertNull(row.getUnknownReason(), "夹具里库存/在制都给了值，不该是未知行");
        return row;
    }

    private MrpLine buyLine(Long materialId) {
        MrpResult result = mrpPlanService.netDemand(from, to);
        MrpLine row = byId(result.getBuyLines()).get(materialId);
        assertNull(row.getUnknownReason(), "夹具里库存/在途都给了值，不该是未知行");
        return row;
    }

    private MrpReleaseRequest request() {
        MrpReleaseRequest req = new MrpReleaseRequest();
        req.setFrom(from);
        req.setTo(to);
        return req;
    }

    private void demand(Long materialId, String qty, LocalDate deliveryDate) {
        SalesDemandLine line = new SalesDemandLine();
        line.setOrderNo("SO-MK-" + materialId);
        line.setItemId(materialId);
        line.setMaterialId(materialId);
        line.setMaterialCode("MK-" + materialId);
        line.setMaterialName("生产批量物料");
        line.setUnit("件");
        line.setOpenQty(new BigDecimal(qty));
        line.setDeliveryDate(deliveryDate);
        DemandStub.lines.add(line);
    }

    private Map<Long, MrpLine> byId(List<MrpLine> lines) {
        return lines.stream().collect(Collectors.toMap(MrpLine::getMaterialId, Function.identity()));
    }

    private void setMakeLot(Long erpMaterialId, String minProduction, String rounding) {
        jdbc.update("UPDATE md_material SET min_production_qty = ?, production_rounding = ? "
                        + "WHERE erp_material_id = ?",
                new BigDecimal(minProduction), new BigDecimal(rounding), erpMaterialId);
    }

    private void setBuyLot(Long erpMaterialId, String moq, String multiple) {
        jdbc.update("UPDATE md_material SET min_order_qty = ?, order_multiple = ? WHERE erp_material_id = ?",
                new BigDecimal(moq), new BigDecimal(multiple), erpMaterialId);
    }

    private void insertMaterial(Long erpMaterialId, String code, String name) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "purchase_price, safety_stock, min_order_qty, order_multiple, "
                        + "min_production_qty, production_rounding, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, '件', 1, 0, 0, 0, 0, 0, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name);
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

    private BomLineRequest line(Long materialId, String qty) {
        BomLineRequest line = new BomLineRequest();
        line.setComponentMaterialId(materialId);
        line.setQtyPer(new BigDecimal(qty));
        line.setLossRate(BigDecimal.ZERO);
        return line;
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

        @Bean
        @Primary
        MaterialInTransitPort stubInTransitPort() {
            return ids -> new LinkedHashMap<>();
        }
    }

    @TestConfiguration
    static class PortStub {

        static final List<RequisitionPushCommand> commands = new ArrayList<>();

        static void reset() {
            commands.clear();
        }

        @Bean
        @Primary
        PurchaseRequisitionPort stubPort() {
            return command -> {
                commands.add(command);
                RequisitionPushResult result = new RequisitionPushResult();
                result.setBizNo("PR-MK-" + String.format("%03d", commands.size()));
                result.setExternalNo(command.getExternalNo());
                result.setStatus("SUBMITTED");
                result.setLineCount(command.getLines().size());
                result.setIdempotent(false);
                return result;
            };
        }
    }
}
