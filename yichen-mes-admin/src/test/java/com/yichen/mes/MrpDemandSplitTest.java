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
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M24-E：MRP 按 (物料, 交期) 拆行 + 供给按时间分档抵减。
 *
 * <p>夹具（号段 9_993_*，勿与其它测试类复用）：
 * <pre>
 * SP-FG(成品, 有 BOM + 路线) ── SP-COMP(采购)   BOM 用量 2
 * SP-FAR(无 BOM → 按采购处理)
 * </pre>
 *
 * <p>三个需求日都相对 {@code LocalDate.now()}：NEAR = +3、MID = +10、FAR = +30。
 * 硬编码日期会在跑测试的那天之后失效。
 *
 * <p>核心证明点（{@link #releaseDoesNotOffsetLaterRow}）：落单 NEAR 那行生成的工单只能对冲 NEAR 的需求，
 * 剩余供给为 0，FAR 的缺口必须原样保留；旧实现（供给按物料汇总、每行都减全部供给）会把它抵成 200。
 */
@Import({MrpDemandSplitTest.DemandStub.class, MrpDemandSplitTest.SupplyStub.class,
        MrpDemandSplitTest.PortStub.class})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MrpDemandSplitTest extends PostgresIntegrationTest {

    private static final Long FG = 9_993_001L;

    private static final Long COMP = 9_993_002L;

    private static final Long FAR = 9_993_003L;

    private static final Long ROUTING = 9_993_010L;

    private static final LocalDate NEAR = LocalDate.now().plusDays(3);

    private static final LocalDate MID = LocalDate.now().plusDays(10);

    private static final LocalDate FAR_DATE = LocalDate.now().plusDays(30);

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

        insertMaterial(FG, "SP-FG", "拆行成品");
        insertMaterial(COMP, "SP-COMP", "拆行组件");
        insertMaterial(FAR, "SP-FAR", "拆行远期物料");
        insertRouting(ROUTING, "RT-SP", FG);
        createBom("BOM-SP-FG", FG, ROUTING, line(COMP, "2"));
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(1L);
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 拆行

    @Test
    @DisplayName("同一物料两个交期 → 两行，成品与组件都按交期拆")
    void sameMaterialTwoDatesSplitsRows() {
        demand("SO-SP-1", FG, "100", NEAR);
        demand("SO-SP-2", FG, "300", FAR_DATE);

        MrpResult result = mrpPlanService.netDemand(from, to);

        List<MrpLine> fgRows = rowsOf(result.getMakeLines(), FG);
        assertEquals(2, fgRows.size(), "成品按交期拆成两行");
        assertEquals(0, new BigDecimal("100").compareTo(fgRows.get(0).getDemandQty()));
        assertEquals(NEAR, fgRows.get(0).getEarliestDate());
        assertEquals(0, new BigDecimal("300").compareTo(fgRows.get(1).getDemandQty()));
        assertEquals(FAR_DATE, fgRows.get(1).getEarliestDate());

        List<MrpLine> compRows = rowsOf(result.getBuyLines(), COMP);
        assertEquals(2, compRows.size(), "组件同样按交期拆");
        assertEquals(0, new BigDecimal("200").compareTo(compRows.get(0).getDemandQty()));
        assertEquals(0, new BigDecimal("600").compareTo(compRows.get(1).getDemandQty()));

        assertEquals(2, result.getMaterialCount(), "物料数去重后是 2");
        assertEquals(4, result.getLineCount(), "计划行数 4");
    }

    @Test
    @DisplayName("同一物料同一交期的多张订单 → 合成一行，订单号都保留")
    void sameDateMergesIntoOneRow() {
        demand("SO-SP-A", FG, "100", NEAR);
        demand("SO-SP-B", FG, "50", NEAR);

        MrpResult result = mrpPlanService.netDemand(from, to);

        List<MrpLine> fgRows = rowsOf(result.getMakeLines(), FG);
        assertEquals(1, fgRows.size(), "同交期合并");
        assertEquals(0, new BigDecimal("150").compareTo(fgRows.get(0).getDemandQty()));
        assertEquals(2, fgRows.get(0).getOrderNos().size(), "两个订单号都保留");
        assertEquals(2, result.getDemandLineCount());
        assertEquals(2, result.getMaterialCount(), "FG + 展开出的 COMP 两个物料，只有 FG 合成一行");
    }

    @Test
    @DisplayName("组件继承「这一组」的交期，不是该物料的最早交期")
    void componentsInheritGroupDate() {
        demand("SO-SP-3", FG, "10", NEAR);
        demand("SO-SP-4", FG, "5", FAR_DATE);

        MrpResult result = mrpPlanService.netDemand(from, to);

        List<MrpLine> compRows = rowsOf(result.getBuyLines(), COMP);
        assertEquals(2, compRows.size());
        assertEquals(NEAR, compRows.get(0).getEarliestDate());
        assertEquals(0, new BigDecimal("20").compareTo(compRows.get(0).getDemandQty()));
        assertEquals(FAR_DATE, compRows.get(1).getEarliestDate());
        assertEquals(0, new BigDecimal("10").compareTo(compRows.get(1).getDemandQty()));
    }

    // ---------------------------------------------------------------- 时间分档

    @Test
    @DisplayName("库存先抵早期需求：库存 100、早需 100、晚需 300 → 早 0 / 晚 300")
    void stockConsumedFromEarliestRowFirst() {
        demand("SO-SP-5", FG, "100", NEAR);
        demand("SO-SP-6", FG, "300", FAR_DATE);
        SupplyStub.stock.put(FG, new BigDecimal("100"));

        List<MrpLine> fgRows = rowsOf(mrpPlanService.netDemand(from, to).getMakeLines(), FG);

        assertEquals(0, fgRows.get(0).getNetQty().signum(), "早期需求被库存满足");
        assertEquals(0, new BigDecimal("100").compareTo(fgRows.get(0).getStockQty()), "早期行显示可用库存 100");
        assertEquals(0, new BigDecimal("300").compareTo(fgRows.get(1).getNetQty()), "晚期需求照原样缺");
        assertEquals(0, fgRows.get(1).getStockQty().signum(), "库存已被早期行用完");
    }

    @Test
    @DisplayName("有日期供给不抵更早需求：工单 30 天后完工 50，近需求 100 仍缺 100")
    void datedSupplyDoesNotCoverEarlierDemand() {
        demand("SO-SP-7", FG, "100", NEAR);
        SupplyStub.stock.put(FG, BigDecimal.ZERO);
        insertWorkOrder(9_993_901L, FG, "50", "0", "0", "RELEASED", FAR_DATE);

        MrpLine fg = rowsOf(mrpPlanService.netDemand(from, to).getMakeLines(), FG).get(0);

        assertEquals(0, new BigDecimal("100").compareTo(fg.getNetQty()), "工单要到 30 天后才完工，抵不了近需求");
        assertEquals(0, fg.getSupplyQty().signum(), "本行可用供给为 0（工单不在可用范围内）");
    }

    @Test
    @DisplayName("有日期供给抵之后的需求：同一张工单对 30 天后的需求生效")
    void datedSupplyCoversLaterDemand() {
        demand("SO-SP-8", FG, "100", FAR_DATE);
        SupplyStub.stock.put(FG, BigDecimal.ZERO);
        insertWorkOrder(9_993_902L, FG, "50", "0", "0", "RELEASED", FAR_DATE);

        MrpLine fg = rowsOf(mrpPlanService.netDemand(from, to).getMakeLines(), FG).get(0);

        assertEquals(0, new BigDecimal("50").compareTo(fg.getNetQty()), "100 − 50 = 50");
        assertEquals(0, new BigDecimal("50").compareTo(fg.getWipQty()));
    }

    // ---------------------------------------------------------------- 安全库存位置

    @Test
    @DisplayName("安全库存只在最早一行：两行需求时第二行为 0")
    void safetyStockOnlyOnEarliestRow() {
        demand("SO-SP-9", FG, "100", NEAR);
        demand("SO-SP-10", FG, "100", FAR_DATE);
        SupplyStub.stock.put(FG, BigDecimal.ZERO);
        setSafetyStock(FG, "50");

        List<MrpLine> fgRows = rowsOf(mrpPlanService.netDemand(from, to).getMakeLines(), FG);

        assertEquals(0, new BigDecimal("50").compareTo(fgRows.get(0).getSafetyStockQty()), "最早行承担");
        assertEquals(0, fgRows.get(1).getSafetyStockQty().signum(), "第二行不能重复加");
        assertEquals(0, new BigDecimal("150").compareTo(fgRows.get(0).getNetQty()), "100 + 50");
        assertEquals(0, new BigDecimal("100").compareTo(fgRows.get(1).getNetQty()), "不能被放大成 150");
    }

    @Test
    @DisplayName("安全库存加在最早行会让「订单已满足」也缺货（补的是安全库存不是订单）")
    void safetyStockCreatesShortageWithoutOrder() {
        demand("SO-SP-11", FG, "10", NEAR);
        SupplyStub.stock.put(FG, new BigDecimal("10"));
        setSafetyStock(FG, "5");

        MrpLine fg = rowsOf(mrpPlanService.netDemand(from, to).getMakeLines(), FG).get(0);

        assertEquals(0, new BigDecimal("5").compareTo(fg.getNetQty()), "10 + 5 − 10 = 5");
    }

    // ---------------------------------------------------------------- 守恒

    @Test
    @DisplayName("合计守恒：Σ净需求 = max(0, Σ需求 + Σ安全 − Σ供给)，含多交期与有日期供给")
    void netSumIsConserved() {
        demand("SO-SP-12", FG, "100", NEAR);
        demand("SO-SP-13", FG, "200", MID);
        demand("SO-SP-14", FG, "300", FAR_DATE);
        SupplyStub.stock.put(FG, new BigDecimal("150"));
        insertWorkOrder(9_993_903L, FG, "100", "0", "0", "RELEASED", MID);

        List<MrpLine> fgRows = rowsOf(mrpPlanService.netDemand(from, to).getMakeLines(), FG);

        BigDecimal sum = fgRows.stream().map(MrpLine::getNetQty).reduce(BigDecimal.ZERO, BigDecimal::add);
        // 600 需求 − (150 库存 + 100 在制) = 350
        assertEquals(0, new BigDecimal("350").compareTo(sum), "逐行截断后合计仍守恒");
        // 150 库存抵掉 NEAR 的 100（剩 50），MID 用 50 库存 + 100 在制抵掉 150（缺 50），FAR 全缺 300
        assertEquals(0, fgRows.get(0).getNetQty().signum(), "NEAR 被库存满足");
        assertEquals(0, new BigDecimal("50").compareTo(fgRows.get(1).getNetQty()), "MID 缺 50");
        assertEquals(0, new BigDecimal("300").compareTo(fgRows.get(2).getNetQty()), "FAR 全缺");
    }

    // ---------------------------------------------------------------- 围栏与落单

    @Test
    @DisplayName("围栏按行判断：围栏 7 时近需求可落单、远需求 FENCED")
    void fenceAppliesPerRow() {
        demand("SO-SP-15", FG, "100", NEAR);
        demand("SO-SP-16", FG, "300", FAR_DATE);
        SupplyStub.stock.put(FG, BigDecimal.ZERO);

        MrpResult plan = mrpPlanService.netDemand(from, to, 7);

        assertEquals(2, plan.getFencedCount(), "FG 与由它展开的 COMP 的远期行都在围栏外");
        assertEquals(2, plan.getReleaseableCount(), "近期的 FG 行与 COMP 行可落单");
    }

    @Test
    @DisplayName("落单不改后续行：落单近需求后，远需求仍缺 300（不会被已计划量抵掉）")
    void releaseDoesNotOffsetLaterRow() {
        demand("SO-SP-17", FG, "100", NEAR);
        demand("SO-SP-18", FG, "300", FAR_DATE);
        SupplyStub.stock.put(FG, BigDecimal.ZERO);

        MrpReleaseResult released = mrpReleaseService.release(request(7));
        assertEquals("PARTIAL", released.getStatus());
        assertEquals(1, released.getMakeOrders().size(), "只落近期那一行");
        assertEquals(0, new BigDecimal("100").compareTo(released.getMakeOrders().get(0).getQuantity()));
        assertTrue(released.getSkipped().stream().anyMatch(s -> "FENCED".equals(s.getReasonCode())));

        // 关掉围栏重查：近需求被新工单对冲成 0，远需求必须原样是 300
        List<MrpLine> fgRows = rowsOf(mrpPlanService.netDemand(from, to, 0).getMakeLines(), FG);
        assertEquals(2, fgRows.size());
        assertEquals(0, fgRows.get(0).getNetQty().signum(), "近需求已被落单的工单对冲");
        assertEquals(0, new BigDecimal("300").compareTo(fgRows.get(1).getNetQty()),
                "远需求不能被近期的已计划量抵减（旧实现的 bug 就在这里）");
        assertEquals(0, fgRows.get(1).getPlannedQty().signum(), "已计划量在远期行不可用");
    }

    // ---------------------------------------------------------------- 辅助

    private MrpReleaseRequest request(Integer fenceDays) {
        MrpReleaseRequest req = new MrpReleaseRequest();
        req.setFrom(from);
        req.setTo(to);
        req.setFenceDays(fenceDays);
        return req;
    }

    private void demand(String orderNo, Long materialId, String qty, LocalDate deliveryDate) {
        SalesDemandLine line = new SalesDemandLine();
        line.setOrderNo(orderNo);
        line.setItemId(materialId);
        line.setMaterialId(materialId);
        line.setMaterialCode("SP-" + materialId);
        line.setMaterialName("拆行物料");
        line.setUnit("件");
        line.setOpenQty(new BigDecimal(qty));
        line.setDeliveryDate(deliveryDate);
        DemandStub.lines.add(line);
    }

    private List<MrpLine> rowsOf(List<MrpLine> lines, Long materialId) {
        return lines.stream().filter(l -> materialId.equals(l.getMaterialId()))
                .sorted((a, b) -> {
                    if (a.getEarliestDate() == null) {
                        return b.getEarliestDate() == null ? 0 : 1;
                    }
                    return b.getEarliestDate() == null ? -1 : a.getEarliestDate().compareTo(b.getEarliestDate());
                })
                .collect(Collectors.toList());
    }

    /** 插入一张工单：可用日 = 完工计划时间（plan_end_time），供给分档按它判断 */
    private void insertWorkOrder(Long id, Long materialId, String plan, String produced, String scrap,
                                 String status, LocalDate availableDate) {
        jdbc.update("INSERT INTO wo_order (id, tenant_id, doc_no, product_material_id, routing_id, plan_qty, "
                        + "produced_qty, scrap_qty, status, plan_end_time, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?, ?, 0, FALSE)",
                id, "WO-SP-" + id, materialId, ROUTING,
                new BigDecimal(plan), new BigDecimal(produced), new BigDecimal(scrap), status,
                LocalDateTime.of(availableDate, java.time.LocalTime.of(18, 0)));
    }

    private void setSafetyStock(Long erpMaterialId, String value) {
        jdbc.update("UPDATE md_material SET safety_stock = ? WHERE erp_material_id = ?",
                new BigDecimal(value), erpMaterialId);
    }

    private void insertMaterial(Long erpMaterialId, String code, String name) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "purchase_price, safety_stock, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, '件', 1, 0, 0, FALSE)",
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
                result.setBizNo("PR-SP-" + String.format("%03d", commands.size()));
                result.setExternalNo(command.getExternalNo());
                result.setStatus("SUBMITTED");
                return result;
            };
        }
    }
}
