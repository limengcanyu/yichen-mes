package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.execution.dto.MaterialIssueCreateRequest;
import com.yichen.mes.execution.dto.MaterialIssueLineRequest;
import com.yichen.mes.execution.dto.RequirementLine;
import com.yichen.mes.execution.dto.RequirementResult;
import com.yichen.mes.execution.dto.RequirementSkip;
import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.MaterialIssueService;
import com.yichen.mes.execution.service.RequirementPlanService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.execution.stock.MaterialInTransitPort;
import com.yichen.mes.execution.stock.MaterialStockPort;
import com.yichen.mes.framework.config.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M11-A 跨工单净需求汇总。
 * <p>夹具（号段 9_920_*，勿与其它测试类复用）：
 * <pre>
 * ROOT ─┬─ SUB(自制) ×1  ─── BOLT ×3
 *       └─ MAT_A(采购) ×2 损耗 10%
 * </pre>
 * 10 台 → MAT_A = 10×2×1.1 = 22、BOLT = 30、SUB 本身不进需求（由自己的工单生产）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(RequirementPlanTest.StockStub.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RequirementPlanTest {

    private static final Long ROOT = 9_920_001L;
    private static final Long SUB = 9_920_002L;
    private static final Long BOLT = 9_920_003L;
    private static final Long MAT_A = 9_920_004L;
    private static final Long PLAIN = 9_920_005L;

    private static final Long RT_ROOT = 9_920_010L;
    private static final Long RT_SUB = 9_920_011L;
    private static final Long RT_PLAIN = 9_920_012L;

    @Autowired private BomService bomService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private MaterialIssueService issueService;
    @Autowired private RequirementPlanService planService;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        StockStub.values.clear();
        TransitStub.values.clear();
        TransitStub.fail = false;
        jdbc.update("DELETE FROM wo_material_issue_line");
        jdbc.update("DELETE FROM wo_material_issue");
        jdbc.update("DELETE FROM wo_exception_event");
        jdbc.update("DELETE FROM wo_work_report");
        jdbc.update("DELETE FROM wo_operation_task");
        jdbc.update("DELETE FROM wo_order");
        jdbc.update("DELETE FROM base_bom_line");
        jdbc.update("DELETE FROM base_bom");
        jdbc.update("DELETE FROM base_operation WHERE routing_id IN (?,?,?)", RT_ROOT, RT_SUB, RT_PLAIN);
        jdbc.update("DELETE FROM base_routing WHERE id IN (?,?,?)", RT_ROOT, RT_SUB, RT_PLAIN);
        jdbc.update("DELETE FROM md_material WHERE erp_material_id IN (?,?,?,?,?)",
                ROOT, SUB, BOLT, MAT_A, PLAIN);

        insertMaterial(ROOT, "RP-ROOT", "整机", "台", null);
        insertMaterial(SUB, "RP-SUB", "半成品总成", "件", null);
        insertMaterial(BOLT, "RP-BOLT", "螺栓", "件", new BigDecimal("2.00"));
        insertMaterial(MAT_A, "RP-MATA", "铝板", "张", new BigDecimal("5.00"));
        insertMaterial(PLAIN, "RP-PLAIN", "无 BOM 产品", "台", null);

        insertRouting(RT_ROOT, "RT-RP-ROOT", ROOT, 9_920_020L);
        insertRouting(RT_SUB, "RT-RP-SUB", SUB, 9_920_021L);
        insertRouting(RT_PLAIN, "RT-RP-PLAIN", PLAIN, 9_920_022L);

        createBom("BOM-RP-SUB", SUB, RT_SUB, line(BOLT, "3", "0"));
        createBom("BOM-RP-ROOT", ROOT, RT_ROOT, line(SUB, "1", "0"), line(MAT_A, "2", "0.1"));
    }

    @AfterEach
    void tearDown() {
        StockStub.values.clear();
        TransitStub.values.clear();
        TransitStub.fail = false;
        TenantContext.clear();
    }

    @Test
    @DisplayName("只算成品下的直接采购件（含损耗）；自制半成品不进需求，深一层采购件不重复算")
    void directPurchaseOnly() {
        order(ROOT, RT_ROOT, "10");

        RequirementResult result = planService.plan(null, null, null, false);

        assertEquals(1, result.getOrderCount());
        assertEquals(1, result.getLineCount(), "只应有铝板一行：螺栓挂在自制半成品下，由它的工单负责");
        RequirementLine matA = byCode(result).get("RP-MATA");
        assertEquals(0, matA.getDemandQty().compareTo(new BigDecimal("22.0000")));
        assertFalse(byCode(result).containsKey("RP-BOLT"), "半成品下的采购件不能算进父单，否则父子双算");
        assertTrue(result.getSkipped().stream()
                .anyMatch(skip -> "MAKE_NO_ORDER".equals(skip.getReason())
                        && "RP-SUB".equals(skip.getMaterialCode())), "半成品没工单要提示去展开子工单");
    }

    @Test
    @DisplayName("半成品有子工单时，它自己的需求独立计算，不报 MAKE_NO_ORDER")
    void makeComponentCoveredByChildOrder() {
        order(ROOT, RT_ROOT, "10");
        order(SUB, RT_SUB, "20");

        RequirementResult result = planService.plan(null, null, null, false);

        assertEquals(2, result.getOrderCount());
        Map<String, RequirementLine> byCode = byCode(result);
        assertEquals(0, byCode.get("RP-MATA").getDemandQty().compareTo(new BigDecimal("22.0000")));
        assertEquals(0, byCode.get("RP-BOLT").getDemandQty().compareTo(new BigDecimal("60.0000")),
                "螺栓只来自半成品工单：20 × 3");
        assertEquals(1, byCode.get("RP-BOLT").getOrderCount());
        assertTrue(result.getSkipped().isEmpty(), "半成品已有工单，不应再提示：" + result.getSkipped());
    }

    @Test
    @DisplayName("工单引用的 BOM 归档后，需求照常按该版本展开")
    void archivedBomStillExploded() {
        order(ROOT, RT_ROOT, "10");
        bomService.archive(bomService.findActiveByProduct(ROOT).getId());

        RequirementResult result = planService.plan(null, null, null, false);

        assertEquals(0, byCode(result).get("RP-MATA").getDemandQty().compareTo(new BigDecimal("22.0000")));
        assertTrue(result.getSkipped().stream().noneMatch(skip -> "NO_BOM".equals(skip.getReason())));
    }

    @Test
    @DisplayName("同物料多工单累加，orderCount 反映涉及工单数")
    void twoOrdersAggregate() {
        order(ROOT, RT_ROOT, "10");
        order(ROOT, RT_ROOT, "5");

        RequirementResult result = planService.plan(null, null, null, false);

        assertEquals(2, result.getOrderCount());
        RequirementLine matA = byCode(result).get("RP-MATA");
        // 10 × 2 × 1.1 + 5 × 2 × 1.1 = 22 + 11
        assertEquals(0, matA.getDemandQty().compareTo(new BigDecimal("33.0000")));
        assertEquals(2, matA.getOrderCount());
    }

    @Test
    @DisplayName("已发料扣减未出库需求：open = demand − issued，净需求再扣结存")
    void issuedReducesOpenDemand() {
        WorkOrder wo = order(ROOT, RT_ROOT, "10");
        issue(wo.getId(), MAT_A, "10");
        StockStub.values.put(MAT_A, new BigDecimal("5"));

        RequirementLine matA = byCode(planService.plan(null, null, null, false)).get("RP-MATA");
        assertEquals(0, matA.getDemandQty().compareTo(new BigDecimal("22.0000")));
        assertEquals(0, matA.getIssuedQty().compareTo(new BigDecimal("10.0000")));
        assertEquals(0, matA.getOpenDemandQty().compareTo(new BigDecimal("12.0000")));
        assertEquals(0, matA.getNetQty().compareTo(new BigDecimal("7.0000")));
        // 建议金额 = 净需求 × 采购价
        assertEquals(0, matA.getAmount().compareTo(new BigDecimal("35.00")));
    }

    @Test
    @DisplayName("M12-B 建议采购量扣在途：在途够则不再买，不足只补差额")
    void inTransitReducesPurchaseQty() {
        order(ROOT, RT_ROOT, "10");
        StockStub.values.put(MAT_A, new BigDecimal("5"));
        // 未出库需求 22 − 结存 5 = 17
        TransitStub.values.put(MAT_A, new BigDecimal("10"));

        RequirementLine partial = byCode(planService.plan(null, null, null, false)).get("RP-MATA");
        assertEquals(0, partial.getInTransitQty().compareTo(new BigDecimal("10.0000")));
        assertEquals(0, partial.getNetQty().compareTo(new BigDecimal("7.0000")));
        assertEquals(0, partial.getAmount().compareTo(new BigDecimal("35.00")));

        TransitStub.values.put(MAT_A, new BigDecimal("17"));
        RequirementResult covered = planService.plan(null, null, null, false);
        RequirementLine full = byCode(covered).get("RP-MATA");
        assertEquals(0, full.getNetQty().compareTo(BigDecimal.ZERO), "在途补齐后不建议采购");
        assertEquals(0, covered.getShortageCount());
        assertEquals(0, covered.getAmountTotal().compareTo(BigDecimal.ZERO));
    }

    @Test
    @DisplayName("M12-B 在途查不到：建议采购量为 null 且标记在途未知，不当 0 算")
    void inTransitUnknownDegrades() {
        order(ROOT, RT_ROOT, "10");
        StockStub.values.put(MAT_A, new BigDecimal("5"));
        TransitStub.fail = true;

        RequirementResult result = planService.plan(null, null, null, false);
        RequirementLine matA = byCode(result).get("RP-MATA");
        assertNull(matA.getNetQty(), "在途未知时不能给出建议采购量");
        assertTrue(Boolean.TRUE.equals(matA.getInTransitUnknown()));
        assertEquals(1, result.getInTransitUnknownCount());
        assertEquals(0, result.getShortageCount(), "未知不算缺料");
        assertFalse(Boolean.TRUE.equals(matA.getUnknown()), "结存本身是查到的，不能标库存未知");
    }

    @Test
    @DisplayName("红冲的领料单不计入已发料")
    void reversedIssueIgnored() {
        WorkOrder wo = order(ROOT, RT_ROOT, "10");
        MaterialIssue issue = issue(wo.getId(), MAT_A, "10");
        issueService.reverse(issue.getId());
        StockStub.values.put(MAT_A, new BigDecimal("100"));

        RequirementLine matA = byCode(planService.plan(null, null, null, false)).get("RP-MATA");
        assertEquals(0, matA.getIssuedQty().compareTo(BigDecimal.ZERO), "红冲后已发料应归零");
        assertEquals(0, matA.getOpenDemandQty().compareTo(new BigDecimal("22.0000")));
    }

    @Test
    @DisplayName("库存充足时净需求为 0，onlyShortage 过滤掉该行")
    void stockEnoughAndOnlyShortageFilter() {
        order(ROOT, RT_ROOT, "10");
        StockStub.values.put(MAT_A, new BigDecimal("100"));

        RequirementResult all = planService.plan(null, null, null, false);
        assertEquals(1, all.getLineCount());
        assertTrue(all.getLines().stream()
                .allMatch(row -> row.getNetQty().compareTo(BigDecimal.ZERO) == 0));
        assertEquals(0, all.getShortageCount());

        RequirementResult onlyShortage = planService.plan(null, null, null, true);
        assertEquals(0, onlyShortage.getLineCount());
    }

    @Test
    @DisplayName("结存未知：净需求为 null、unknown 为 true，不算缺料")
    void unknownStock() {
        order(ROOT, RT_ROOT, "10");

        RequirementResult result = planService.plan(null, null, null, false);

        assertEquals(1, result.getLineCount());
        assertEquals(1, result.getUnknownCount());
        assertEquals(0, result.getShortageCount());
        result.getLines().forEach(row -> {
            assertTrue(row.getUnknown());
            assertNull(row.getNetQty());
            assertNull(row.getAmount());
        });
    }

    @Test
    @DisplayName("无 BOM 工单进 skipped，已完工工单不进需求池")
    void noBomSkippedAndCompletedExcluded() {
        WorkOrder noBom = order(PLAIN, RT_PLAIN, "3");
        WorkOrder done = order(ROOT, RT_ROOT, "10");
        jdbc.update("UPDATE wo_order SET status = 'COMPLETED' WHERE id = ?", done.getId());

        RequirementResult result = planService.plan(null, null, null, false);

        assertEquals(1, result.getOrderCount(), "已完工工单不再产生需求");
        assertEquals(0, result.getLineCount());
        List<RequirementSkip> noBomSkips = result.getSkipped().stream()
                .filter(skip -> "NO_BOM".equals(skip.getReason())).toList();
        assertEquals(1, noBomSkips.size());
        assertEquals(noBom.getDocNo(), noBomSkips.get(0).getOrderDocNo());
    }

    // ---------------------------------------------------------------- 辅助

    private Map<String, RequirementLine> byCode(RequirementResult result) {
        Map<String, RequirementLine> map = new HashMap<>();
        result.getLines().forEach(row -> map.put(row.getMaterialCode(), row));
        return map;
    }

    private WorkOrder order(Long productId, Long routingId, String qty) {
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(productId);
        order.setRoutingId(routingId);
        order.setPlanQty(new BigDecimal(qty));
        WorkOrder created = workOrderService.create(order);
        workOrderService.schedule(created.getId());
        return created;
    }

    private MaterialIssue issue(Long workOrderId, Long materialId, String qty) {
        MaterialIssueCreateRequest req = new MaterialIssueCreateRequest();
        req.setWorkOrderId(workOrderId);
        MaterialIssueLineRequest line = new MaterialIssueLineRequest();
        line.setMaterialId(materialId);
        line.setIssueQty(new BigDecimal(qty));
        req.setLines(List.of(line));
        MaterialIssue created = issueService.create(req).getHeader();
        issueService.issue(created.getId());
        return created;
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

    private void insertRouting(Long id, String code, Long productId, Long opId) {
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, '1.0', ?, 'ACTIVE', 0, FALSE)",
                id, "RT" + id, code, code, productId);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, version, deleted) "
                        + "VALUES (?, 1, ?, ?, 10, 'OP10', '加工', 0, FALSE)",
                opId, "OP" + opId, id);
    }

    private void insertMaterial(Long erpMaterialId, String code, String name, String unit,
                                BigDecimal purchasePrice) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "purchase_price, version, deleted) VALUES (?, 1, ?, ?, ?, ?, ?, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name, unit, purchasePrice);
    }

    @TestConfiguration
    static class StockStub {

        static final Map<Long, BigDecimal> values = new HashMap<>();

        @Bean
        @Primary
        MaterialStockPort stubStockPort() {
            return values::get;
        }
    }

    @TestConfiguration
    static class TransitStub {

        static final Map<Long, BigDecimal> values = new HashMap<>();
        static boolean fail = false;

        @Bean
        @Primary
        MaterialInTransitPort stubInTransitPort() {
            return materialIds -> {
                if (fail) {
                    throw new IllegalStateException("模拟 ERP 不可用");
                }
                Map<Long, BigDecimal> result = new HashMap<>();
                for (Long materialId : materialIds) {
                    BigDecimal value = values.get(materialId);
                    if (value != null) {
                        result.put(materialId, value);
                    }
                }
                return result;
            };
        }
    }
}
