package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MaterialIssueCreateRequest;
import com.yichen.mes.execution.dto.MaterialIssueDetail;
import com.yichen.mes.execution.dto.MaterialIssueLineRequest;
import com.yichen.mes.execution.dto.MaterialReturnDetail;
import com.yichen.mes.execution.dto.MaterialReturnRequest;
import com.yichen.mes.execution.dto.MaterialVarianceView;
import com.yichen.mes.execution.dto.ReportRequest;
import com.yichen.mes.execution.entity.BackflushRecord;
import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.entity.WorkReport;
import com.yichen.mes.execution.service.BackflushService;
import com.yichen.mes.execution.service.MaterialIssueService;
import com.yichen.mes.execution.service.MaterialReturnService;
import com.yichen.mes.execution.service.MaterialVarianceService;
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
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M8-E 倒冲负差异与工单用料差异：应耗 vs 实耗（已发 − 已退）。
 * 关键口径：部分退料减少净耗用，但**不减少已倒冲量**，所以不会把缺口重新打开。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(MaterialVarianceTest.StockStub.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MaterialVarianceTest {

    private static final Long PRODUCT = 8_950_001L;
    private static final Long COMP_A = 8_950_002L;
    private static final Long COMP_B = 8_950_003L;
    private static final Long ROUTING = 8_950_010L;
    private static final Long OPERATION = 8_950_011L;
    private static final Long BATCH_A = 8_950_100L;
    private static final Long BATCH_B = 8_950_101L;

    /** 计划 10 × 单耗 2 = 总需求 20 */
    private static final BigDecimal PLAN = new BigDecimal("10");
    private static final BigDecimal DEMAND = new BigDecimal("20");

    @Autowired private BomService bomService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private OperationTaskService taskService;
    @Autowired private BackflushService backflushService;
    @Autowired private MaterialIssueService issueService;
    @Autowired private MaterialReturnService returnService;
    @Autowired private MaterialVarianceService varianceService;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        StockStub.values.clear();
        StockStub.values.put(COMP_A, new BigDecimal("1000"));
        StockStub.values.put(COMP_B, new BigDecimal("1000"));
        jdbc.update("DELETE FROM wo_material_return_line");
        jdbc.update("DELETE FROM wo_material_return");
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
        insertMaterial(PRODUCT, "P-600", "减速箱总成", "台");
        insertMaterial(COMP_A, "C-601", "齿轮", "件");
        insertMaterial(COMP_B, "C-602", "润滑油", "瓶");
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT202612160005', 'RT-600', '总装', '1.0', ?, 'ACTIVE', 0, FALSE)",
                ROUTING, PRODUCT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "version, deleted) VALUES (?, 1, 'OP202612160004', ?, 10, 'OP10', '装配', 0, FALSE)",
                OPERATION, ROUTING);
        insertBatch(BATCH_A, "C-601-20261216-001", COMP_A, "C-601", new BigDecimal("200"));
        insertBatch(BATCH_B, "C-602-20261216-001", COMP_B, "C-602", new BigDecimal("200"));
    }

    @AfterEach
    void tearDown() {
        StockStub.values.clear();
        TenantContext.clear();
    }

    @Test
    @DisplayName("标准即实耗：应耗 20 / 已扣 20 / 净耗 20 / 差异 0")
    void matchWhenConsumedEqualsDemand() {
        WorkOrder order = backflushedOrder();

        MaterialVarianceView view = varianceService.byWorkOrder(order.getId());

        assertEquals("BOM-P600", view.getBomCode());
        assertEquals(1, view.getLines().size());
        MaterialVarianceView.Line line = view.getLines().get(0);
        assertEquals(COMP_A, line.getMaterialId());
        assertEquals(0, line.getDemandQty().compareTo(DEMAND));
        assertEquals(0, line.getIssuedQty().compareTo(DEMAND));
        assertEquals(0, line.getReturnedQty().compareTo(BigDecimal.ZERO));
        assertEquals(0, line.getNetQty().compareTo(DEMAND));
        assertEquals(0, line.getVariance().compareTo(BigDecimal.ZERO));
        assertEquals("MATCH", line.getVerdict());
        assertTrue(line.getBackflush());
        assertTrue(view.getExtraLines().isEmpty());
    }

    @Test
    @DisplayName("部分退料 = 负差异，且不重新打开倒冲缺口")
    void partialReturnKeepsGapClosed() {
        WorkOrder order = backflushedOrder();
        MaterialIssue issue = issueOf(order.getId());
        MaterialIssueDetail detail = issueService.detail(issue.getId());
        MaterialReturnRequest request = new MaterialReturnRequest();
        MaterialReturnRequest.Line line = new MaterialReturnRequest.Line();
        line.setIssueLineId(detail.getLines().get(0).getId());
        line.setQty(new BigDecimal("2"));
        request.setLines(List.of(line));
        MaterialReturnDetail returned = returnService.post(issue.getId(), request);

        MaterialVarianceView view = varianceService.byWorkOrder(order.getId());
        MaterialVarianceView.Line row = view.getLines().get(0);
        assertEquals(0, row.getIssuedQty().compareTo(DEMAND));
        assertEquals(0, row.getReturnedQty().compareTo(new BigDecimal("2")));
        assertEquals(0, row.getNetQty().compareTo(new BigDecimal("18")));
        assertEquals(0, row.getVariance().compareTo(new BigDecimal("-2")));
        assertEquals("UNDER", row.getVerdict());

        // 退料只减净耗用：已倒冲量仍是 20，补领必须认为「没有缺口」
        BackflushRecord done = backflushService.listByWorkOrder(order.getId()).get(0);
        assertEquals("DONE", done.getStatus());
        assertEquals(0, done.getIssuedQty().compareTo(DEMAND));
        assertEquals(0, done.getReturnedQty().compareTo(new BigDecimal("2")));
        assertEquals(0, done.getNetQty().compareTo(new BigDecimal("18")));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> backflushService.supplement(done.getId()));
        assertEquals(ErrorCode.BACKFLUSH_NO_GAP.getCode(), ex.getCode());
        assertNotNull(returned.getHeader().getDocNo());
    }

    @Test
    @DisplayName("BOM 外领料进 extraLines；BOM 组件超领被 30026 拦住（超耗不会凭空出现）")
    void extraMaterialListedAndOverIssueRejected() {
        WorkOrder order = backflushedOrder();
        issueManual(order.getId(), COMP_B, new BigDecimal("2"));

        MaterialVarianceView view = varianceService.byWorkOrder(order.getId());
        assertEquals(1, view.getLines().size(), "BOM 组件只有一行");
        assertEquals(1, view.getExtraLines().size());
        MaterialVarianceView.Extra extra = view.getExtraLines().get(0);
        assertEquals(COMP_B, extra.getMaterialId());
        assertEquals(0, extra.getNetQty().compareTo(new BigDecimal("2")));

        // 标准封顶：BOM 组件累计发料不能超过需求，所以差异方向只会是「少耗」
        BusinessException ex = assertThrows(BusinessException.class,
                () -> issueManual(order.getId(), COMP_A, new BigDecimal("3")));
        assertEquals(ErrorCode.MATERIAL_ISSUE_OVER_REQUIRED.getCode(), ex.getCode());
        MaterialVarianceView again = varianceService.byWorkOrder(order.getId());
        assertEquals("MATCH", again.getLines().get(0).getVerdict(), "被拒的领料不落账，差异仍为 0");
    }

    // ---------------------------------------------------------------- 辅助

    private WorkOrder backflushedOrder() {
        publishBom();
        WorkOrder order = createOrder();
        OperationTask task = firstTask(order);
        taskService.dispatch(task.getId(), 1L, null, null);
        taskService.start(task.getId());
        ReportRequest report = new ReportRequest();
        report.setQualifiedQty(PLAN);
        report.setScrapQty(BigDecimal.ZERO);
        WorkReport saved = taskService.report(task.getId(), report);
        BackflushRecord record = backflushService.run(saved.getId());
        assertEquals("DONE", record.getStatus(), record.getMessage());
        return order;
    }

    private MaterialIssue issueOf(Long workOrderId) {
        List<MaterialIssue> docs = issueService.list();
        return docs.stream()
                .filter(d -> workOrderId.equals(d.getWorkOrderId()) && "BACKFLUSH".equals(d.getIssueType()))
                .findFirst().orElseThrow();
    }

    private void issueManual(Long workOrderId, Long materialId, BigDecimal qty) {
        MaterialIssueCreateRequest request = new MaterialIssueCreateRequest();
        request.setWorkOrderId(workOrderId);
        MaterialIssueLineRequest line = new MaterialIssueLineRequest();
        line.setMaterialId(materialId);
        line.setIssueQty(qty);
        line.setBatchId(materialId.equals(COMP_A) ? BATCH_A : BATCH_B);
        request.setLines(List.of(line));
        MaterialIssueDetail created = issueService.create(request);
        issueService.issue(created.getHeader().getId());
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

    private void insertBatch(Long id, String batchNo, Long materialId, String materialCode, BigDecimal qty) {
        jdbc.update("INSERT INTO tr_batch (id, tenant_id, batch_no, material_id, material_code, batch_type, "
                        + "qty, remaining_qty, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, 'INCOMING', ?, ?, 'AVAILABLE', 0, FALSE)",
                id, batchNo, materialId, materialCode, qty, qty);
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
