package com.yichen.mes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.execution.dto.MaterialIssueCreateRequest;
import com.yichen.mes.execution.dto.MaterialIssueDetail;
import com.yichen.mes.execution.dto.MaterialIssueLineRequest;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.MaterialIssueService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpCostAdjustRequest;
import com.yichen.mes.openapi.dto.ErpCostAdjustResponse;
import com.yichen.mes.openapi.service.FinishedCostRevaluator;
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
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M22-B 产成品成本重估（MES 侧）：成本事后补齐后把暂估的成品成本纠正过来。
 *
 * 三个用例对应三条边界：
 *   1. 补齐 → 手工触发，调 ERP 且把金额落回工单；
 *   2. 已归集 → 拒绝，且**不发起 HTTP**（不做无效调用，也不让 ERP 反复重算）；
 *   3. 净额不完整 → 拒绝，且不发 HTTP（半截账比暂估更危险）。
 */
@Import(FinishedCostRevaluationTest.CostAdjustStub.class)
@TestPropertySource(properties = {
        "yichen.mes.erp.enabled=true",
        // 关掉后台调度：本测试只验证「主动触发」这一条路径，避免定时器并发投递干扰
        "yichen.mes.erp.dispatch-interval-ms=3600000",
        "yichen.mes.erp.material-sync-interval-ms=3600000",
        "yichen.mes.erp.material-sync-enabled=false",
        "yichen.mes.erp.default-issue-warehouse-id=1",
        "yichen.mes.erp.default-warehouse-id=1",
        "yichen.mes.erp.default-inbound-price=10"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FinishedCostRevaluationTest extends PostgresIntegrationTest {

    private static final Long PRODUCT = 8_992_001L;
    private static final Long COMP_A = 8_992_002L;
    private static final Long ROUTING = 8_992_010L;
    private static final Long OPERATION = 8_992_011L;
    private static final Long BATCH_A = 8_992_100L;
    private static final BigDecimal DEMAND = new BigDecimal("20");

    @Autowired private BomService bomService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private MaterialIssueService issueService;
    @Autowired private FinishedCostRevaluator revaluator;
    @Autowired private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        CostAdjustStub.reset();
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
        insertMaterial(PRODUCT, "P-902", "泵体总成", "台");
        insertMaterial(COMP_A, "C-912", "密封圈", "件");
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT202612180002', 'RT-902', '总装', '1.0', ?, 'ACTIVE', 0, FALSE)",
                ROUTING, PRODUCT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "version, deleted) VALUES (?, 1, 'OP202612180002', ?, 10, 'OP10', '装配', 0, FALSE)",
                OPERATION, ROUTING);
        jdbc.update("INSERT INTO tr_batch (id, tenant_id, batch_no, material_id, material_code, batch_type, "
                        + "qty, remaining_qty, status, version, deleted) "
                        + "VALUES (?, 1, 'C-912-BATCH', ?, 'C-912', 'INCOMING', ?, ?, 'AVAILABLE', 0, FALSE)",
                BATCH_A, COMP_A, new BigDecimal("1000"), new BigDecimal("1000"));
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(1L);
        TenantContext.clear();
    }

    @Test
    @DisplayName("成本补齐后手工重估：调 ERP 并把金额落回工单")
    void manualRevalueWritesBack() {
        WorkOrder order = completedOrder();
        Long lineId = issueManual(order.getId(), DEMAND);
        setCost(lineId, "100", "0");
        CostAdjustStub.response = response("CA20261218-001", "100");

        FinishedCostRevaluator.Result result = revaluator.revalue(order.getId());

        assertTrue(result.revalued(), "重估成功后应返回 revalued=true");
        assertEquals("CA20261218-001", result.docNo());
        ErpCostAdjustRequest sent = CostAdjustStub.lastRequest;
        assertNotNull(sent, "必须真的调了 ERP");
        assertEquals(order.getDocNo(), sent.getWorkOrderNo());
        assertEquals(0, new BigDecimal("100").compareTo(sent.getMaterialCostAmount()), "传总额不传单价");
        assertTrue(sent.getIdempotencyKey().startsWith("CA:" + order.getDocNo() + ":"),
                "幂等键要带工单号，实际：" + sent.getIdempotencyKey());

        BigDecimal settled = jdbc.queryForObject(
                "SELECT finished_cost_amount FROM wo_order WHERE id = ?", BigDecimal.class, order.getId());
        assertEquals(0, new BigDecimal("100").compareTo(settled), "金额落回工单");
    }

    @Test
    @DisplayName("已归集的工单再调：拒绝且不发起 HTTP")
    void alreadySettledIsRejected() {
        WorkOrder order = completedOrder();
        Long lineId = issueManual(order.getId(), DEMAND);
        setCost(lineId, "100", "0");
        // 已归集金额与当前目标（材料 100 + 人工 0）一致：重估不会改变任何数字，直接拒绝。
        // M22-C-1 起「已归集」不再是终态——补报工会让目标金额变大，那种情况要允许再调一次账
        // （见 LaborCostTest.revalueAllowsChangedAmount）
        jdbc.update("UPDATE wo_order SET finished_cost_amount = 100 WHERE id = ?", order.getId());

        BusinessException e = assertThrows(BusinessException.class, () -> revaluator.revalue(order.getId()));

        assertEquals(30001, e.getCode(), "状态类错误");
        assertTrue(e.getMessage().contains("已与当前归集一致"), "提示要说清为什么拒绝：" + e.getMessage());
        assertEquals(0, CostAdjustStub.calls.get(), "条件不满足时不得发起 HTTP");
    }

    @Test
    @DisplayName("净额仍不完整：拒绝且不发起 HTTP")
    void unfilledCostIsRejected() {
        WorkOrder order = completedOrder();
        issueManual(order.getId(), DEMAND); // 有实发量但金额未回填

        BusinessException e = assertThrows(BusinessException.class, () -> revaluator.revalue(order.getId()));

        assertEquals(30001, e.getCode());
        assertTrue(e.getMessage().contains("未回填"), "要指出卡在哪：" + e.getMessage());
        assertEquals(0, CostAdjustStub.calls.get(), "半截账不能发给 ERP 重估");
    }

    // ---------------------------------------------------------------- 辅助

    private void setCost(Long lineId, String issued, String returned) {
        jdbc.update("UPDATE wo_material_issue_line SET issued_cost_amount = ?, returned_cost_amount = ? WHERE id = ?",
                new BigDecimal(issued), new BigDecimal(returned), lineId);
    }

    /** 建单到已完工：重估只关心「完工 + 有入库」，不重复走报工链路，直接置状态 */
    private WorkOrder completedOrder() {
        publishBom();
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(PRODUCT);
        order.setRoutingId(ROUTING);
        order.setPlanQty(new BigDecimal("10"));
        WorkOrder created = workOrderService.create(order);
        workOrderService.schedule(created.getId());
        workOrderService.release(created.getId());
        jdbc.update("UPDATE wo_order SET status = 'COMPLETED' WHERE id = ?", created.getId());
        return workOrderService.getById(created.getId());
    }

    private Long issueManual(Long workOrderId, BigDecimal qty) {
        MaterialIssueCreateRequest request = new MaterialIssueCreateRequest();
        request.setWorkOrderId(workOrderId);
        MaterialIssueLineRequest line = new MaterialIssueLineRequest();
        line.setMaterialId(COMP_A);
        line.setMaterialCode("C-912");
        line.setIssueQty(qty);
        line.setBatchId(BATCH_A);
        request.setLines(List.of(line));
        MaterialIssueDetail created = issueService.create(request);
        issueService.issue(created.getHeader().getId());
        // 返回的是**领料行** id：成本是行级字段，拿单头 id 去改会一行都改不到
        return issueService.detail(created.getHeader().getId()).getLines().get(0).getId();
    }

    private void publishBom() {
        BomCreateRequest req = new BomCreateRequest();
        req.setCode("BOM-P902");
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

    private static ErpCostAdjustResponse response(String docNo, String amount) {
        ErpCostAdjustResponse resp = new ErpCostAdjustResponse();
        resp.setDocNo(docNo);
        resp.setStatus("ADJUSTED");
        resp.setNewAmount(new BigDecimal(amount));
        resp.setOldAmount(new BigDecimal("10"));
        resp.setDiffAmount(new BigDecimal(amount).subtract(new BigDecimal("10")));
        resp.setSkipped(false);
        return resp;
    }

    /**
     * 真实客户端的子类替身（本机 Java 25 下 Byte Buddy 不支持 Mockito.mock），
     * 顺带记录调了几次，用来断言「条件不满足时一个请求都不发」。
     */
    @TestConfiguration
    static class CostAdjustStub {

        static volatile ErpCostAdjustResponse response;
        static volatile ErpCostAdjustRequest lastRequest;
        static final AtomicInteger calls = new AtomicInteger();

        static void reset() {
            response = null;
            lastRequest = null;
            calls.set(0);
        }

        @Bean
        @Primary
        com.yichen.mes.execution.stock.MaterialStockPort stubStockPort() {
            return materialId -> null;
        }

        @Bean
        @Primary
        ErpOpenApiClient stubErpClient(ErpIntegrationProperties properties, ObjectMapper objectMapper) {
            return new ErpOpenApiClient(properties, objectMapper) {
                @Override
                public ErpCostAdjustResponse adjustCost(ErpCostAdjustRequest request) {
                    calls.incrementAndGet();
                    lastRequest = request;
                    if (response == null) {
                        throw new IllegalStateException("测试未设置重估响应");
                    }
                    return response;
                }
            };
        }
    }
}
