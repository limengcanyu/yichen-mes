package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomDetail;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M10-A 组件投入工序：BOM 行绑工序后，倒冲跟着报工的工序走，不再一股脑压在末工序。
 * 存量口径（不挂工序）保持「末工序一次扣完」，由 {@link BackflushTest} 兜回归。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(BomOperationBackflushTest.StockStub.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BomOperationBackflushTest {

    private static final Long PRODUCT = 9_900_001L;
    private static final Long SHELL = 9_900_002L;   // 挂 seq 10
    private static final Long BOLT = 9_900_003L;    // 挂末工序 seq 20
    private static final Long LABEL = 9_900_004L;   // 不挂工序（归末工序）
    private static final Long ROUTING = 9_900_010L;
    private static final Long OP10 = 9_900_011L;
    private static final Long OP20 = 9_900_012L;

    @Autowired private BomService bomService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private OperationTaskService taskService;
    @Autowired private BackflushService backflushService;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        StockStub.values.clear();
        StockStub.values.put(SHELL, new BigDecimal("1000"));
        StockStub.values.put(BOLT, new BigDecimal("1000"));
        StockStub.values.put(LABEL, new BigDecimal("1000"));
        jdbc.update("DELETE FROM wo_backflush");
        jdbc.update("DELETE FROM wo_material_issue_line");
        jdbc.update("DELETE FROM wo_material_issue");
        jdbc.update("DELETE FROM wo_exception_event");
        jdbc.update("DELETE FROM wo_work_report");
        jdbc.update("DELETE FROM wo_operation_task");
        jdbc.update("DELETE FROM wo_order");
        jdbc.update("DELETE FROM tr_batch WHERE material_id IN (?,?,?)", SHELL, BOLT, LABEL);
        jdbc.update("DELETE FROM base_bom_line");
        jdbc.update("DELETE FROM base_bom");
        jdbc.update("DELETE FROM base_operation WHERE id IN (?,?)", OP10, OP20);
        jdbc.update("DELETE FROM base_routing WHERE id = ?", ROUTING);
        jdbc.update("DELETE FROM md_material WHERE erp_material_id IN (?,?,?,?)", PRODUCT, SHELL, BOLT, LABEL);
        insertMaterial(PRODUCT, "P-591", "机柜总成", "台");
        insertMaterial(SHELL, "C-591", "壳体", "件");
        insertMaterial(BOLT, "C-592", "螺栓", "件");
        insertMaterial(LABEL, "C-593", "铭牌", "件");
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                + "product_material_id, status, version, deleted) "
                + "VALUES (?, 1, 'RT202612160009', 'RT-591', '机柜装配', '1.0', ?, 'ACTIVE', 0, FALSE)",
                ROUTING, PRODUCT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, version, deleted) "
                + "VALUES (?, 1, 'OP202612160029', ?, 10, 'OP10', '预装', 0, FALSE)", OP10, ROUTING);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, version, deleted) "
                + "VALUES (?, 1, 'OP202612160030', ?, 20, 'OP20', '总装', 0, FALSE)", OP20, ROUTING);
        insertBatch(SHELL, "C-591-20261216-001", new BigDecimal("1000"));
        insertBatch(BOLT, "C-592-20261216-001", new BigDecimal("1000"));
        insertBatch(LABEL, "C-593-20261216-001", new BigDecimal("1000"));
    }

    @AfterEach
    void tearDown() {
        StockStub.values.clear();
        TenantContext.clear();
    }

    @Test
    @DisplayName("BOM 行保存投入工序，详情回显 seq 与工序名")
    void saveOperationSeqAndEchoName() {
        Long bomId = createBom(true, true, true);
        BomDetail detail = bomService.detail(bomId);

        Map<Long, Integer> seqByMaterial = new HashMap<>();
        Map<Long, String> nameByMaterial = new HashMap<>();
        detail.getLines().forEach(l -> {
            seqByMaterial.put(l.getComponentMaterialId(), l.getOperationSeq());
            nameByMaterial.put(l.getComponentMaterialId(), l.getOperationName());
        });
        assertEquals(10, seqByMaterial.get(SHELL));
        assertEquals("预装", nameByMaterial.get(SHELL));
        assertEquals(20, seqByMaterial.get(BOLT));
        assertEquals("总装", nameByMaterial.get(BOLT));
        assertNull(seqByMaterial.get(LABEL), "不挂工序的行保持为空");
        assertNull(nameByMaterial.get(LABEL));
    }

    @Test
    @DisplayName("BOM 未引用工艺路线却指定投入工序：拒绝保存")
    void rejectOperationSeqWithoutRouting() {
        BomCreateRequest req = baseRequest();
        BomLineRequest line = lineOf(SHELL, "2");
        line.setOperationSeq(10);
        req.setItems(List.of(line));

        BusinessException ex = assertThrows(BusinessException.class, () -> bomService.create(req));
        assertTrue(ex.getMessage().contains("工艺路线"), ex.getMessage());
    }

    @Test
    @DisplayName("投入工序不在路线里：拒绝保存")
    void rejectUnknownOperationSeq() {
        BomCreateRequest req = baseRequest();
        req.setRoutingId(ROUTING);
        BomLineRequest line = lineOf(SHELL, "2");
        line.setOperationSeq(30);
        req.setItems(List.of(line));

        BusinessException ex = assertThrows(BusinessException.class, () -> bomService.create(req));
        assertTrue(ex.getMessage().contains("30"), ex.getMessage());
    }

    @Test
    @DisplayName("中间工序报工只扣挂在它上面的组件")
    void middleOperationDeductsOnlyItsComponents() {
        WorkOrder order = releasedOrder(true, true, true);
        OperationTask op10 = taskOfSeq(order, 10);
        dispatchAndStart(op10);

        WorkReport report = report(op10, "10");
        BackflushRecord record = backflushService.run(report.getId());

        assertEquals("DONE", record.getStatus(), record.getMessage());
        // 壳体 10 × 1 = 10 扣掉，螺栓与铭牌不动
        assertEquals(0, batchRemaining(SHELL).compareTo(new BigDecimal("990.0000")));
        assertEquals(0, batchRemaining(BOLT).compareTo(new BigDecimal("1000")));
        assertEquals(0, batchRemaining(LABEL).compareTo(new BigDecimal("1000")));
        assertEquals(0, backflushQtyOf(SHELL).compareTo(new BigDecimal("10.0000")));
        assertEquals(0, backflushQtyOf(BOLT).compareTo(BigDecimal.ZERO));
    }

    @Test
    @DisplayName("末工序报工扣挂末工序的组件 + 未挂工序的组件，且不重复扣中间工序的")
    void lastOperationDeductsRemaining() {
        WorkOrder order = releasedOrder(true, true, true);
        OperationTask op10 = taskOfSeq(order, 10);
        dispatchAndStart(op10);
        backflushService.run(report(op10, "10").getId());
        // 预装完工，才能开总装
        taskService.completeTask(op10.getId());

        OperationTask op20 = taskOfSeq(order, 20);
        dispatchAndStart(op20);
        BackflushRecord record = backflushService.run(report(op20, "10").getId());

        assertEquals("DONE", record.getStatus(), record.getMessage());
        // 壳体仍是 10（不被二次扣），螺栓 10 × 1 = 10，铭牌 10 × 1 = 10
        assertEquals(0, backflushQtyOf(SHELL).compareTo(new BigDecimal("10.0000")));
        assertEquals(0, backflushQtyOf(BOLT).compareTo(new BigDecimal("10.0000")));
        assertEquals(0, backflushQtyOf(LABEL).compareTo(new BigDecimal("10.0000")));
    }

    @Test
    @DisplayName("存量口径：全部不挂工序时，中间工序报工不产生倒冲流水，末工序一次扣完")
    void legacyBomStillBackflushAtLastOperation() {
        // 三行全部不挂工序：中间工序什么都不扣，末工序一次扣完
        WorkOrder order = releasedOrder(false, false, true);
        OperationTask op10 = taskOfSeq(order, 10);
        dispatchAndStart(op10);
        WorkReport mid = report(op10, "10");

        assertNull(backflushService.run(mid.getId()), "中间工序没有挂组件，不落倒冲流水");
        assertEquals(0, count("wo_backflush"));
        assertEquals(0, batchRemaining(SHELL).compareTo(new BigDecimal("1000")));

        taskService.completeTask(op10.getId());
        OperationTask op20 = taskOfSeq(order, 20);
        dispatchAndStart(op20);
        BackflushRecord record = backflushService.run(report(op20, "10").getId());

        assertEquals("DONE", record.getStatus(), record.getMessage());
        assertEquals(0, backflushQtyOf(SHELL).compareTo(new BigDecimal("10.0000")));
        assertEquals(0, backflushQtyOf(BOLT).compareTo(new BigDecimal("10.0000")));
    }

    // ---------------------------------------------------------------- 辅助

    private Long createBom(boolean shellOnOp10, boolean boltOnOp20, boolean labelUnassigned) {
        BomCreateRequest req = baseRequest();
        req.setRoutingId(ROUTING);
        BomLineRequest shell = lineOf(SHELL, "1");
        if (shellOnOp10) {
            shell.setOperationSeq(10);
        }
        BomLineRequest bolt = lineOf(BOLT, "1");
        if (boltOnOp20) {
            bolt.setOperationSeq(20);
        }
        BomLineRequest label = lineOf(LABEL, "1");
        req.setItems(List.of(shell, bolt, label));
        Long id = bomService.create(req).getHeader().getId();
        bomService.publish(id);
        return id;
    }

    private BomCreateRequest baseRequest() {
        BomCreateRequest req = new BomCreateRequest();
        req.setCode("BOM-P591");
        req.setBomVersion("1.0");
        req.setProductMaterialId(PRODUCT);
        req.setBaseQty(BigDecimal.ONE);
        return req;
    }

    private BomLineRequest lineOf(Long materialId, String qty) {
        BomLineRequest line = new BomLineRequest();
        line.setComponentMaterialId(materialId);
        line.setQtyPer(new BigDecimal(qty));
        line.setLossRate(BigDecimal.ZERO);
        line.setBackflush(true);
        return line;
    }

    private WorkOrder releasedOrder(boolean shellOnOp10, boolean boltOnOp20, boolean labelUnassigned) {
        createBom(shellOnOp10, boltOnOp20, labelUnassigned);
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(PRODUCT);
        order.setRoutingId(ROUTING);
        order.setPlanQty(new BigDecimal("10"));
        WorkOrder created = workOrderService.create(order);
        workOrderService.schedule(created.getId());
        workOrderService.release(created.getId());
        return created;
    }

    private OperationTask taskOfSeq(WorkOrder order, int seq) {
        List<OperationTask> tasks = workOrderService.tasks(order.getId());
        assertFalse(tasks.isEmpty(), "下达后应有工序任务");
        return tasks.stream().filter(t -> t.getSeq() == seq).findFirst()
                .orElseThrow(() -> new AssertionError("缺少工序 " + seq + " 的任务"));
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

    private BigDecimal backflushQtyOf(Long materialId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(l.issue_qty),0) FROM wo_material_issue_line l "
                        + "JOIN wo_material_issue h ON h.id = l.issue_id "
                        + "WHERE h.issue_type = 'BACKFLUSH' AND l.material_id = ?",
                BigDecimal.class, materialId);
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
