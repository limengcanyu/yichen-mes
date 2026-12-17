package com.yichen.mes;

import com.yichen.mes.support.PostgresIntegrationTest;
import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MaterialIssueCreateRequest;
import com.yichen.mes.execution.dto.MaterialIssueLineRequest;
import com.yichen.mes.execution.dto.MaterialReturnRequest;
import com.yichen.mes.execution.dto.ReportRequest;
import com.yichen.mes.execution.entity.BackflushRecord;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.entity.WorkReport;
import com.yichen.mes.execution.service.BackflushGapCalculator;
import com.yichen.mes.execution.service.BackflushService;
import com.yichen.mes.execution.service.MaterialIssueService;
import com.yichen.mes.execution.service.MaterialReturnService;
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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M18 用量口径净额化与倒冲收尾。
 * <p>
 * 口径：净投料 = Σ(issue − returned)。退料会释放倒冲额度、释放累计领料额度，
 * 因此「冲满 → 退料 → 补领」能重新补齐；老口径下这部分缺口补不回来。
 * <p>
 * 顺带锁死两条守卫：补领只能发生在 RELEASED/IN_PROGRESS/ON_HOLD；完工默认拒绝未清缺口（force 才放行且留痕）。
 */
@Import(NetConsumptionTest.StockStub.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NetConsumptionTest extends PostgresIntegrationTest {

    private static final Long PRODUCT = 8_950_001L;
    private static final Long COMP_A = 8_950_002L;
    private static final Long ROUTING = 8_950_010L;
    private static final Long OPERATION = 8_950_011L;
    private static final Long BATCH = 8_950_100L;

    /** 计划 10 × 单耗 2 = 总需求 20 */
    private static final BigDecimal PLAN = new BigDecimal("10");
    private static final BigDecimal DEMAND = new BigDecimal("20");

    @Autowired private BomService bomService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private OperationTaskService taskService;
    @Autowired private BackflushService backflushService;
    @Autowired private BackflushGapCalculator gapCalculator;
    @Autowired private MaterialIssueService issueService;
    @Autowired private MaterialReturnService returnService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        StockStub.values.clear();
        StockStub.values.put(COMP_A, new BigDecimal("1000"));
        jdbc.update("DELETE FROM wo_backflush");
        jdbc.update("DELETE FROM wo_material_return_line");
        jdbc.update("DELETE FROM wo_material_return");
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
        insertMaterial(PRODUCT, "P-600", "泵体总成", "台");
        insertMaterial(COMP_A, "C-601", "密封圈", "件");
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                + "product_material_id, status, version, deleted) "
                + "VALUES (?, 1, 'RT202612170006', 'RT-600', '总装', '1.0', ?, 'ACTIVE', 0, FALSE)",
                ROUTING, PRODUCT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                + "version, deleted) VALUES (?, 1, 'OP202612170006', ?, 10, 'OP10', '装配', 0, FALSE)",
                OPERATION, ROUTING);
    }

    @AfterEach
    void tearDown() {
        StockStub.values.clear();
        TenantContext.clear();
    }

    @Test
    @DisplayName("倒冲冲满后退料：净投料下降、缺口重现，补领能补回且不突破总需求")
    void returnedQtyReopensGapAfterFullBackflush() {
        WorkOrder order = fullOrder();
        BackflushRecord done = lastRecord();
        assertEquals("DONE", done.getStatus(), done.getMessage());
        assertTrue(gapCalculator.gaps(order).isEmpty(), "冲满时不应有缺口");

        Long lineId = issueService.detail(done.getIssueId()).getLines().get(0).getId();
        returnService.post(done.getIssueId(), returnRequest(lineId, "4"));

        List<BackflushGapCalculator.Gap> gaps = gapCalculator.gaps(order);
        assertEquals(1, gaps.size(), "退料后应当重新出现缺口");
        assertEquals(0, gaps.get(0).gap().compareTo(new BigDecimal("4")));

        BackflushRecord again = backflushService.supplement(done.getId());
        assertEquals("DONE", again.getStatus(), again.getMessage());
        assertEquals(0, totalNetIssued().compareTo(DEMAND), "补领后净投料必须回到 BOM 总需求");
        assertTrue(gapCalculator.gaps(order).isEmpty(), "补领后缺口应当消失");
        assertEquals(2, count("wo_material_issue"), "应生成第二张倒冲领料单");
    }

    @Test
    @DisplayName("累计领料校验看净额：退了料之后补领不会被 30026 拦")
    void manualIssueQuotaUsesNetIssued() {
        WorkOrder order = draftOrder();
        Long firstIssue = manualIssue(order, "20", "20");
        Long firstLine = issueService.detail(firstIssue).getLines().get(0).getId();
        returnService.post(firstIssue, returnRequest(firstLine, "5"));

        // 第二张单不登记需求量（现场补领常留空），上限只能来自第一张单登记的 20
        Long secondIssue = createIssue(order, null, "5");
        assertDoesNotThrow(() -> issueService.issue(secondIssue),
                "净额口径下 15 + 5 = 20，恰好到需求；退的 5 必须释放额度");
        assertEquals(0, netOfMaterial(COMP_A).compareTo(new BigDecimal("20")),
                "净投料 = 20 − 5 + 5 = 20");
    }

    @Test
    @DisplayName("工单已完工：补领被 30001 拒绝，不追加投料")
    void supplementRejectedOnCompletedOrder() {
        WorkOrder order = partialOrder();
        BackflushRecord partial = lastRecord();
        assertEquals("PARTIAL", partial.getStatus(), partial.getMessage());
        jdbc.update("UPDATE wo_order SET status = 'COMPLETED' WHERE id = ?", order.getId());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> backflushService.supplement(partial.getId()));
        assertEquals(ErrorCode.WORK_ORDER_STATUS_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已完工"), ex.getMessage());
        assertEquals(1, count("wo_material_issue"), "拒绝补领不应生成新单");
    }

    @Test
    @DisplayName("有未清缺口时完工被 30039 拒绝，消息点名物料与数量")
    void completeBlocksOnBackflushGap() {
        WorkOrder order = partialOrder();
        taskService.completeTask(firstTask(order).getId());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> workOrderService.complete(order.getId()));
        assertEquals(ErrorCode.BACKFLUSH_GAP_ON_COMPLETE.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("C-601"), ex.getMessage());
        assertTrue(ex.getMessage().contains("15"), ex.getMessage());
        assertEquals("IN_PROGRESS", workOrderService.getById(order.getId()).getStatus());
    }

    @Test
    @DisplayName("force 强制完工：放行并写异常事件 + 备注，缺口数据不变")
    void completeForceRecordsGap() {
        WorkOrder order = partialOrder();
        taskService.completeTask(firstTask(order).getId());

        assertDoesNotThrow(() -> workOrderService.complete(order.getId(), true));

        WorkOrder reloaded = workOrderService.getById(order.getId());
        assertEquals("COMPLETED", reloaded.getStatus());
        assertTrue(reloaded.getRemark() != null && reloaded.getRemark().contains("强制完工"),
                reloaded.getRemark());
        Map<String, Object> event = jdbc.queryForMap(
                "SELECT type, description FROM wo_exception_event WHERE type = 'BACKFLUSH_GAP_ON_COMPLETE'");
        assertTrue(String.valueOf(event.get("description")).contains("缺 15"), String.valueOf(event.get("description")));
        // 缺口数据本身不改：事后统计仍能看到这张单是带缺口完工的
        assertEquals(1, gapCalculator.gaps(reloaded).size());
    }

    @Test
    @DisplayName("无缺口的正常完工行为不变，不产生强制完工事件")
    void completeWithoutGapUnchanged() {
        WorkOrder order = fullOrder();
        taskService.completeTask(firstTask(order).getId());

        assertDoesNotThrow(() -> workOrderService.complete(order.getId()));
        assertEquals("COMPLETED", workOrderService.getById(order.getId()).getStatus());
        assertEquals(0, count("wo_exception_event"), "无缺口不应写任何异常事件");
    }

    // ---------------------------------------------------------------- 辅助

    /** 库存一次给足：报工 10 件，倒冲 20 件，DONE */
    private WorkOrder fullOrder() {
        topUpBatch(new BigDecimal("1000"));
        WorkOrder order = releasedOrder();
        OperationTask task = firstTask(order);
        start(task);
        backflushService.run(report(task).getId());
        return order;
    }

    /** 库存只有 5：需求 20，实扣 5，落 PARTIAL（缺口 15） */
    private WorkOrder partialOrder() {
        topUpBatch(new BigDecimal("5"));
        WorkOrder order = releasedOrder();
        OperationTask task = firstTask(order);
        start(task);
        BackflushRecord record = backflushService.run(report(task).getId());
        assertEquals("PARTIAL", record.getStatus(), record.getMessage());
        return order;
    }

    private WorkOrder releasedOrder() {
        publishBom();
        WorkOrder order = draftOrder();
        workOrderService.schedule(order.getId());
        workOrderService.release(order.getId());
        return order;
    }

    private WorkOrder draftOrder() {
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(PRODUCT);
        order.setRoutingId(ROUTING);
        order.setPlanQty(PLAN);
        return workOrderService.create(order);
    }

    private OperationTask firstTask(WorkOrder order) {
        List<OperationTask> tasks = workOrderService.tasks(order.getId());
        assertFalse(tasks.isEmpty(), "下达后应有工序任务");
        return tasks.get(0);
    }

    private void start(OperationTask task) {
        taskService.dispatch(task.getId(), 1L, null, null);
        taskService.start(task.getId());
    }

    private WorkReport report(OperationTask task) {
        ReportRequest request = new ReportRequest();
        request.setQualifiedQty(PLAN);
        request.setScrapQty(BigDecimal.ZERO);
        return taskService.report(task.getId(), request);
    }

    private BackflushRecord lastRecord() {
        List<BackflushRecord> records = backflushService.list(
                com.baomidou.mybatisplus.core.toolkit.Wrappers.<BackflushRecord>lambdaQuery()
                        .orderByDesc(BackflushRecord::getId));
        assertFalse(records.isEmpty(), "应存在倒冲流水");
        return records.get(0);
    }

    private void publishBom() {
        BomCreateRequest req = new BomCreateRequest();
        req.setCode("BOM-P600");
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

    private Long manualIssue(WorkOrder order, String requiredQty, String issueQty) {
        Long id = createIssue(order, requiredQty, issueQty);
        issueService.issue(id);
        return id;
    }

    private Long createIssue(WorkOrder order, String requiredQty, String issueQty) {
        MaterialIssueLineRequest line = new MaterialIssueLineRequest();
        line.setMaterialId(COMP_A);
        line.setMaterialCode("C-601");
        line.setRequiredQty(requiredQty == null ? null : new BigDecimal(requiredQty));
        line.setIssueQty(new BigDecimal(issueQty));
        line.setBatchId(batchId());
        MaterialIssueCreateRequest request = new MaterialIssueCreateRequest();
        request.setWorkOrderId(order.getId());
        request.setLines(List.of(line));
        return issueService.create(request).getHeader().getId();
    }

    private MaterialReturnRequest returnRequest(Long issueLineId, String qty) {
        MaterialReturnRequest.Line line = new MaterialReturnRequest.Line();
        line.setIssueLineId(issueLineId);
        line.setQty(new BigDecimal(qty));
        MaterialReturnRequest request = new MaterialReturnRequest();
        request.setRemark("测试退料");
        request.setLines(List.of(line));
        return request;
    }

    /** 批次唯一索引带 (material, batch_no)，测试里固定一行，余量由用例各自设置 */
    private Long batchId() {
        Long id = jdbc.query("SELECT id FROM tr_batch WHERE material_id = ?",
                rs -> rs.next() ? rs.getLong("id") : null, COMP_A);
        if (id != null) {
            return id;
        }
        jdbc.update("INSERT INTO tr_batch (id, tenant_id, batch_no, material_id, material_code, batch_type, "
                        + "qty, remaining_qty, status, version, deleted) "
                        + "VALUES (?, 1, 'C-601-B1', ?, 'C-601', 'INCOMING', ?, ?, 'AVAILABLE', 0, FALSE)",
                BATCH, COMP_A, new BigDecimal("1000"), new BigDecimal("1000"));
        return BATCH;
    }

    private void topUpBatch(BigDecimal qty) {
        batchId();
        jdbc.update("UPDATE tr_batch SET remaining_qty = ?, qty = ?, status = 'AVAILABLE' WHERE material_id = ?",
                qty, qty, COMP_A);
    }

    /** 分（数量 ×100）存库：issue_qty/returned_qty 都是 DECIMAL(18,4) 的「件」 */
    private BigDecimal totalNetIssued() {
        return jdbc.queryForObject(
                "SELECT COALESCE(SUM(l.issue_qty - COALESCE(l.returned_qty,0)),0) FROM wo_material_issue_line l "
                        + "JOIN wo_material_issue h ON h.id = l.issue_id WHERE h.issue_type = 'BACKFLUSH'",
                BigDecimal.class);
    }

    private BigDecimal netOfMaterial(Long materialId) {
        return jdbc.queryForObject(
                "SELECT COALESCE(SUM(l.issue_qty - COALESCE(l.returned_qty,0)),0) FROM wo_material_issue_line l "
                        + "JOIN wo_material_issue h ON h.id = l.issue_id "
                        + "WHERE h.status = 'ISSUED' AND l.material_id = ?",
                BigDecimal.class, materialId);
    }

    private int count(String table) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return n == null ? 0 : n;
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
