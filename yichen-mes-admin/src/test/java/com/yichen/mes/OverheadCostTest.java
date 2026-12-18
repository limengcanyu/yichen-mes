package com.yichen.mes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.execution.config.CostProperties;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.execution.service.WorkOrderOverheadCalculator;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpCostAdjustRequest;
import com.yichen.mes.openapi.dto.ErpCostAdjustResponse;
import com.yichen.mes.openapi.dto.StockWriteRequest;
import com.yichen.mes.openapi.dto.StockWriteResponse;
import com.yichen.mes.openapi.outbox.WorkOrderCompletedHandler;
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

import static org.junit.jupiter.api.Assertions.*;

/**
 * M22-C-2 制造费用（MES 侧）：费用 = 人工 × 附加率，并按「材料 + 人工 + 费用」合价。
 *
 * <p>五个容易错的地方：
 * <ol>
 *   <li>基数必须是人工，不是材料——按料分摊会让贵料工单被摊走无关费用；</li>
 *   <li>附加率 0（默认）时费用就是 0，且**不上送字段**，不能变成「有费用但 0 元」；</li>
 *   <li>没有人工基数时费用为 0，不能按材料算出一笔；</li>
 *   <li>完工入库的请求体必须真的带 `overheadCostAmount`（历史坑：少一个字段就是签名通过、数据静默丢失）；</li>
 *   <li>重估目标要含费用，否则会把已入账的费用冲掉。</li>
 * </ol>
 */
@Import(OverheadCostTest.OverheadStub.class)
@TestPropertySource(properties = {
        "yichen.mes.erp.enabled=true",
        "yichen.mes.erp.default-warehouse-id=1",
        "yichen.mes.erp.default-issue-warehouse-id=1",
        "yichen.mes.erp.default-inbound-price=10",
        "yichen.mes.erp.dispatch-interval-ms=3600000",
        "yichen.mes.erp.material-sync-interval-ms=3600000",
        "yichen.mes.erp.material-sync-enabled=false"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OverheadCostTest extends PostgresIntegrationTest {

    private static final Long WORK_ORDER = 8_993_001L;
    private static final Long TASK = 8_993_002L;
    private static final Long OPERATION = 8_993_010L;
    private static final String DOC_NO = "WO-M22C2-001";

    @Autowired private WorkOrderOverheadCalculator calculator;
    @Autowired private FinishedCostRevaluator revaluator;
    @Autowired private WorkOrderCompletedHandler handler;
    @Autowired private WorkOrderMapper workOrderMapper;
    @Autowired private CostProperties costProperties;
    @Autowired private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        OverheadStub.reset();
        costProperties.setDefaultLaborRate(BigDecimal.ZERO);
        costProperties.setOverheadRate(BigDecimal.ZERO);
        jdbc.update("DELETE FROM wo_work_report");
        jdbc.update("DELETE FROM wo_operation_task");
        jdbc.update("DELETE FROM wo_material_issue_line");
        jdbc.update("DELETE FROM wo_material_issue");
        jdbc.update("DELETE FROM wo_order");
        jdbc.update("DELETE FROM base_operation WHERE id = ?", OPERATION);

        jdbc.update("INSERT INTO wo_order (id, tenant_id, doc_no, product_material_id, routing_id, plan_qty, "
                        + "produced_qty, status, version, deleted) "
                        + "VALUES (?, 1, ?, 1, 1, 10, 10, 'COMPLETED', 0, FALSE)",
                WORK_ORDER, DOC_NO);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, labor_rate, "
                        + "version, deleted) VALUES (?, 1, 'OP-C2', 1, 10, 'OP10', '装配', ?, 0, FALSE)",
                OPERATION, new BigDecimal("10"));
        jdbc.update("INSERT INTO wo_operation_task (id, tenant_id, doc_no, work_order_id, operation_id, seq, plan_qty, "
                        + "status, version, deleted) VALUES (?, 1, 'T-C2', ?, ?, 10, 10, 'FINISHED', 0, FALSE)",
                TASK, WORK_ORDER, OPERATION);
    }

    @AfterEach
    void tearDown() {
        costProperties.setDefaultLaborRate(BigDecimal.ZERO);
        costProperties.setOverheadRate(BigDecimal.ZERO);
        TenantContext.setTenantId(1L);
        TenantContext.clear();
    }

    @Test
    @DisplayName("制造费用 = 人工 × 附加率：人工 20 × 0.2 = 4.00")
    void overheadByLaborBase() {
        costProperties.setOverheadRate(new BigDecimal("0.2"));

        WorkOrderOverheadCalculator.Result result = calculator.evaluate(new BigDecimal("20"));
        assertTrue(result.hasCost());
        assertEquals(0, new BigDecimal("4.0000").compareTo(result.amount()), "20 × 0.2");
        assertEquals(0, new BigDecimal("0.2").compareTo(result.rate()));
    }

    @Test
    @DisplayName("附加率默认 0：费用为 0 且不算「有费用」")
    void zeroRateMeansNoOverhead() {
        WorkOrderOverheadCalculator.Result result = calculator.evaluate(new BigDecimal("20"));
        assertFalse(result.hasCost(), "默认不分摊");
        assertEquals(0, BigDecimal.ZERO.compareTo(result.amount()));
    }

    @Test
    @DisplayName("没有人工基数：即便配了附加率也不产生费用（不按材料算）")
    void noLaborNoOverhead() {
        costProperties.setOverheadRate(new BigDecimal("0.2"));
        WorkOrderOverheadCalculator.Result result = calculator.evaluate(BigDecimal.ZERO);
        assertFalse(result.hasCost());
        assertEquals(0, BigDecimal.ZERO.compareTo(result.amount()));
        assertTrue(result.note(BigDecimal.ZERO, DOC_NO).contains("无人工成本基数"));
    }

    @Test
    @DisplayName("完工入库请求体真的带 overheadCostAmount，并把费用回写工单")
    void completePassesOverheadToErp() {
        costProperties.setOverheadRate(new BigDecimal("0.2"));
        // 材料 3.2（已归集）+ 人工 8（480 分钟 × 1 元/时，费率改 1）→ 费用 1.6
        jdbc.update("INSERT INTO wo_material_issue (id, tenant_id, doc_no, work_order_id, status, version, deleted) "
                + "VALUES (9011, 1, 'MR-M22C2-1', ?, 'ISSUED', 0, FALSE)", WORK_ORDER);
        jdbc.update("INSERT INTO wo_material_issue_line (id, tenant_id, doc_no, issue_id, line_no, material_id, "
                        + "material_code, issue_qty, returned_qty, scrapped_qty, issued_cost_amount, "
                        + "returned_cost_amount, version, deleted) "
                        + "VALUES (9012, 1, 'MR-M22C2-1', 9011, 1, 1, 'C-1', 1, 0, 0, 3.2, 0, 0, FALSE)");
        jdbc.update("UPDATE base_operation SET labor_rate = 1 WHERE id = ?", OPERATION);
        report(TASK, 480);

        OutboxEvent event = new OutboxEvent();
        event.setTopic("WO_COMPLETED");
        event.setPayload(payload());
        handler.handle(event);

        StockWriteRequest sent = OverheadStub.lastInbound;
        assertNotNull(sent, "必须真的发请求");
        assertEquals(0, new BigDecimal("3.2").compareTo(sent.getMaterialCostAmount()));
        assertEquals(0, new BigDecimal("8").compareTo(sent.getLaborCostAmount()));
        assertEquals(0, new BigDecimal("1.6").compareTo(sent.getOverheadCostAmount()),
                "费用字段必须透传，否则 ERP 按缺失分项不参与合价（静默少算）");
        // 回写：分项各存各的
        WorkOrder saved = workOrderMapper.selectById(WORK_ORDER);
        assertEquals(0, new BigDecimal("1.6").compareTo(saved.getOverheadCostAmount()));
        assertEquals(0, new BigDecimal("8").compareTo(saved.getLaborCostAmount()));
    }

    @Test
    @DisplayName("重估目标含费用：材料 3.2 + 人工 8 + 费用 1.6 = 12.8")
    void revalueIncludesOverhead() {
        costProperties.setOverheadRate(new BigDecimal("0.2"));
        jdbc.update("INSERT INTO wo_material_issue (id, tenant_id, doc_no, work_order_id, status, version, deleted) "
                + "VALUES (9011, 1, 'MR-M22C2-1', ?, 'ISSUED', 0, FALSE)", WORK_ORDER);
        jdbc.update("INSERT INTO wo_material_issue_line (id, tenant_id, doc_no, issue_id, line_no, material_id, "
                        + "material_code, issue_qty, returned_qty, scrapped_qty, issued_cost_amount, "
                        + "returned_cost_amount, version, deleted) "
                        + "VALUES (9012, 1, 'MR-M22C2-1', 9011, 1, 1, 'C-1', 1, 0, 0, 3.2, 0, 0, FALSE)");
        jdbc.update("UPDATE base_operation SET labor_rate = 1 WHERE id = ?", OPERATION);
        report(TASK, 480);

        OverheadStub.adjustResponse = adjustResponse("CA-C2-001", new BigDecimal("12.8"));
        FinishedCostRevaluator.Result result = revaluator.revalue(WORK_ORDER);

        assertTrue(result.revalued());
        ErpCostAdjustRequest sent = OverheadStub.lastAdjust;
        assertEquals(0, new BigDecimal("12.8").compareTo(sent.getTargetAmount()),
                "目标总额 = 材料 + 人工 + 费用，漏费用等于把已入账的制造费用冲掉");
        assertEquals(0, new BigDecimal("3.2").compareTo(sent.getMaterialCostAmount()), "分项：材料");
        assertEquals(0, new BigDecimal("8").compareTo(sent.getLaborCostAmount()), "分项：人工");
        assertEquals(0, new BigDecimal("1.6").compareTo(sent.getOverheadCostAmount()), "分项：费用");
        assertEquals(0, new BigDecimal("12.8").compareTo(
                workOrderMapper.selectById(WORK_ORDER).getFinishedCostAmount()));
    }

    // ---------------------------------------------------------------- 辅助

    /** 完工载荷：与 WorkOrderServiceImpl.writeOutbox 产出的字段名一致（含 M22-C-2 新字段） */
    private String payload() {
        try {
            return "{" +
                    "\"orderId\":" + WORK_ORDER + "," +
                    "\"docNo\":\"" + DOC_NO + "\"," +
                    "\"productMaterialId\":1," +
                    "\"producedQty\":10," +
                    "\"status\":\"COMPLETED\"," +
                    "\"materialCostAmount\":3.2," +
                    "\"costPending\":false," +
                    "\"laborCostAmount\":8," +
                    "\"laborMinutes\":480," +
                    "\"overheadCostAmount\":1.6" +
                    "}";
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void report(Long taskId, Integer minutes) {
        long id = System.nanoTime();
        jdbc.update("INSERT INTO wo_work_report (id, tenant_id, doc_no, operation_task_id, qualified_qty, scrap_qty, "
                        + "work_minutes, status, version, deleted) VALUES (?, 1, ?, ?, 1, 0, ?, 'CONFIRMED', 0, FALSE)",
                id, "WR" + id, taskId, minutes);
    }

    private static ErpCostAdjustResponse adjustResponse(String docNo, BigDecimal newAmount) {
        ErpCostAdjustResponse response = new ErpCostAdjustResponse();
        response.setDocNo(docNo);
        response.setWorkOrderNo(DOC_NO);
        response.setStatus("ADJUSTED");
        response.setOldAmount(new BigDecimal("10"));
        response.setNewAmount(newAmount);
        response.setDiffAmount(newAmount.subtract(new BigDecimal("10")));
        response.setSkipped(false);
        return response;
    }

    /** 真实客户端的匿名子类替身（本机 Java 25 下不能 Mockito.mock） */
    @TestConfiguration
    static class OverheadStub {

        static volatile StockWriteRequest lastInbound;
        static volatile ErpCostAdjustRequest lastAdjust;
        static volatile ErpCostAdjustResponse adjustResponse;

        static void reset() {
            lastInbound = null;
            lastAdjust = null;
            adjustResponse = null;
        }

        @Bean
        @Primary
        ErpOpenApiClient stubErpClient(ErpIntegrationProperties properties, ObjectMapper objectMapper) {
            return new ErpOpenApiClient(properties, objectMapper) {
                @Override
                public StockWriteResponse inbound(StockWriteRequest request) {
                    lastInbound = request;
                    StockWriteResponse response = new StockWriteResponse();
                    response.setBizNo("MI-TEST-C2");
                    response.setCostAmount(new BigDecimal("12.8"));
                    return response;
                }

                @Override
                public ErpCostAdjustResponse adjustCost(ErpCostAdjustRequest request) throws ErpCallException {
                    lastAdjust = request;
                    if (adjustResponse == null) {
                        throw new IllegalStateException("测试未设置重估响应");
                    }
                    return adjustResponse;
                }
            };
        }

        @Bean
        @Primary
        com.yichen.mes.execution.stock.MaterialStockPort stubStockPort() {
            return materialId -> null;
        }
    }
}
