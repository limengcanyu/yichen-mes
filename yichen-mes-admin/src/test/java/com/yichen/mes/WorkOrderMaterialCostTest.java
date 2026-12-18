package com.yichen.mes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.execution.dto.MaterialIssueCreateRequest;
import com.yichen.mes.execution.dto.MaterialIssueDetail;
import com.yichen.mes.execution.dto.MaterialIssueLineRequest;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.MaterialIssueService;
import com.yichen.mes.execution.service.WorkOrderMaterialCostCalculator;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.dto.StockWriteRequest;
import com.yichen.mes.openapi.dto.StockWriteResponse;
import com.yichen.mes.openapi.outbox.WorkOrderCompletedHandler;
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
import org.springframework.test.context.TestPropertySource;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M22-A 产成品按工单材料成本定价（MES 侧）：完工载荷归集金额 + 未归集降级。
 * 口径见 ERP docs/finished-goods-material-cost-design.md。
 *
 * 三个容易错的地方（对应用例）：
 *   1. 净额 = 已发 − 已退，**报废不冲减**（报废的料已消耗，是这张工单的损失）；
 *   2. 有一行「有实发量、金额为 0」就整单判未归集，不传半截金额；
 *   3. `costPending=true` 时请求里没有 materialCostAmount，且不能用 0 顶替。
 */
@Import(WorkOrderMaterialCostTest.InboundStub.class)
@TestPropertySource(properties = {
        "yichen.mes.erp.default-issue-warehouse-id=1",
        "yichen.mes.erp.default-warehouse-id=1",
        "yichen.mes.erp.default-inbound-price=10"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkOrderMaterialCostTest extends PostgresIntegrationTest {

    private static final Long PRODUCT = 8_991_001L;
    private static final Long COMP_A = 8_991_002L;
    private static final Long ROUTING = 8_991_010L;
    private static final Long OPERATION = 8_991_011L;
    private static final Long BATCH_A = 8_991_100L;

    private static final BigDecimal PLAN = new BigDecimal("10");
    /** BOM 单耗 2 × 计划 10 = 20，领料总量不能超这个数（30026） */
    private static final BigDecimal DEMAND = new BigDecimal("20");

    @Autowired private BomService bomService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private MaterialIssueService issueService;
    @Autowired private WorkOrderMaterialCostCalculator calculator;
    @Autowired private WorkOrderCompletedHandler completedHandler;
    @Autowired private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        InboundStub.reset();
        InboundStub.balance = new BigDecimal("1000");
        jdbc.update("DELETE FROM wo_material_issue_line");
        jdbc.update("DELETE FROM wo_material_issue");
        jdbc.update("DELETE FROM wo_order");
        jdbc.update("DELETE FROM sys_outbox");
        jdbc.update("DELETE FROM tr_genealogy_edge WHERE work_order_id IS NOT NULL");
        jdbc.update("DELETE FROM tr_batch WHERE material_id = ?", COMP_A);
        jdbc.update("DELETE FROM base_bom_line");
        jdbc.update("DELETE FROM base_bom");
        jdbc.update("DELETE FROM base_operation WHERE id = ?", OPERATION);
        jdbc.update("DELETE FROM base_routing WHERE id = ?", ROUTING);
        jdbc.update("DELETE FROM md_material WHERE erp_material_id IN (?,?)", PRODUCT, COMP_A);
        insertMaterial(PRODUCT, "P-901", "泵体总成", "台");
        insertMaterial(COMP_A, "C-911", "密封圈", "件");
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT202612180001', 'RT-901', '总装', '1.0', ?, 'ACTIVE', 0, FALSE)",
                ROUTING, PRODUCT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "version, deleted) VALUES (?, 1, 'OP202612180001', ?, 10, 'OP10', '装配', 0, FALSE)",
                OPERATION, ROUTING);
        jdbc.update("INSERT INTO tr_batch (id, tenant_id, batch_no, material_id, material_code, batch_type, "
                        + "qty, remaining_qty, status, version, deleted) "
                        + "VALUES (?, 1, 'C-911-BATCH', ?, 'C-911', 'INCOMING', ?, ?, 'AVAILABLE', 0, FALSE)",
                BATCH_A, COMP_A, new BigDecimal("1000"), new BigDecimal("1000"));
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(1L);
        TenantContext.clear();
    }

    @Test
    @DisplayName("净额 = 已发 − 已退：退料扣减进成品成本")
    void netCostIsIssuedMinusReturned() {
        WorkOrder order = createOrder();
        Long issueId = issueManual(order.getId(), DEMAND);
        Long lineId = issueService.detail(issueId).getLines().get(0).getId();
        setCost(lineId, "100", "10");

        WorkOrderMaterialCostCalculator.Result result = calculator.evaluate(order);
        assertTrue(result.complete());
        assertEquals(0, new BigDecimal("90").compareTo(result.netAmount()), "100 − 10 = 90");
    }

    @Test
    @DisplayName("报废不冲减材料成本：料已消耗，损失要由成品承担")
    void scrapDoesNotReduceCost() {
        WorkOrder order = createOrder();
        Long issueId = issueManual(order.getId(), DEMAND);
        Long lineId = issueService.detail(issueId).getLines().get(0).getId();
        setCost(lineId, "100", "0");
        // 报废 2 件：只动 scrapped_qty，不碰成本两列
        jdbc.update("UPDATE wo_material_issue_line SET scrapped_qty = 2 WHERE id = ?", lineId);

        WorkOrderMaterialCostCalculator.Result result = calculator.evaluate(order);
        assertTrue(result.complete());
        assertEquals(0, new BigDecimal("100").compareTo(result.netAmount()),
                "报废不减净额：料已经消耗，成本该由这张工单的成品承担");
    }

    @Test
    @DisplayName("有领料没成本就整单判未归集：不传半截金额")
    void unfilledLineBlocksWholeOrder() {
        WorkOrder order = createOrder();
        // 两张领料单各 10 件：一张已回填 50，一张还没回填
        Long filledId = issueManual(order.getId(), new BigDecimal("10"));
        Long emptyId = issueManual(order.getId(), new BigDecimal("10"));
        Long filledLine = issueService.detail(filledId).getLines().get(0).getId();
        setCost(filledLine, "50", "0");
        assertNotNull(issueService.detail(emptyId));

        WorkOrderMaterialCostCalculator.Result result = calculator.evaluate(order);
        assertFalse(result.complete(), "存在未回填行就不能算完整");
        assertNull(result.netAmount(), "不完整时不得给出金额（调用方也不能按 0 入账）");
        assertEquals(1, result.unfilledLines());
    }

    @Test
    @DisplayName("完工投递把材料成本传给 ERP：total 而非单价，未归集时退回默认价")
    void completedHandlerPassesMaterialCost() {
        InboundStub.response = response("MI-TEST");

        completedHandler.handle(event(payload("WO-M22-001", "90", "false", "10")));
        StockWriteRequest sent = InboundStub.lastRequest;
        assertNotNull(sent);
        assertEquals(0, new BigDecimal("90").compareTo(sent.getMaterialCostAmount()),
                "传总额给 ERP，由 ERP 自己除数量算单价");
        assertNull(sent.getPrice(), "有归集金额时不应再传默认价，否则会盖住成本");

        InboundStub.lastRequest = null;
        completedHandler.handle(event(payload("WO-M22-002", null, "true", "10")));
        StockWriteRequest pending = InboundStub.lastRequest;
        assertNotNull(pending);
        assertNull(pending.getMaterialCostAmount(), "未归集时不得传金额");
        assertEquals(0, new BigDecimal("10").compareTo(pending.getPrice()), "退回默认价暂估");
    }

    // ---------------------------------------------------------------- 辅助

    private void setCost(Long lineId, String issued, String returned) {
        jdbc.update("UPDATE wo_material_issue_line SET issued_cost_amount = ?, returned_cost_amount = ? WHERE id = ?",
                new BigDecimal(issued), new BigDecimal(returned), lineId);
    }

    private String payload(String docNo, String materialCost, String costPending, String producedQty) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("orderId", 1L);
        payload.put("docNo", docNo);
        payload.put("productMaterialId", PRODUCT);
        payload.put("producedQty", new BigDecimal(producedQty));
        payload.put("scrapQty", BigDecimal.ZERO);
        payload.put("qualityStatus", "UNINSPECTED");
        if (materialCost != null) {
            payload.put("materialCostAmount", new BigDecimal(materialCost));
        }
        payload.put("costPending", Boolean.valueOf(costPending));
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private OutboxEvent event(String payload) {
        OutboxEvent event = new OutboxEvent();
        event.setTopic("WO_COMPLETED");
        event.setPayload(payload);
        return event;
    }

    private static StockWriteResponse response(String bizNo) {
        StockWriteResponse response = new StockWriteResponse();
        response.setBizNo(bizNo);
        response.setBalanceQty(new BigDecimal("1000"));
        response.setIdempotent(false);
        return response;
    }

    private WorkOrder createOrder() {
        publishBom();
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(PRODUCT);
        order.setRoutingId(ROUTING);
        order.setPlanQty(PLAN);
        WorkOrder created = workOrderService.create(order);
        workOrderService.schedule(created.getId());
        workOrderService.release(created.getId());
        return created;
    }

    private Long issueManual(Long workOrderId, BigDecimal qty) {
        MaterialIssueCreateRequest request = new MaterialIssueCreateRequest();
        request.setWorkOrderId(workOrderId);
        MaterialIssueLineRequest line = new MaterialIssueLineRequest();
        line.setMaterialId(COMP_A);
        line.setMaterialCode("C-911");
        line.setIssueQty(qty);
        line.setBatchId(BATCH_A);
        request.setLines(List.of(line));
        MaterialIssueDetail created = issueService.create(request);
        issueService.issue(created.getHeader().getId());
        return created.getHeader().getId();
    }

    private void publishBom() {
        BomCreateRequest req = new BomCreateRequest();
        req.setCode("BOM-P901");
        req.setBomVersion("1.0");
        req.setProductMaterialId(PRODUCT);
        req.setBaseQty(BigDecimal.ONE);
        BomLineRequest a = new BomLineRequest();
        a.setComponentMaterialId(COMP_A);
        a.setQtyPer(new BigDecimal("2"));
        a.setLossRate(BigDecimal.ZERO);
        a.setIsKey(true);
        a.setBackflush(false);
        req.setItems(List.of(a));
        Long id = bomService.create(req).getHeader().getId();
        bomService.publish(id);
    }

    private void insertMaterial(Long erpMaterialId, String code, String name, String unit) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "version, deleted) VALUES (?, 1, ?, ?, ?, ?, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name, unit);
    }

    /**
     * 真实客户端的子类替身（本机 Java 25 下 Byte Buddy 不支持 Mockito.mock），
     * 顺带把最后一次入库请求留下来做 DTO 对齐断言。
     */
    @TestConfiguration
    static class InboundStub {

        static volatile StockWriteResponse response;
        static volatile StockWriteRequest lastRequest;
        static volatile BigDecimal balance;

        static void reset() {
            response = null;
            lastRequest = null;
        }

        @Bean
        @Primary
        com.yichen.mes.execution.stock.MaterialStockPort stubStockPort() {
            return materialId -> null;
        }

        @Bean
        @Primary
        ErpOpenApiClient stubErpClient(com.yichen.mes.openapi.config.ErpIntegrationProperties properties,
                                      ObjectMapper objectMapper) {
            return new ErpOpenApiClient(properties, objectMapper) {
                @Override
                public StockWriteResponse inbound(StockWriteRequest request) {
                    lastRequest = request;
                    if (response == null) {
                        throw new IllegalStateException("测试未设置入库响应");
                    }
                    return response;
                }
            };
        }
    }
}
