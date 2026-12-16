package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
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
 * M8-D 倒冲差异补领：PARTIAL/FAILED 的缺口按工单累计口径再扣，累计不超 BOM 总需求。
 * 与 BackflushTest 同款约束：倒冲挂报工事务的 afterCommit，测试方法不能加 @Transactional。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(BackflushSupplementTest.StockStub.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BackflushSupplementTest {

    private static final Long PRODUCT = 8_940_001L;
    private static final Long COMP_A = 8_940_002L;
    private static final Long ROUTING = 8_940_010L;
    private static final Long OPERATION = 8_940_011L;

    /** 计划 10 × 单耗 2 = 总需求 20 */
    private static final BigDecimal PLAN = new BigDecimal("10");
    private static final BigDecimal DEMAND = new BigDecimal("20");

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
        jdbc.update("DELETE FROM wo_backflush");
        jdbc.update("DELETE FROM wo_material_issue_line");
        jdbc.update("DELETE FROM wo_material_issue");
        jdbc.update("DELETE FROM wo_exception_event");
        jdbc.update("DELETE FROM wo_work_report");
        jdbc.update("DELETE FROM wo_operation_task");
        jdbc.update("DELETE FROM wo_order");
        jdbc.update("DELETE FROM tr_batch WHERE material_id = ?", COMP_A);
        jdbc.update("DELETE FROM base_bom_line");
        jdbc.update("DELETE FROM base_bom");
        jdbc.update("DELETE FROM base_operation WHERE id = ?", OPERATION);
        jdbc.update("DELETE FROM base_routing WHERE id = ?", ROUTING);
        jdbc.update("DELETE FROM md_material WHERE erp_material_id IN (?,?)", PRODUCT, COMP_A);
        insertMaterial(PRODUCT, "P-500", "泵体总成", "台");
        insertMaterial(COMP_A, "C-501", "密封圈", "件");
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                + "product_material_id, status, version, deleted) "
                + "VALUES (?, 1, 'RT202612160004', 'RT-500', '总装', '1.0', ?, 'ACTIVE', 0, FALSE)",
                ROUTING, PRODUCT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                + "version, deleted) VALUES (?, 1, 'OP202612160003', ?, 10, 'OP10', '装配', 0, FALSE)",
                OPERATION, ROUTING);
        insertBatch("C-501-20261216-001", new BigDecimal("5"));
    }

    @AfterEach
    void tearDown() {
        StockStub.values.clear();
        TenantContext.clear();
    }

    @Test
    @DisplayName("库存补足后补领：缺口 15 一次补齐，状态 DONE，补领量落库")
    void supplementFillsGap() {
        BackflushRecord partial = partialRecord();
        assertEquals(0, batchRemaining().compareTo(BigDecimal.ZERO));
        topUpBatch(new BigDecimal("30"));

        BackflushRecord done = backflushService.supplement(partial.getId());

        assertEquals("DONE", done.getStatus(), done.getMessage());
        assertEquals(0, done.getSupplementedQty().compareTo(new BigDecimal("15")));
        assertNotNull(done.getLastSupplementTime());
        assertTrue(done.getMessage().contains("补齐"), done.getMessage());
        // 首单 5 + 补领 15 = 20，缺口不再留
        assertEquals(0, totalBackflushIssued().compareTo(DEMAND), "累计倒冲量必须等于 BOM 总需求");
        assertEquals(0, batchRemaining().compareTo(new BigDecimal("15")));
        assertEquals(2, count("wo_material_issue"), "应生成第二张倒冲领料单");

        BackflushRecord reloaded = backflushService.getById(partial.getId());
        assertEquals(done.getIssueId(), reloaded.getIssueId(), "流水指向最近一张领料单");
        Map<String, Object> issue = jdbc.queryForMap(
                "SELECT doc_no, issue_type, remark FROM wo_material_issue WHERE id = ?", done.getIssueId());
        assertTrue(String.valueOf(issue.get("remark")).contains("倒冲差异补领"), String.valueOf(issue.get("remark")));
        assertEquals("BACKFLUSH", issue.get("issue_type"));
    }

    @Test
    @DisplayName("库存仍不足：只补到能补的量，记录留 PARTIAL 并写明仍缺多少")
    void supplementPartial() {
        BackflushRecord partial = partialRecord();
        topUpBatch(new BigDecimal("7"));

        BackflushRecord still = backflushService.supplement(partial.getId());

        assertEquals("PARTIAL", still.getStatus());
        assertEquals(0, still.getSupplementedQty().compareTo(new BigDecimal("7")));
        assertTrue(still.getMessage().contains("仍缺 8"), still.getMessage());
        assertEquals(0, totalBackflushIssued().compareTo(new BigDecimal("12")));
        assertEquals(0, batchRemaining().compareTo(BigDecimal.ZERO));
        // 补了一部分就够，不必再开一条缺料事件刷屏
        assertEquals(1, count("wo_exception_event"));
    }

    @Test
    @DisplayName("已全额扣料的流水补领：30036，不产生新单")
    void supplementDoneRejected() {
        BackflushRecord done = fullRecord();
        assertEquals("DONE", done.getStatus());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> backflushService.supplement(done.getId()));
        assertEquals(ErrorCode.BACKFLUSH_NO_GAP.getCode(), ex.getCode());
        assertEquals(1, count("wo_material_issue"));
    }

    @Test
    @DisplayName("完全没有可用批次：30032，流水与单据都不变")
    void supplementNoStockRejected() {
        BackflushRecord partial = partialRecord();
        Long issueIdBefore = partial.getIssueId();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> backflushService.supplement(partial.getId()));
        assertEquals(ErrorCode.MATERIAL_SHORTAGE.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("补领失败"), ex.getMessage());

        BackflushRecord reloaded = backflushService.getById(partial.getId());
        assertEquals("PARTIAL", reloaded.getStatus());
        assertTrue(reloaded.getSupplementedQty() == null
                || reloaded.getSupplementedQty().compareTo(BigDecimal.ZERO) == 0);
        assertEquals(issueIdBefore, reloaded.getIssueId());
        assertEquals(1, count("wo_material_issue"));
    }

    @Test
    @DisplayName("补齐后再补：30036，累计量不突破总需求")
    void cumulativeCapHolds() {
        BackflushRecord partial = partialRecord();
        topUpBatch(new BigDecimal("100"));
        backflushService.supplement(partial.getId());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> backflushService.supplement(partial.getId()));
        assertEquals(ErrorCode.BACKFLUSH_NO_GAP.getCode(), ex.getCode());
        assertEquals(0, totalBackflushIssued().compareTo(DEMAND));
        assertEquals(0, batchRemaining().compareTo(new BigDecimal("85")));
    }

    // ---------------------------------------------------------------- 辅助

    /** 批次只有 5，需求 20：报工 10 后只能扣 5，落 PARTIAL */
    private BackflushRecord partialRecord() {
        publishBom();
        WorkOrder order = createOrder();
        OperationTask task = firstTask(order);
        dispatchAndStart(task);
        WorkReport report = report(task);
        BackflushRecord record = backflushService.run(report.getId());
        assertEquals("PARTIAL", record.getStatus(), record.getMessage());
        return record;
    }

    /** 批次充足：报工后 DONE */
    private BackflushRecord fullRecord() {
        topUpBatch(new BigDecimal("100"));
        publishBom();
        WorkOrder order = createOrder();
        OperationTask task = firstTask(order);
        dispatchAndStart(task);
        return backflushService.run(report(task).getId());
    }

    private WorkOrder createOrder() {
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(PRODUCT);
        order.setRoutingId(ROUTING);
        order.setPlanQty(PLAN);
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

    private WorkReport report(OperationTask task) {
        ReportRequest request = new ReportRequest();
        request.setQualifiedQty(PLAN);
        request.setScrapQty(BigDecimal.ZERO);
        WorkReport report = taskService.report(task.getId(), request);
        assertNotNull(report.getId());
        return report;
    }

    private void publishBom() {
        BomCreateRequest req = new BomCreateRequest();
        req.setCode("BOM-P500");
        req.setBomVersion("1.0");
        req.setProductMaterialId(PRODUCT);
        req.setBaseQty(BigDecimal.ONE);
        BomLineRequest a = new BomLineRequest();
        a.setComponentMaterialId(COMP_A);
        a.setQtyPer(new BigDecimal("2"));
        a.setLossRate(BigDecimal.ZERO);
        a.setIsKey(true);
        a.setBackflush(true);
        req.setItems(List.of(a));
        Long id = bomService.create(req).getHeader().getId();
        bomService.publish(id);
    }

    private void topUpBatch(BigDecimal qty) {
        jdbc.update("UPDATE tr_batch SET remaining_qty = ?, status = 'AVAILABLE' WHERE material_id = ?",
                qty, COMP_A);
    }

    private BigDecimal batchRemaining() {
        return jdbc.queryForObject("SELECT COALESCE(SUM(remaining_qty),0) FROM tr_batch WHERE material_id = ?",
                BigDecimal.class, COMP_A);
    }

    private BigDecimal totalBackflushIssued() {
        return jdbc.queryForObject(
                "SELECT COALESCE(SUM(l.issue_qty),0) FROM wo_material_issue_line l "
                        + "JOIN wo_material_issue h ON h.id = l.issue_id WHERE h.issue_type = 'BACKFLUSH'",
                BigDecimal.class);
    }

    private int count(String table) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return n == null ? 0 : n;
    }

    private void insertBatch(String batchNo, BigDecimal qty) {
        jdbc.update("INSERT INTO tr_batch (id, tenant_id, batch_no, material_id, material_code, batch_type, "
                        + "qty, remaining_qty, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, 'INCOMING', ?, ?, 'AVAILABLE', 0, FALSE)",
                COMP_A + 100, batchNo, COMP_A, "C-" + COMP_A, qty, qty);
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
