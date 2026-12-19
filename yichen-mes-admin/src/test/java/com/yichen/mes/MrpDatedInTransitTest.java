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
 * M24-F：采购在途按到货日分档。
 *
 * <p>核心语义：有日期的在途<b>只抵它之后的需求</b>，无日期在途抵所有行；
 * 晚到的量只展示（{@code laterSupplyQty}）不抵本期缺口。
 *
 * <p>夹具（号段 9_994_*，勿与其它测试类复用）：{@code DI-BUY} 是无 BOM 的采购件，
 * 三个需求日全部相对 {@code LocalDate.now()} 生成——硬编码日期会在跑测试那天之后失效。
 */
@Import({MrpDatedInTransitTest.DemandStub.class, MrpDatedInTransitTest.SupplyStub.class,
        MrpDatedInTransitTest.PortStub.class})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MrpDatedInTransitTest extends PostgresIntegrationTest {

    private static final Long BUY = 9_994_001L;
    private static final Long MAN = 9_994_002L;
    private static final Long ROUTING = 9_994_010L;

    /** 需求日：今天 + 3 / + 6 / + 10 */
    private static final LocalDate NEAR = LocalDate.now().plusDays(3);
    private static final LocalDate MID = LocalDate.now().plusDays(6);
    private static final LocalDate FAR = LocalDate.now().plusDays(10);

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
        DatedStub.reset();
        PortStub.reset();
        insertMaterial(BUY, "DI-BUY", "分档在途采购件", "0");
        insertMaterial(MAN, "DI-MAN", "分档在途成品件", "0");
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(1L);
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 分档抵减

    @Test
    @DisplayName("有日期在途只抵该日及之后的需求（12-27 才到，不能抵 12-24）")
    void datedTransitOnlyCoversItsOwnDayAndLater() {
        demand(NEAR, "100");
        demand(MID, "100");
        // 在途 100 件，到货日 = MID
        DatedStub.put(BUY, MID, "100");

        MrpResult result = mrpPlanService.netDemand(from, to);
        Map<LocalDate, MrpLine> rows = byDate(result.getBuyLines());

        assertEquals(0, new BigDecimal("100").compareTo(rows.get(NEAR).getNetQty()),
                "NEAR 拿不到 MID 才到的在途，缺口 100");
        assertEquals(0, rows.get(NEAR).getInTransitQty().signum(), "NEAR 可用在途 0");
        assertEquals(0, rows.get(MID).getNetQty().signum(), "MID 被自己这天的在途满足");
        assertEquals(0, new BigDecimal("100").compareTo(rows.get(MID).getInTransitQty()));
        assertTrue(result.isInTransitDated(), "走了分档路径");
    }

    @Test
    @DisplayName("交期晚于需求：本行净需求不变，laterSupplyQty 提示「后续到货」")
    void laterSupplyIsVisibleButNotDeducted() {
        demand(NEAR, "3000");
        DatedStub.put(BUY, FAR, "2761");

        MrpLine row = byDate(mrpPlanService.netDemand(from, to).getBuyLines()).get(NEAR);

        assertEquals(0, new BigDecimal("3000").compareTo(row.getNetQty()), "晚到的在途不抵本期缺口");
        assertEquals(0, row.getInTransitQty().signum(), "本行可用在途 0");
        assertEquals(0, new BigDecimal("2761").compareTo(row.getLaterSupplyQty()),
                "必须让计划员看见「买了但没到」，否则会重复下单");
    }

    @Test
    @DisplayName("无日期在途抵所有行（历史 PO/PR 没有交期，不能当无限远）")
    void undatedTransitCoversAllRows() {
        demand(NEAR, "100");
        demand(MID, "100");
        DatedStub.put(BUY, null, "200");

        Map<LocalDate, MrpLine> rows = byDate(mrpPlanService.netDemand(from, to).getBuyLines());

        assertEquals(0, rows.get(NEAR).getNetQty().signum());
        assertEquals(0, rows.get(MID).getNetQty().signum());
        // 「可用在途」是本行消耗前的余额：NEAR 看到 200，用完 100 后 MID 看到 100
        assertEquals(0, new BigDecimal("200").compareTo(rows.get(NEAR).getInTransitQty()));
        assertEquals(0, new BigDecimal("100").compareTo(rows.get(MID).getInTransitQty()));
        assertEquals(0, rows.get(NEAR).getLaterSupplyQty().signum(), "无日期在途不算「后续到货」");
    }

    @Test
    @DisplayName("同一物料：先消耗库存，再用在途（库存是先有的供给）")
    void stockConsumedBeforeTransit() {
        demand(NEAR, "80");
        demand(MID, "80");
        SupplyStub.stock.put(BUY, new BigDecimal("50"));
        DatedStub.put(BUY, null, "100");

        Map<LocalDate, MrpLine> rows = byDate(mrpPlanService.netDemand(from, to).getBuyLines());

        // NEAR：库存 50 + 在途 30 满足 80，剩 70 在途留给下一行
        assertEquals(0, rows.get(NEAR).getNetQty().signum(), "50 库存 + 30 在途 = 80");
        assertEquals(0, new BigDecimal("50").compareTo(rows.get(NEAR).getStockQty()), "本行可用库存");
        assertEquals(0, new BigDecimal("100").compareTo(rows.get(NEAR).getInTransitQty()),
                "本行可用在途是本行消耗前的余额");
        // MID：库存已空，在途只剩 70 → 缺口 10
        assertEquals(0, rows.get(MID).getStockQty().signum(), "库存已被上一行用完");
        assertEquals(0, new BigDecimal("70").compareTo(rows.get(MID).getInTransitQty()),
                "在途按行递减，不能重复抵");
        assertEquals(0, new BigDecimal("10").compareTo(rows.get(MID).getNetQty()), "80 − 70 = 10");
    }

    // ---------------------------------------------------------------- 降级与守恒

    @Test
    @DisplayName("分档「成功但为空」而汇总有量：按汇总回落并降级，绝不把在途静默清零")
    void emptyDatedFallsBackWhenSummaryHasQty() {
        demand(NEAR, "100");
        demand(MID, "100");
        SupplyStub.summaryTransit.put(BUY, new BigDecimal("150"));
        // DatedStub 无桶：分档接口回了空数组（老 ERP / 空 body）

        MrpResult result = mrpPlanService.netDemand(from, to);

        assertFalse(result.isInTransitDated(), "分档空而汇总有量，必须显式降级");
        assertFalse(result.isInTransitUnknown(), "汇总口径查到了，不算未知");
        Map<LocalDate, MrpLine> rows = byDate(result.getBuyLines());
        assertEquals(0, rows.get(NEAR).getNetQty().signum(), "100 被 150 汇总在途覆盖");
        assertEquals(0, new BigDecimal("50").compareTo(rows.get(MID).getNetQty()), "150 − 100 = 50");
    }

    @Test
    @DisplayName("分档与汇总都为空：在途确实为 0，仍算分档模式")
    void emptyBothStaysDated() {
        demand(NEAR, "100");

        MrpResult result = mrpPlanService.netDemand(from, to);
        Map<LocalDate, MrpLine> rows = byDate(result.getBuyLines());

        assertTrue(result.isInTransitDated(), "两边都空说明真的没有在途，不需要降级");
        assertEquals(0, new BigDecimal("100").compareTo(rows.get(NEAR).getNetQty()));
    }

    @Test
    @DisplayName("分档接口失败：回落汇总在途并标记 inTransitDated=false，净需求按全量算")
    void fallsBackToSummaryWhenDatedFails() {
        demand(NEAR, "100");
        demand(MID, "100");
        SupplyStub.summaryTransit.put(BUY, new BigDecimal("150"));
        DatedStub.fail = true;

        MrpResult result = mrpPlanService.netDemand(from, to);

        assertFalse(result.isInTransitDated(), "降级必须显式标记");
        assertFalse(result.isInTransitUnknown(), "汇总在途查到了，不算未知");
        Map<LocalDate, MrpLine> rows = byDate(result.getBuyLines());
        assertEquals(0, rows.get(NEAR).getNetQty().signum(), "100 被 150 汇总在途覆盖");
        assertEquals(0, new BigDecimal("50").compareTo(rows.get(MID).getNetQty()), "150 − 100 = 50 余量");
        assertNull(rows.get(NEAR).getLaterSupplyQty(), "降级时没有分档信息，给 null 而不是 0");
    }

    @Test
    @DisplayName("分档与汇总都失败：inTransitUnknown=true，采购件净需求 null（绝不当 0）")
    void bothFailLeavesNetUnknown() {
        demand(NEAR, "100");
        DatedStub.fail = true;
        SupplyStub.summaryFail = true;

        MrpResult result = mrpPlanService.netDemand(from, to);

        assertTrue(result.isInTransitUnknown());
        assertFalse(result.isInTransitDated());
        assertNull(result.getBuyLines().get(0).getNetQty(), "在途未知时净需求必须是 null");
        assertNull(result.getBuyLines().get(0).getLaterSupplyQty());
    }

    @Test
    @DisplayName("每行「净需求 + 抵减 = 需求 + 安全」，且 Σ净需求不低于全局下界")
    void conservationHoldsRowByRow() {
        demand(NEAR, "100");
        demand(MID, "100");
        demand(FAR, "100");
        setSafetyStock(BUY, "20");
        SupplyStub.stock.put(BUY, new BigDecimal("50"));
        DatedStub.put(BUY, MID, "80");
        DatedStub.put(BUY, FAR, "120");

        MrpResult result = mrpPlanService.netDemand(from, to);
        List<MrpLine> rows = result.getBuyLines();

        BigDecimal sumNeed = BigDecimal.ZERO;
        BigDecimal sumNet = BigDecimal.ZERO;
        BigDecimal sumUsed = BigDecimal.ZERO;
        for (MrpLine row : rows) {
            BigDecimal need = row.getDemandQty().add(row.getSafetyStockQty());
            BigDecimal net = row.getNetQty();
            assertEquals(0, need.subtract(row.getSupplyQty()).max(BigDecimal.ZERO).compareTo(net),
                    "净需求 = max(0, 需求 + 安全 − 本行可用供给)，行 " + row.getEarliestDate());
            sumNeed = sumNeed.add(need);
            sumNet = sumNet.add(net);
            sumUsed = sumUsed.add(need.min(row.getSupplyQty()));
        }
        assertEquals(0, sumNeed.compareTo(sumUsed.add(sumNet)), "逐行守恒：抵减 + 缺口 = 需求");

        BigDecimal totalSupply = new BigDecimal("50").add(new BigDecimal("80")).add(new BigDecimal("120"));
        BigDecimal lowerBound = sumNeed.subtract(totalSupply).max(BigDecimal.ZERO);
        assertTrue(sumNet.compareTo(lowerBound) >= 0,
                "分档只会让缺口更大不会更小：Σ净=" + sumNet + " 下界=" + lowerBound);
        assertTrue(sumUsed.compareTo(totalSupply) <= 0, "抵减不能超过供给（不重复计数）");
    }

    // ---------------------------------------------------------------- 落单与自制件

    @Test
    @DisplayName("落单推请购单：每行带各自需求日，ERP 才能下次按交期分档")
    void releasePushesEachDueDate() {
        demand(NEAR, "100");
        demand(FAR, "50");
        DatedStub.put(BUY, null, "0");

        MrpReleaseRequest req = new MrpReleaseRequest();
        req.setFrom(from);
        req.setTo(to);
        mrpReleaseService.release(req);

        assertEquals(1, PortStub.commands.size());
        RequisitionPushCommand command = PortStub.commands.get(0);
        assertEquals(2, command.getLines().size());
        Map<LocalDate, BigDecimal> byDue = command.getLines().stream()
                .collect(Collectors.toMap(line -> line.getDeliveryDate(), line -> line.getQuantity()));
        assertEquals(0, new BigDecimal("100").compareTo(byDue.get(NEAR)));
        assertEquals(0, new BigDecimal("50").compareTo(byDue.get(FAR)));
    }

    @Test
    @DisplayName("自制件不受影响：在途/后续到货列仍为 null，在制与已计划照常")
    void makeItemsUnaffected() {
        // 成品 MAN 有 BOM（组件 BUY ×2），需求打到成品 → 展出一行自制件 + 一行采购件
        insertRouting(ROUTING, "RT-DI", MAN);
        createBom("BOM-DI-MAN", MAN, ROUTING, component(BUY, "2"));
        demandFor(MAN, "DI-MAN", NEAR, "50");
        DatedStub.put(BUY, MID, "100");

        MrpResult result = mrpPlanService.netDemand(from, to);

        MrpLine makeRow = byId(result.getMakeLines()).get(MAN);
        assertNull(makeRow.getInTransitQty(), "自制件没有采购在途，是 null 不是 0");
        assertNull(makeRow.getLaterSupplyQty(), "后续到货只对采购件有意义");
        assertEquals(0, makeRow.getWipQty().signum(), "无工单 → 在制 0");
        assertEquals(0, makeRow.getPlannedQty().signum(), "无草稿工单 → 已计划 0");

        MrpLine buyRow = byId(result.getBuyLines()).get(BUY);
        assertNotNull(buyRow.getInTransitQty(), "采购件在途列是数值");
        assertEquals(0, new BigDecimal("100").compareTo(buyRow.getLaterSupplyQty()),
                "组件需求日继承成品（NEAR），MID 才到的在途算晚到");
    }

    // ---------------------------------------------------------------- 辅助

    private void demand(LocalDate deliveryDate, String qty) {
        demandFor(BUY, "DI-BUY", deliveryDate, qty);
    }

    private void demandFor(Long materialId, String code, LocalDate deliveryDate, String qty) {
        SalesDemandLine line = new SalesDemandLine();
        line.setOrderNo("SO-DI-" + code + "-" + deliveryDate);
        line.setItemId(materialId);
        line.setMaterialId(materialId);
        line.setMaterialCode(code);
        line.setMaterialName("分档在途物料");
        line.setUnit("件");
        line.setOpenQty(new BigDecimal(qty));
        line.setDeliveryDate(deliveryDate);
        DemandStub.lines.add(line);
    }

    private Map<Long, MrpLine> byId(List<MrpLine> lines) {
        return lines.stream().collect(Collectors.toMap(MrpLine::getMaterialId, Function.identity()));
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

    private BomLineRequest component(Long materialId, String qty) {
        BomLineRequest line = new BomLineRequest();
        line.setComponentMaterialId(materialId);
        line.setQtyPer(new BigDecimal(qty));
        line.setLossRate(BigDecimal.ZERO);
        return line;
    }

    private Map<LocalDate, MrpLine> byDate(List<MrpLine> lines) {
        return lines.stream().collect(Collectors.toMap(MrpLine::getEarliestDate, Function.identity()));
    }

    private void setSafetyStock(Long erpMaterialId, String value) {
        jdbc.update("UPDATE md_material SET safety_stock = ? WHERE erp_material_id = ?",
                new BigDecimal(value), erpMaterialId);
    }

    private void insertMaterial(Long erpMaterialId, String code, String name, String safetyStock) {
        jdbc.update("DELETE FROM md_material WHERE erp_material_id = ?", erpMaterialId);
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "purchase_price, safety_stock, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, '件', 1, ?, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name, new BigDecimal(safetyStock));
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

        /** 降级路径用的汇总在途 */
        static final Map<Long, BigDecimal> summaryTransit = new HashMap<>();

        static boolean summaryFail;

        static void reset() {
            stock.clear();
            summaryTransit.clear();
            summaryFail = false;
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
                if (summaryFail) {
                    throw new BusinessException(ErrorCode.ERP_UNAVAILABLE, "模拟汇总在途不可用");
                }
                Map<Long, BigDecimal> copy = new LinkedHashMap<>();
                for (Long id : ids) {
                    if (summaryTransit.containsKey(id)) {
                        copy.put(id, summaryTransit.get(id));
                    }
                }
                return copy;
            };
        }
    }

    @TestConfiguration
    static class DatedStub {

        static final List<MaterialInTransitDatedPort.InTransitBucket> buckets = new ArrayList<>();

        static boolean fail;

        static void reset() {
            buckets.clear();
            fail = false;
        }

        static void put(Long materialId, LocalDate dueDate, String qty) {
            buckets.add(new MaterialInTransitDatedPort.InTransitBucket(
                    materialId, dueDate, new BigDecimal(qty)));
        }

        @Bean
        @Primary
        MaterialInTransitDatedPort stubDatedPort() {
            return ids -> {
                if (fail) {
                    throw new BusinessException(ErrorCode.ERP_UNAVAILABLE, "模拟分档在途不可用");
                }
                return new ArrayList<>(buckets);
            };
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
                result.setBizNo("PR-DI-" + String.format("%03d", commands.size()));
                result.setExternalNo(command.getExternalNo());
                result.setStatus("SUBMITTED");
                result.setLineCount(command.getLines().size());
                return result;
            };
        }
    }
}
