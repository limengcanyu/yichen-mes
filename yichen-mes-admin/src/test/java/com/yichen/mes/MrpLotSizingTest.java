package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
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
 * M115：MRP 批量取整（最小起订量 + 整箱倍数，镜像 ERP {@code base_material} M114 V96）。
 *
 * <p>三条最容易被写错的口径，本类逐条锁死：
 * <ol>
 *   <li><b>取整顺序</b>：先按倍数向上取整、再抬到最小起订量。反序会把「需求 37、MOQ 500、倍数 300」
 *       算成 600（比供应商要求的还多）。</li>
 *   <li><b>{@code netQty} 不被改写</b>：净需求是「缺口事实」，取整只进 {@code lotSizingQty}。
 *       合并成一个数会让页面出现「净需求 500 而实际只缺 37」，缺口行数统计也会失真。</li>
 *   <li><b>已满足的行不得被 MOQ 抬起来</b>：净需求 0 时建议量必须是 0，不能因为起订 500 就报 500。</li>
 * </ol>
 *
 * <p>夹具（号段 9_993_*，勿与其它测试类复用）：
 * <pre>
 * LT-FG(成品, BOM + 路线) ── LT-COMP(采购)   用量 2
 * LT-BUY(采购, 无 BOM)                        直接造采购需求（37 / 600 两种）
 * </pre>
 */
@Import({MrpLotSizingTest.DemandStub.class, MrpLotSizingTest.SupplyStub.class,
        MrpLotSizingTest.PortStub.class})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MrpLotSizingTest extends PostgresIntegrationTest {

    private static final Long FG = 9_993_001L;
    private static final Long COMP = 9_993_002L;
    private static final Long BUY = 9_993_003L;
    private static final Long ROUTING = 9_993_010L;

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

        insertMaterial(FG, "LT-FG", "批量成品");
        insertMaterial(COMP, "LT-COMP", "批量组件");
        insertMaterial(BUY, "LT-BUY", "批量直购件");
        insertRouting(ROUTING, "RT-LT", FG);
        createBom("BOM-LT-FG", FG, ROUTING, line(COMP, "2"));
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(1L);
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 取整算法

    @Test
    @DisplayName("T1 两列都未设置：建议量 = 净需求，未取整、不多下")
    void noLotParamsKeepsNetQty() {
        demand(BUY, "37", NEAR);

        MrpLine row = buyLine(BUY);

        assertEquals(0, new BigDecimal("37").compareTo(row.getNetQty()), "净需求不变");
        assertEquals(0, new BigDecimal("37").compareTo(row.getLotSizingQty()), "未设置时建议量 = 净需求");
        assertFalse(Boolean.TRUE.equals(row.getLotSizeRounded()));
        assertEquals(0, row.getLotExcessQty().signum());
        assertNull(row.getMinOrderQty(), "未设置回 null，页面显示「—」而不是「起订 0」");
        assertNull(row.getOrderMultiple());
    }

    @Test
    @DisplayName("T2 只有整箱倍数（37 / 倍数 300）：建议 300，多下 263")
    void multipleRoundsUp() {
        demand(BUY, "37", NEAR);
        setLot(BUY, "0", "300");

        MrpLine row = buyLine(BUY);

        assertEquals(0, new BigDecimal("37").compareTo(row.getNetQty()), "净需求仍是缺口事实");
        assertEquals(0, new BigDecimal("300").compareTo(row.getLotSizingQty()));
        assertEquals(0, new BigDecimal("263").compareTo(row.getLotExcessQty()));
        assertTrue(row.getLotSizeRounded());
        assertNull(row.getMinOrderQty(), "MOQ 未设置不进行");
        assertEquals(0, new BigDecimal("300").compareTo(row.getOrderMultiple()));
    }

    @Test
    @DisplayName("T3 只有最小起订量（37 / MOQ 500）：建议 500，多下 463")
    void minOrderQtyRaises() {
        demand(BUY, "37", NEAR);
        setLot(BUY, "500", "0");

        MrpLine row = buyLine(BUY);

        assertEquals(0, new BigDecimal("500").compareTo(row.getLotSizingQty()));
        assertEquals(0, new BigDecimal("463").compareTo(row.getLotExcessQty()));
        assertEquals(0, new BigDecimal("500").compareTo(row.getMinOrderQty()));
        assertNull(row.getOrderMultiple());
    }

    @Test
    @DisplayName("T4 两者都有（37 / MOQ 500 / 倍数 300）：先取整得 300 再抬到 500；反序会得 600")
    void multipleFirstThenMoq() {
        demand(BUY, "37", NEAR);
        setLot(BUY, "500", "300");

        MrpLine row = buyLine(BUY);

        assertEquals(0, new BigDecimal("500").compareTo(row.getLotSizingQty()),
                "先 ceil(37/300)*300 = 300，再抬到 MOQ 500；若先抬 MOQ 再取整会得 600");
        assertEquals(0, new BigDecimal("300").compareTo(row.getOrderMultiple()));
    }

    @Test
    @DisplayName("T5 倍数大于起订量（37 / MOQ 100 / 倍数 300）：倍数为准，得 300")
    void multipleCoversMoq() {
        demand(BUY, "37", NEAR);
        setLot(BUY, "100", "300");

        MrpLine row = buyLine(BUY);

        assertEquals(0, new BigDecimal("300").compareTo(row.getLotSizingQty()));
        assertTrue(row.getLotExcessQty().signum() > 0);
    }

    @Test
    @DisplayName("T6 需求正好是倍数整数倍（600 / 倍数 300 / MOQ 500）：得 600，不额外加一箱")
    void exactMultipleStays() {
        demand(BUY, "600", NEAR);
        setLot(BUY, "500", "300");

        MrpLine row = buyLine(BUY);

        assertEquals(0, new BigDecimal("600").compareTo(row.getLotSizingQty()));
        assertFalse(Boolean.TRUE.equals(row.getLotSizeRounded()), "正好整除不算取整，页面不显示标签");
        assertEquals(0, row.getLotExcessQty().signum());
    }

    @Test
    @DisplayName("T7 自制件不受采购批量参数影响：建议量 = 净需求")
    void makeLineIgnoresLotParams() {
        demand(FG, "10", NEAR);
        setLot(FG, "500", "300");

        MrpLine row = byId(mrpPlanService.netDemand(from, to).getMakeLines()).get(FG);

        assertEquals(0, new BigDecimal("10").compareTo(row.getNetQty()));
        assertEquals(0, new BigDecimal("10").compareTo(row.getLotSizingQty()), "自制件没有采购批量");
        assertFalse(Boolean.TRUE.equals(row.getLotSizeRounded()));
        assertNull(row.getMinOrderQty());
        assertNull(row.getOrderMultiple());
    }

    @Test
    @DisplayName("T8 已满足的行不被 MOQ 抬起来：净需求 0 → 建议 0")
    void satisfiedLineStaysZero() {
        demand(BUY, "10", NEAR);
        SupplyStub.stock.put(BUY, new BigDecimal("50"));
        setLot(BUY, "500", "300");

        MrpLine row = buyLine(BUY);

        assertEquals(0, row.getNetQty().signum());
        assertEquals(0, row.getLotSizingQty().signum(), "不能因为起订 500 就把已满足的行报成 500");
        assertFalse(Boolean.TRUE.equals(row.getLotSizeRounded()));
    }

    // ---------------------------------------------------------------- 落单与指纹

    @Test
    @DisplayName("T9 采购落单用建议量：请购行数量 500，备注写明取整依据")
    void releaseBuyUsesLotSizingQty() {
        demand(BUY, "37", NEAR);
        setLot(BUY, "500", "300");

        MrpReleaseResult result = mrpReleaseService.release(request());

        assertEquals("SUCCESS", result.getStatus());
        assertEquals(1, PortStub.commands.size());
        RequisitionPushCommand command = PortStub.commands.get(0);
        assertEquals(1, command.getLines().size());
        assertEquals(0, new BigDecimal("500").compareTo(command.getLines().get(0).getQuantity()),
                "请购行按建议量 500，不是净需求 37");
        String remark = command.getLines().get(0).getRemark();
        assertTrue(remark.contains("净需求 37"), remark);
        assertTrue(remark.contains("起订 500"), remark);
        assertTrue(remark.contains("倍数 300"), remark);
        assertEquals(0, new BigDecimal("500").compareTo(result.getBuyQty()), "批次合计也是建议量");
    }

    @Test
    @DisplayName("T10 自制件落单仍用净需求：工单计划量 = 10，不被批量参数抬起")
    void releaseMakeKeepsNetQty() {
        demand(FG, "10", NEAR);
        setLot(FG, "500", "300");

        MrpReleaseResult result = mrpReleaseService.release(request());

        assertEquals(1, result.getMakeOrders().size());
        assertEquals(0, new BigDecimal("10").compareTo(result.getMakeOrders().get(0).getQuantity()),
                "自制件没有采购批量，工单按净需求 10 开");
    }

    @Test
    @DisplayName("T11 快照指纹跟建议量走：改整箱倍数后同一份计划的指纹必须变")
    void snapshotHashTracksLotSizing() {
        demand(BUY, "37", NEAR);
        mrpReleaseService.release(request());
        String before = jdbc.queryForObject(
                "SELECT snapshot_hash FROM mrp_release ORDER BY created_time DESC LIMIT 1", String.class);

        // 37 → 倍数 300 → 建议 300；指纹若只看净需求，改参数后仍是同一个值
        setLot(BUY, "0", "300");
        mrpReleaseService.release(request());
        String after = jdbc.queryForObject(
                "SELECT snapshot_hash FROM mrp_release ORDER BY created_time DESC LIMIT 1", String.class);

        assertNotEquals(before, after, "指纹必须反映下单量（净需求 37 没变、建议量 37→300 变了）");
    }

    @Test
    @DisplayName("T12 汇总口径：取整行数与多下合计只统计真的被取整的采购行")
    void resultSummarizesLotSizing() {
        demand(BUY, "37", NEAR);
        setLot(BUY, "500", "300");

        MrpResult result = mrpPlanService.netDemand(from, to);

        assertEquals(1, result.getLotRoundedCount());
        assertEquals(0, new BigDecimal("463").compareTo(result.getLotExcessTotal()),
                "500 − 37 = 463");
    }

    // ---------------------------------------------------------------- 辅助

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
        line.setOrderNo("SO-LT-" + materialId);
        line.setItemId(materialId);
        line.setMaterialId(materialId);
        line.setMaterialCode("LT-" + materialId);
        line.setMaterialName("批量物料");
        line.setUnit("件");
        line.setOpenQty(new BigDecimal(qty));
        line.setDeliveryDate(deliveryDate);
        DemandStub.lines.add(line);
    }

    private Map<Long, MrpLine> byId(List<MrpLine> lines) {
        return lines.stream().collect(Collectors.toMap(MrpLine::getMaterialId, Function.identity()));
    }

    private void setLot(Long erpMaterialId, String moq, String multiple) {
        jdbc.update("UPDATE md_material SET min_order_qty = ?, order_multiple = ? WHERE erp_material_id = ?",
                new BigDecimal(moq), new BigDecimal(multiple), erpMaterialId);
    }

    private void insertMaterial(Long erpMaterialId, String code, String name) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "purchase_price, safety_stock, min_order_qty, order_multiple, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, '件', 1, 0, 0, 0, 0, FALSE)",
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
                result.setBizNo("PR-LT-" + String.format("%03d", commands.size()));
                result.setExternalNo(command.getExternalNo());
                result.setStatus("SUBMITTED");
                result.setLineCount(command.getLines().size());
                result.setIdempotent(false);
                return result;
            };
        }
    }
}
