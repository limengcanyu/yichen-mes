package com.yichen.mes;

import com.yichen.mes.support.PostgresIntegrationTest;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.execution.dto.FinishedGoodsQuality;
import com.yichen.mes.execution.dto.ReportRequest;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.OperationTaskService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.execution.stock.MaterialStockPort;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.dto.WorkOrderCompletedPayload;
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
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * M8-F 完工回写带质检状态：WO_COMPLETED 载荷要带上成品检验结论，
 * ERP 靠它区分合格 / 让步接收 / 不合格 / 未检验。
 * 口径：优先终检（FINAL），没有终检取最新一张已确认检验单；未确认（CONFIRMED 以外）一律不算。
 */
@Import(FinishedGoodsQualityTest.StockStub.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FinishedGoodsQualityTest extends PostgresIntegrationTest {

    private static final Long PRODUCT = 8_960_001L;
    private static final Long COMP = 8_960_002L;
    private static final Long ROUTING = 8_960_010L;
    private static final Long OPERATION = 8_960_011L;
    private static final Long BATCH = 8_960_100L;
    private static final BigDecimal PLAN = new BigDecimal("5");

    @Autowired private BomService bomService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private OperationTaskService taskService;
    @Autowired private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        StockStub.values.clear();
        StockStub.values.put(COMP, new BigDecimal("1000"));
        jdbc.update("DELETE FROM qa_inspection_item");
        jdbc.update("DELETE FROM qa_ncr");
        jdbc.update("DELETE FROM qa_inspection_order");
        jdbc.update("DELETE FROM sys_outbox");
        jdbc.update("DELETE FROM wo_backflush");
        jdbc.update("DELETE FROM wo_material_issue_line");
        jdbc.update("DELETE FROM wo_material_issue");
        jdbc.update("DELETE FROM wo_work_report");
        jdbc.update("DELETE FROM wo_operation_task");
        jdbc.update("DELETE FROM wo_order");
        jdbc.update("DELETE FROM tr_batch WHERE material_id = ?", COMP);
        jdbc.update("DELETE FROM base_bom_line");
        jdbc.update("DELETE FROM base_bom");
        jdbc.update("DELETE FROM base_operation WHERE id = ?", OPERATION);
        jdbc.update("DELETE FROM base_routing WHERE id = ?", ROUTING);
        jdbc.update("DELETE FROM md_material WHERE erp_material_id IN (?,?)", PRODUCT, COMP);
        insertMaterial(PRODUCT, "P-700", "泵体总成", "台");
        insertMaterial(COMP, "C-700", "密封圈", "件");
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT202612160006', 'RT-700', '总装', '1.0', ?, 'ACTIVE', 0, FALSE)",
                ROUTING, PRODUCT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "version, deleted) VALUES (?, 1, 'OP202612160005', ?, 10, 'OP10', '装配', 0, FALSE)",
                OPERATION, ROUTING);
        jdbc.update("INSERT INTO tr_batch (id, tenant_id, batch_no, material_id, material_code, batch_type, "
                        + "qty, remaining_qty, status, version, deleted) "
                        + "VALUES (?, 1, 'C-700-20261216-001', ?, 'C-700', 'INCOMING', 200, 200, 'AVAILABLE', 0, FALSE)",
                BATCH, COMP);
    }

    @AfterEach
    void tearDown() {
        // 共享 H2 内存库：检验单号按「日期+当日序号」生成，本类造的检验单必须清掉，
        // 否则后续 QualityFlowTest 按 count 取号会撞唯一索引
        jdbc.update("DELETE FROM qa_inspection_item");
        jdbc.update("DELETE FROM qa_ncr");
        jdbc.update("DELETE FROM qa_inspection_order");
        StockStub.values.clear();
        TenantContext.clear();
    }

    @Test
    @DisplayName("没有检验单：载荷为 UNINSPECTED，检验单号为空，完工不被阻塞")
    void noInspectionYieldsUninspected() {
        WorkOrder order = readyToComplete();
        workOrderService.complete(order.getId());

        WorkOrderCompletedPayload payload = lastCompletedPayload();

        assertEquals(order.getDocNo(), payload.getDocNo());
        assertEquals(FinishedGoodsQuality.UNINSPECTED, payload.getQualityStatus());
        assertNull(payload.getInspectionNo());
    }

    @Test
    @DisplayName("M17 完工载荷带生产日期：取实际完工日期（空则当天兜底），供 ERP 按物料保质期算失效日期")
    void completedPayloadCarriesProductionDate() {
        WorkOrder order = readyToComplete();
        workOrderService.complete(order.getId());

        WorkOrderCompletedPayload payload = lastCompletedPayload();

        assertNotNull(payload.getCompletedDate(), "完工载荷必须带生产日期，否则 ERP 批次永远没有效期");
        assertEquals(java.time.LocalDate.now(), payload.getCompletedDate(),
                "完工当天完成，生产日期应为今天（actualEndTime 的日期）");
    }

    @Test
    @DisplayName("终检 PASS 已确认：载荷为 QUALIFIED 并带检验单号")
    void finalInspectionPassYieldsQualified() {
        WorkOrder order = readyToComplete();
        insertInspection(order.getId(), "QI202612179001", "FINAL", "PASS", "CONFIRMED");
        workOrderService.complete(order.getId());

        WorkOrderCompletedPayload payload = lastCompletedPayload();

        assertEquals(FinishedGoodsQuality.QUALIFIED, payload.getQualityStatus());
        assertEquals("QI202612179001", payload.getInspectionNo());
    }

    @Test
    @DisplayName("终检 FAIL 已确认：载荷为 UNQUALIFIED，成品照常入库由 ERP 打标记")
    void finalInspectionFailYieldsUnqualified() {
        WorkOrder order = readyToComplete();
        insertInspection(order.getId(), "QI202612179002", "FINAL", "FAIL", "CONFIRMED");
        workOrderService.complete(order.getId());

        WorkOrderCompletedPayload payload = lastCompletedPayload();

        assertEquals(FinishedGoodsQuality.UNQUALIFIED, payload.getQualityStatus());
        assertEquals("QI202612179002", payload.getInspectionNo());
        assertEquals(0, PLAN.compareTo(payload.getProducedQty()), "结论不影响入库数量");
    }

    @Test
    @DisplayName("终检优先：过程检验更新但终检 PASS → 仍按终检；终检未确认则回落到过程检验")
    void finalInspectionTakesPrecedence() {
        WorkOrder order = readyToComplete();
        insertInspection(order.getId(), "QI202612179003", "FINAL", "PASS", "CONFIRMED");
        insertInspection(order.getId(), "QI202612179004", "PATROL", "FAIL", "CONFIRMED");
        workOrderService.complete(order.getId());
        assertEquals("QI202612179003", lastCompletedPayload().getInspectionNo(), "有终检就只看终检");

        // 没有终检（只有过程检验）→ 回落到最新一张过程检验
        WorkOrder second = readyToComplete();
        insertInspection(second.getId(), "QI202612179005", "PATROL", "PASS", "CONFIRMED");
        workOrderService.complete(second.getId());
        WorkOrderCompletedPayload payload = lastCompletedPayload();
        assertEquals(FinishedGoodsQuality.QUALIFIED, payload.getQualityStatus());
        assertEquals("QI202612179005", payload.getInspectionNo());
    }

    @Test
    @DisplayName("让步接收：载荷为 CONCESSION")
    void concessionYieldsConcession() {
        WorkOrder order = readyToComplete();
        insertInspection(order.getId(), "QI202612179006", "FINAL", "CONCESSION", "CONFIRMED");
        workOrderService.complete(order.getId());

        WorkOrderCompletedPayload payload = lastCompletedPayload();

        assertEquals(FinishedGoodsQuality.CONCESSION, payload.getQualityStatus());
        assertEquals("QI202612179006", payload.getInspectionNo());
    }

    // ---------------------------------------------------------------- 辅助

    /** 建工单 → 下达 → 报工满额 → 工序任务完成（等完工；检验单要在完工前插） */
    private WorkOrder readyToComplete() {
        publishBom();
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(PRODUCT);
        order.setRoutingId(ROUTING);
        order.setPlanQty(PLAN);
        WorkOrder created = workOrderService.create(order);
        workOrderService.schedule(created.getId());
        workOrderService.release(created.getId());

        List<OperationTask> tasks = workOrderService.tasks(created.getId());
        OperationTask task = tasks.get(0);
        taskService.dispatch(task.getId(), 1L, null, null);
        taskService.start(task.getId());
        ReportRequest report = new ReportRequest();
        report.setQualifiedQty(PLAN);
        report.setScrapQty(BigDecimal.ZERO);
        taskService.report(task.getId(), report);
        taskService.completeTask(task.getId());
        return created;
    }

    private WorkOrderCompletedPayload lastCompletedPayload() {
        String raw = jdbc.queryForObject(
                "SELECT payload FROM sys_outbox WHERE topic = 'WO_COMPLETED' ORDER BY id DESC LIMIT 1", String.class);
        assertNotNull(raw, "完工必须写 WO_COMPLETED 事件");
        try {
            return objectMapper.readValue(raw, WorkOrderCompletedPayload.class);
        } catch (Exception e) {
            throw new IllegalStateException("载荷解析失败", e);
        }
    }

    private void insertInspection(Long workOrderId, String docNo, String type, String result, String status) {
        jdbc.update("INSERT INTO qa_inspection_order (id, tenant_id, doc_no, work_order_id, inspection_type, "
                        + "result, inspector_id, inspected_at, version, status, deleted, created_time) "
                        + "VALUES (?, 1, ?, ?, ?, ?, 1, CURRENT_TIMESTAMP, 0, ?, FALSE, CURRENT_TIMESTAMP)",
                Math.abs(docNo.hashCode()), docNo, workOrderId, type, result, status);
    }

    private void publishBom() {
        // 同一测试里可能建多张工单，BOM 只发布一次（编号+版本唯一）
        if (bomService.findActiveByProduct(PRODUCT) != null) {
            return;
        }
        BomCreateRequest req = new BomCreateRequest();
        req.setCode("BOM-P700");
        req.setBomVersion("1.0");
        req.setProductMaterialId(PRODUCT);
        req.setBaseQty(BigDecimal.ONE);
        BomLineRequest line = new BomLineRequest();
        line.setComponentMaterialId(COMP);
        line.setQtyPer(BigDecimal.ONE);
        line.setLossRate(BigDecimal.ZERO);
        line.setBackflush(true);
        req.setItems(List.of(line));
        Long id = bomService.create(req).getHeader().getId();
        bomService.publish(id);
    }

    private void insertMaterial(Long erpMaterialId, String code, String name, String unit) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "version, deleted) VALUES (?, 1, ?, ?, ?, ?, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name, unit);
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
}
