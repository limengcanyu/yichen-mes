package com.yichen.mes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.execution.config.CostProperties;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.WorkOrderMapper;
import com.yichen.mes.execution.service.WorkOrderLaborCostCalculator;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpCostAdjustRequest;
import com.yichen.mes.openapi.dto.ErpCostAdjustResponse;
import com.yichen.mes.openapi.dto.StockWriteRequest;
import com.yichen.mes.openapi.dto.StockWriteResponse;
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
 * M22-C-1 人工成本归集（MES 侧）：工时 × 工序费率 → 工单人工成本，并把它并入重估目标。
 *
 * <p>四个容易错的地方：
 * <ol>
 *   <li>费率取「工序 → 全局默认 → 不计」三档，全局为 0 时不能算出 NaN 或负数；</li>
 *   <li>工时是选填，缺工时只提示，**不判成本不完整**；</li>
 *   <li>重估目标必须含人工，否则会把已入账的人工冲掉；</li>
 *   <li>已归集金额与目标一致才拒绝重估，金额变了要允许再来一次。</li>
 * </ol>
 */
@Import(LaborCostTest.CostAdjustStub.class)
@TestPropertySource(properties = {
        "yichen.mes.erp.enabled=true",
        "yichen.mes.erp.default-warehouse-id=1",
        "yichen.mes.erp.default-issue-warehouse-id=1",
        // 关掉后台调度，避免定时器与断言抢资源
        "yichen.mes.erp.dispatch-interval-ms=3600000",
        "yichen.mes.erp.material-sync-interval-ms=3600000",
        "yichen.mes.erp.material-sync-enabled=false"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LaborCostTest extends PostgresIntegrationTest {

    private static final Long WORK_ORDER = 8_992_001L;
    private static final Long TASK = 8_992_002L;
    private static final Long OPERATION_A = 8_992_010L;
    private static final Long OPERATION_B = 8_992_011L;

    private static final String DOC_NO = "WO-M22C-001";

    @Autowired private WorkOrderLaborCostCalculator calculator;
    @Autowired private FinishedCostRevaluator revaluator;
    @Autowired private WorkOrderMapper workOrderMapper;
    @Autowired private CostProperties costProperties;
    @Autowired private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        CostAdjustStub.reset();
        costProperties.setDefaultLaborRate(BigDecimal.ZERO);
        jdbc.update("DELETE FROM wo_work_report");
        jdbc.update("DELETE FROM wo_operation_task");
        jdbc.update("DELETE FROM wo_material_issue_line");
        jdbc.update("DELETE FROM wo_material_issue");
        jdbc.update("DELETE FROM wo_order");
        jdbc.update("DELETE FROM base_operation WHERE id IN (?,?)", OPERATION_A, OPERATION_B);

        jdbc.update("INSERT INTO wo_order (id, tenant_id, doc_no, product_material_id, routing_id, plan_qty, "
                        + "produced_qty, status, version, deleted) "
                        + "VALUES (?, 1, ?, 1, 1, 10, 10, 'COMPLETED', 0, FALSE)",
                WORK_ORDER, DOC_NO);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, labor_rate, "
                        + "version, deleted) VALUES (?, 1, 'OP-A', 1, 10, 'OP10', '装配', ?, 0, FALSE)",
                OPERATION_A, new BigDecimal("20"));
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, labor_rate, "
                        + "version, deleted) VALUES (?, 1, 'OP-B', 1, 20, 'OP20', '包装', ?, 0, FALSE)",
                OPERATION_B, new BigDecimal("30"));
        jdbc.update("INSERT INTO wo_operation_task (id, tenant_id, doc_no, work_order_id, operation_id, seq, plan_qty, "
                        + "status, version, deleted) VALUES (?, 1, 'T-A', ?, ?, 10, 10, 'FINISHED', 0, FALSE)",
                TASK, WORK_ORDER, OPERATION_A);
    }

    @AfterEach
    void tearDown() {
        costProperties.setDefaultLaborRate(BigDecimal.ZERO);
        TenantContext.setTenantId(1L);
        TenantContext.clear();
    }

    @Test
    @DisplayName("工时 × 工序费率：60 分钟 × 20 元/时 = 20.00")
    void laborByOperationRate() {
        report(TASK, 60, "CONFIRMED");

        WorkOrderLaborCostCalculator.Result result = calculator.evaluate(order());
        assertTrue(result.hasCost());
        assertEquals(0, new BigDecimal("20.0000").compareTo(result.amount()), "60/60 × 20");
        assertEquals(60, result.minutes());
        assertEquals(0, result.missingCount());
        assertEquals(0, result.unratedMinutes());
    }

    @Test
    @DisplayName("工序费率空走全局默认；全局也 0 时人工为 0 且标记未折算工时")
    void fallbackToDefaultRate() {
        jdbc.update("UPDATE base_operation SET labor_rate = NULL WHERE id = ?", OPERATION_A);

        // 全局默认 12 元/时：120 分钟 → 24.00
        costProperties.setDefaultLaborRate(new BigDecimal("12"));
        report(TASK, 120, "CONFIRMED");
        WorkOrderLaborCostCalculator.Result withDefault = calculator.evaluate(order());
        assertEquals(0, new BigDecimal("24.0000").compareTo(withDefault.amount()), "120/60 × 12");
        assertEquals(0, withDefault.unratedMinutes());

        // 全局也归零：人工 0，但要把「这段时间没算成钱」的分钟数报出来
        costProperties.setDefaultLaborRate(BigDecimal.ZERO);
        WorkOrderLaborCostCalculator.Result unrated = calculator.evaluate(order());
        assertFalse(unrated.hasCost());
        assertEquals(120, unrated.minutes());
        assertEquals(120, unrated.unratedMinutes(), "有工时、费率 0 → 未折算分钟数");
    }

    @Test
    @DisplayName("报工没填工时：只提示，不判成本不完整也不影响金额")
    void missingMinutesIsHintOnly() {
        report(TASK, 60, "CONFIRMED");
        report(TASK, null, "CONFIRMED");

        WorkOrderLaborCostCalculator.Result result = calculator.evaluate(order());
        assertEquals(0, new BigDecimal("20.0000").compareTo(result.amount()), "缺工时那条不产生金额");
        assertEquals(1, result.missingCount(), "缺工时次数要能提示出来");
        assertEquals(60, result.minutes());
    }

    @Test
    @DisplayName("已冲销报工不计入：只算 CONFIRMED")
    void reversedReportExcluded() {
        report(TASK, 60, "CONFIRMED");
        report(TASK, 600, "REVERSED");

        WorkOrderLaborCostCalculator.Result result = calculator.evaluate(order());
        assertEquals(0, new BigDecimal("20.0000").compareTo(result.amount()));
        assertEquals(60, result.minutes());
    }

    @Test
    @DisplayName("重估目标含人工：材料 3.2 + 人工 8 = 11.2，不能只传材料把人工冲掉")
    void revalueIncludesLabor() {
        // 材料净额 3.2：一张已发料的领料单，成本已回填
        jdbc.update("INSERT INTO wo_material_issue (id, tenant_id, doc_no, work_order_id, status, version, deleted) "
                + "VALUES (9001, 1, 'MR-M22C-1', ?, 'ISSUED', 0, FALSE)", WORK_ORDER);
        jdbc.update("INSERT INTO wo_material_issue_line (id, tenant_id, doc_no, issue_id, line_no, material_id, "
                        + "material_code, issue_qty, returned_qty, scrapped_qty, issued_cost_amount, "
                        + "returned_cost_amount, version, deleted) "
                        + "VALUES (9002, 1, 'MR-M22C-1', 9001, 1, 1, 'C-1', 1, 0, 0, 3.2, 0, 0, FALSE)");
        // 人工 8.00：480 分钟 × 1 元/时
        jdbc.update("UPDATE base_operation SET labor_rate = 1 WHERE id = ?", OPERATION_A);
        report(TASK, 480, "CONFIRMED");

        CostAdjustStub.response = adjustResponse("CA-TEST-001", new BigDecimal("11.2"),
                new BigDecimal("10.0"), new BigDecimal("-6.8"));
        FinishedCostRevaluator.Result result = revaluator.revalue(WORK_ORDER);

        assertTrue(result.revalued());
        ErpCostAdjustRequest sent = CostAdjustStub.lastRequest;
        assertNotNull(sent);
        assertEquals(0, new BigDecimal("11.2").compareTo(sent.getTargetAmount()),
                "目标总额 = 材料 + 人工，只传材料会把已入账的人工抹掉");
        assertEquals(0, new BigDecimal("3.2").compareTo(sent.getMaterialCostAmount()), "分项：材料");
        assertEquals(0, new BigDecimal("8").compareTo(sent.getLaborCostAmount()), "分项：人工");
        assertEquals(0, new BigDecimal("11.2").compareTo(
                workOrderMapper.selectById(WORK_ORDER).getFinishedCostAmount()), "落定金额写回工单");
    }

    @Test
    @DisplayName("已归集且金额一致时拒绝重估；金额变了允许再调一次")
    void revalueAllowsChangedAmount() {
        jdbc.update("INSERT INTO wo_material_issue (id, tenant_id, doc_no, work_order_id, status, version, deleted) "
                + "VALUES (9001, 1, 'MR-M22C-1', ?, 'ISSUED', 0, FALSE)", WORK_ORDER);
        jdbc.update("INSERT INTO wo_material_issue_line (id, tenant_id, doc_no, issue_id, line_no, material_id, "
                        + "material_code, issue_qty, returned_qty, scrapped_qty, issued_cost_amount, "
                        + "returned_cost_amount, version, deleted) "
                        + "VALUES (9002, 1, 'MR-M22C-1', 9001, 1, 1, 'C-1', 1, 0, 0, 3.2, 0, 0, FALSE)");
        jdbc.update("UPDATE wo_order SET finished_cost_amount = 3.2 WHERE id = ?", WORK_ORDER);

        // 目标 3.2 = 已归集 3.2：没有重估的必要，抛业务异常让用户知道原因
        com.yichen.mes.common.BusinessException same = assertThrows(
                com.yichen.mes.common.BusinessException.class, () -> revaluator.revalue(WORK_ORDER));
        assertTrue(same.getMessage().contains("无需重估"), same.getMessage());

        // 补报工时后目标变 11.2：与已归集不同，必须允许重估
        jdbc.update("UPDATE base_operation SET labor_rate = 1 WHERE id = ?", OPERATION_A);
        report(TASK, 480, "CONFIRMED");
        CostAdjustStub.response = adjustResponse("CA-TEST-002", new BigDecimal("11.2"),
                new BigDecimal("3.2"), new BigDecimal("7.8"));
        FinishedCostRevaluator.Result again = revaluator.revalue(WORK_ORDER);
        assertTrue(again.revalued(), "金额变了就该再调一次账");
    }

    // ---------------------------------------------------------------- 辅助

    private WorkOrder order() {
        return workOrderMapper.selectById(WORK_ORDER);
    }

    private void report(Long taskId, Integer minutes, String status) {
        long id = System.nanoTime();
        jdbc.update("INSERT INTO wo_work_report (id, tenant_id, doc_no, operation_task_id, qualified_qty, scrap_qty, "
                        + "work_minutes, status, version, deleted) VALUES (?, 1, ?, ?, 1, 0, ?, ?, 0, FALSE)",
                id, "WR" + id, taskId, minutes, status);
    }

    private static ErpCostAdjustResponse adjustResponse(String docNo, BigDecimal newAmount,
                                                        BigDecimal oldAmount, BigDecimal diff) {
        ErpCostAdjustResponse response = new ErpCostAdjustResponse();
        response.setDocNo(docNo);
        response.setWorkOrderNo(DOC_NO);
        response.setStatus("ADJUSTED");
        response.setOldAmount(oldAmount);
        response.setNewAmount(newAmount);
        response.setDiffAmount(diff);
        response.setSkipped(false);
        return response;
    }

    /** 真实客户端的匿名子类替身（本机 Java 25 下不能 Mockito.mock），留下最后一次重估请求做断言 */
    @TestConfiguration
    static class CostAdjustStub {

        static volatile ErpCostAdjustResponse response;
        static volatile ErpCostAdjustRequest lastRequest;

        static void reset() {
            response = null;
            lastRequest = null;
        }

        @Bean
        @Primary
        ErpOpenApiClient stubErpClient(ErpIntegrationProperties properties, ObjectMapper objectMapper) {
            return new ErpOpenApiClient(properties, objectMapper) {
                @Override
                public ErpCostAdjustResponse adjustCost(ErpCostAdjustRequest request) throws ErpCallException {
                    lastRequest = request;
                    if (response == null) {
                        throw new IllegalStateException("测试未设置重估响应");
                    }
                    return response;
                }

                @Override
                public StockWriteResponse inbound(StockWriteRequest request) {
                    throw new IllegalStateException("本用例不应触发入库");
                }
            };
        }

        /** 让 execution 的库存端口在测试里始终「无台账」，避免真去查 ERP */
        @Bean
        @Primary
        com.yichen.mes.execution.stock.MaterialStockPort stubStockPort() {
            return materialId -> null;
        }
    }
}
