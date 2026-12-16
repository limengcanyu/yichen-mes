package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.execution.dto.ReportRequest;
import com.yichen.mes.execution.entity.BackflushRecord;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.entity.WorkReport;
import com.yichen.mes.execution.service.BackflushService;
import com.yichen.mes.execution.service.OperationTaskService;
import com.yichen.mes.execution.service.WorkOrderService;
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
 * M8-C 倒冲领料：末工序报工后按产出自动扣料，复用领料单链路；缺料不阻塞报工。
 * 注意：不能给测试方法加 @Transactional——倒冲挂在报工事务的 afterCommit 上，永不提交就不会触发。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(BackflushTest.StockStub.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BackflushTest {

    private static final Long PRODUCT = 8_930_001L;
    private static final Long COMP_A = 8_930_002L;
    private static final Long COMP_B = 8_930_003L;
    private static final Long ROUTING = 8_930_010L;
    private static final Long OPERATION = 8_930_011L;
    private static final BigDecimal BATCH_START = new BigDecimal("100.0000");

    @Autowired private BomService bomService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private OperationTaskService taskService;
    @Autowired private BackflushService backflushService;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        StockStub.values.clear();
        StockStub.values.put(COMP_A, new BigDecimal("1000"));
        StockStub.values.put(COMP_B, new BigDecimal("1000"));
        jdbc.update("DELETE FROM wo_backflush");
        jdbc.update("DELETE FROM wo_material_issue_line");
        jdbc.update("DELETE FROM wo_material_issue");
        jdbc.update("DELETE FROM wo_exception_event");
        jdbc.update("DELETE FROM wo_work_report");
        jdbc.update("DELETE FROM wo_operation_task");
        jdbc.update("DELETE FROM wo_order");
        jdbc.update("DELETE FROM tr_batch WHERE material_id IN (?,?)", COMP_A, COMP_B);
        jdbc.update("DELETE FROM base_bom_line");
        jdbc.update("DELETE FROM base_bom");
        jdbc.update("DELETE FROM base_operation WHERE id = ?", OPERATION);
        jdbc.update("DELETE FROM base_routing WHERE id = ?", ROUTING);
        jdbc.update("DELETE FROM md_material WHERE erp_material_id IN (?,?,?)", PRODUCT, COMP_A, COMP_B);
        insertMaterial(PRODUCT, "P-400", "泵体总成", "台");
        insertMaterial(COMP_A, "C-401", "密封圈", "件");
        insertMaterial(COMP_B, "C-402", "螺栓", "件");
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                + "product_material_id, status, version, deleted) "
                + "VALUES (?, 1, 'RT202612160003', 'RT-400', '总装', '1.0', ?, 'ACTIVE', 0, FALSE)",
                ROUTING, PRODUCT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                + "version, deleted) VALUES (?, 1, 'OP202612160002', ?, 10, 'OP10', '装配', 0, FALSE)",
                OPERATION, ROUTING);
        insertBatch(COMP_A, "C-401-20261216-001", BATCH_START);
    }

    @AfterEach
    void tearDown() {
        StockStub.values.clear();
        TenantContext.clear();
    }

    @Test
    @DisplayName("末工序报工触发倒冲：按产出扣批次，生成 MB 单 DONE")
    void reportTriggersBackflush() {
        WorkOrder order = releasedOrder(true, false);
        OperationTask task = firstTask(order);
        dispatchAndStart(task);

        WorkReport report = report(task, "10");
        BackflushRecord record = backflushService.run(report.getId());

        assertEquals("DONE", record.getStatus(), record.getMessage());
        assertNotNull(record.getIssueId());
        // 10 × 2 = 20
        assertEquals(0, batchRemaining(COMP_A).compareTo(new BigDecimal("80.0000")));
        Map<String, Object> issue = jdbc.queryForMap(
                "SELECT doc_no, issue_type, status FROM wo_material_issue WHERE id = ?", record.getIssueId());
        assertTrue(String.valueOf(issue.get("doc_no")).startsWith("MB"), String.valueOf(issue.get("doc_no")));
        assertEquals("BACKFLUSH", issue.get("issue_type"));
        assertEquals("ISSUED", issue.get("status"));
        assertEquals(1, count("wo_backflush"));
    }

    @Test
    @DisplayName("二次报工只扣增量，累计不重复扣料")
    void secondReportOnlyDeductsDelta() {
        WorkOrder order = releasedOrder(true, false);
        OperationTask task = firstTask(order);
        dispatchAndStart(task);

        WorkReport first = report(task, "10");
        backflushService.run(first.getId());
        WorkReport second = report(task, "5");
        BackflushRecord record = backflushService.run(second.getId());

        assertEquals("DONE", record.getStatus(), record.getMessage());
        // 10×2 + 5×2 = 30
        assertEquals(0, batchRemaining(COMP_A).compareTo(new BigDecimal("70.0000")));
        assertEquals(2, count("wo_backflush"));
        BigDecimal issued = jdbc.queryForObject(
                "SELECT COALESCE(SUM(l.issue_qty),0) FROM wo_material_issue_line l "
                        + "JOIN wo_material_issue h ON h.id = l.issue_id WHERE h.issue_type = 'BACKFLUSH'",
                BigDecimal.class);
        assertEquals(0, issued.compareTo(new BigDecimal("30.0000")));
    }

    @Test
    @DisplayName("批次不足：部分扣减 PARTIAL + 缺料异常，报工照常成功")
    void shortBatchPartial() {
        jdbc.update("UPDATE tr_batch SET remaining_qty = 15 WHERE material_id = ?", COMP_A);
        WorkOrder order = releasedOrder(true, false);
        OperationTask task = firstTask(order);
        dispatchAndStart(task);

        WorkReport report = report(task, "10");
        BackflushRecord record = backflushService.run(report.getId());

        assertEquals("PARTIAL", record.getStatus());
        assertTrue(record.getMessage().contains("C-401"), record.getMessage());
        assertEquals(0, batchRemaining(COMP_A).compareTo(BigDecimal.ZERO));
        assertEquals("IN_PROGRESS", workOrderService.getById(order.getId()).getStatus());
        Map<String, Object> event = jdbc.queryForMap(
                "SELECT type, status, description FROM wo_exception_event");
        assertEquals("BACKFLUSH_SHORTAGE", event.get("type"));
        assertEquals("OPEN", event.get("status"));
        assertTrue(String.valueOf(event.get("description")).contains("C-401"));
    }

    @Test
    @DisplayName("未开倒冲的组件不扣料、不进倒冲单")
    void nonBackflushLineUntouched() {
        WorkOrder order = releasedOrder(true, true);
        OperationTask task = firstTask(order);
        dispatchAndStart(task);

        WorkReport report = report(task, "10");
        BackflushRecord record = backflushService.run(report.getId());

        assertEquals("DONE", record.getStatus(), record.getMessage());
        assertEquals(0, batchRemaining(COMP_A).compareTo(new BigDecimal("80.0000")));
        // COMP_B 没有批次、也不应该被扣
        Integer bLines = jdbc.queryForObject(
                "SELECT COUNT(*) FROM wo_material_issue_line l JOIN wo_material_issue h ON h.id = l.issue_id "
                        + "WHERE h.issue_type = 'BACKFLUSH' AND l.material_id = ?", Integer.class, COMP_B);
        assertEquals(0, bLines);
    }

    @Test
    @DisplayName("同一报工重复补倒冲：幂等返回原流水，不产生第二张单")
    void idempotentRetry() {
        WorkOrder order = releasedOrder(true, false);
        OperationTask task = firstTask(order);
        dispatchAndStart(task);

        WorkReport report = report(task, "10");
        BackflushRecord first = backflushService.run(report.getId());
        BackflushRecord again = backflushService.run(report.getId());

        assertEquals(first.getId(), again.getId());
        assertEquals(1, count("wo_backflush"));
        assertEquals(1, count("wo_material_issue"));
        assertEquals(0, batchRemaining(COMP_A).compareTo(new BigDecimal("80.0000")));
    }

    // ---------------------------------------------------------------- 辅助

    private WorkOrder releasedOrder(boolean backflushA, boolean withLineB) {
        publishBom(backflushA, withLineB);
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(PRODUCT);
        order.setRoutingId(ROUTING);
        order.setPlanQty(new BigDecimal("50"));
        WorkOrder created = workOrderService.create(order);
        workOrderService.schedule(created.getId());
        workOrderService.release(created.getId());
        return created;
    }

    private OperationTask firstTask(WorkOrder order) {
        List<OperationTask> tasks = workOrderService.tasks(order.getId());
        assertFalse(tasks.isEmpty(), "下达后应有工序任务");
        return tasks.get(0);
    }

    private void dispatchAndStart(OperationTask task) {
        taskService.dispatch(task.getId(), 1L, null, null);
        taskService.start(task.getId());
    }

    private WorkReport report(OperationTask task, String qty) {
        ReportRequest request = new ReportRequest();
        request.setQualifiedQty(new BigDecimal(qty));
        request.setScrapQty(BigDecimal.ZERO);
        WorkReport report = taskService.report(task.getId(), request);
        assertNotNull(report.getId());
        return report;
    }

    private void publishBom(boolean backflushA, boolean withLineB) {
        BomCreateRequest req = new BomCreateRequest();
        req.setCode("BOM-P400");
        req.setBomVersion("1.0");
        req.setProductMaterialId(PRODUCT);
        req.setBaseQty(BigDecimal.ONE);
        BomLineRequest a = new BomLineRequest();
        a.setComponentMaterialId(COMP_A);
        a.setQtyPer(new BigDecimal("2"));
        a.setLossRate(BigDecimal.ZERO);
        a.setIsKey(true);
        a.setBackflush(backflushA);
        req.setItems(withLineB ? List.of(a, boltLine()) : List.of(a));
        Long id = bomService.create(req).getHeader().getId();
        bomService.publish(id);
    }

    private BomLineRequest boltLine() {
        BomLineRequest b = new BomLineRequest();
        b.setComponentMaterialId(COMP_B);
        b.setQtyPer(new BigDecimal("4"));
        b.setLossRate(BigDecimal.ZERO);
        b.setBackflush(false);
        return b;
    }

    private BigDecimal batchRemaining(Long materialId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(remaining_qty),0) FROM tr_batch WHERE material_id = ?",
                BigDecimal.class, materialId);
    }

    private int count(String table) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return n == null ? 0 : n;
    }

    private void insertBatch(Long materialId, String batchNo, BigDecimal qty) {
        jdbc.update("INSERT INTO tr_batch (id, tenant_id, batch_no, material_id, material_code, batch_type, "
                        + "qty, remaining_qty, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, 'INCOMING', ?, ?, 'AVAILABLE', 0, FALSE)",
                materialId + 100, batchNo, materialId, "C-" + materialId, qty, qty);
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
