package com.yichen.mes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.execution.dto.ReportRequest;
import com.yichen.mes.execution.dto.WorkOrderSerialSummary;
import com.yichen.mes.execution.dto.WorkOrderSerialView;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.OperationTaskService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.execution.stock.MaterialStockPort;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.dto.WorkOrderCompletedPayload;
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

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M66 自制成品序列号采集：完工时逐台给号 → 留痕 → 随 WO_COMPLETED 送 ERP。
 *
 * <p>三条口径（docs/serial-production-design.md）：
 * ① 只对 tracking=SERIAL 的产出物料生效，其它物料传号忽略且不落库；
 * ② 号数必须等于本次完工合格数，校验在状态变更之前，失败时工单不许变 COMPLETED；
 * ③ MES 只留痕，不算在库——payload 的 serialNos 是给 ERP 的唯一输入。
 */
@Import(MesSerialCompleteTest.StockStub.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MesSerialCompleteTest extends PostgresIntegrationTest {

    private static final Long PRODUCT = 8_970_001L;
    private static final Long COMP = 8_970_002L;
    private static final Long ROUTING = 8_970_010L;
    private static final Long OPERATION = 8_970_011L;
    private static final BigDecimal PLAN = new BigDecimal("3");

    @Autowired private BomService bomService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private OperationTaskService taskService;
    @Autowired private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        StockStub.values.clear();
        StockStub.values.put(COMP, new BigDecimal("1000"));
        jdbc.update("DELETE FROM wo_order_serial");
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
        insertMaterial(PRODUCT, "P-800", "序列号整机", "台");
        insertMaterial(COMP, "C-800", "机壳", "件");
        // 倒冲的真实可用量来自本地批次余额（StockPort 只是 ERP 侧在库量），
        // 少这一行报工倒冲会写「需 3 实扣 0」的 FAILED 缺口，后面所有用例都卡在完工校验
        jdbc.update("INSERT INTO tr_batch (id, tenant_id, batch_no, material_id, material_code, batch_type, "
                        + "qty, remaining_qty, status, version, deleted) "
                        + "VALUES (?, 1, 'C-800-20261224-001', ?, 'C-800', 'INCOMING', 200, 200, "
                        + "'AVAILABLE', 0, FALSE)",
                8_970_100L, COMP);
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT202612240001', 'RT-800', '总装', '1.0', ?, 'ACTIVE', 0, FALSE)",
                ROUTING, PRODUCT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "version, deleted) VALUES (?, 1, 'OP202612240001', ?, 10, 'OP10', '装配', 0, FALSE)",
                OPERATION, ROUTING);
    }

    @AfterEach
    void tearDown() {
        StockStub.values.clear();
        TenantContext.clear();
    }

    @Test
    @DisplayName("SERIAL 物料不填号：30043 拒绝，工单仍 IN_PROGRESS、无留痕、无完工事件")
    void missingSerialNosRejected() {
        serialTracked();
        WorkOrder order = readyToComplete();

        var ex = assertThrows(com.yichen.mes.common.BusinessException.class,
                () -> workOrderService.complete(order.getId()));
        assertEquals(30043, ex.getCode());
        assertEquals("IN_PROGRESS", statusOf(order.getId()));
        assertEquals(0, serialCount(), "被拒时不能留下任何留痕");
        assertEquals(0, completedOutboxCount(), "被拒时不能写完工事件");
    }

    @Test
    @DisplayName("个数不符：3 台完工只给 2 个号 → 30044，文案点出「2 与 3」")
    void qtyMismatchRejected() {
        serialTracked();
        WorkOrder order = readyToComplete();

        var ex = assertThrows(com.yichen.mes.common.BusinessException.class,
                () -> workOrderService.complete(order.getId(), false, "SN-A,SN-B"));
        assertEquals(30044, ex.getCode());
        assertTrue(ex.getMessage().contains("2") && ex.getMessage().contains("3"), ex.getMessage());
    }

    @Test
    @DisplayName("正常给 3 个号：3 行留痕 + 完工事件带 serialNos，顺序与填写一致")
    void completeWithSerialNos() {
        serialTracked();
        WorkOrder order = readyToComplete();

        workOrderService.complete(order.getId(), false, "SN-A, SN-B, SN-C");

        assertEquals("COMPLETED", statusOf(order.getId()));
        assertEquals(3, serialCount());
        assertEquals("SN-A,SN-B,SN-C", lastCompletedPayload().getSerialNos(),
                "payload 里的号顺序必须与填写顺序一致，ERP 建桶顺序与用户认知对齐");
        WorkOrderSerialSummary summary = workOrderService.serialSummary(order.getId());
        assertEquals("SERIAL", summary.getTracking());
        assertTrue(summary.isRequired(), "SERIAL 物料的汇总必须告诉前端「要填号」");
        assertEquals(3, summary.getExpectedQty(), "汇总里的应填个数要等于合格数，前端据此实时比对");
        assertEquals(List.of("SN-A", "SN-B", "SN-C"),
                summary.getSerialNos().stream().map(WorkOrderSerialView::getSerialNo).toList());
        assertTrue(summary.getSerialNos().stream().allMatch(v -> v.getReportedAt() != null));
    }

    @Test
    @DisplayName("批内重复：同一个号填两遍 → 30045（不要去重后当成 2 个）")
    void duplicatedWithinBatchRejected() {
        serialTracked();
        WorkOrder order = readyToComplete();

        var ex = assertThrows(com.yichen.mes.common.BusinessException.class,
                () -> workOrderService.complete(order.getId(), false, "SN-A,SN-A,SN-B"));
        assertEquals(30045, ex.getCode());
        assertTrue(ex.getMessage().contains("SN-A"), ex.getMessage());
    }

    @Test
    @DisplayName("跨工单重复：第二张工单报第一张用过的号 → 30045 并点名原工单号")
    void duplicatedAcrossWorkOrdersRejected() {
        serialTracked();
        WorkOrder first = readyToComplete();
        workOrderService.complete(first.getId(), false, "SN-A,SN-B,SN-C");

        WorkOrder second = readyToComplete();
        var ex = assertThrows(com.yichen.mes.common.BusinessException.class,
                () -> workOrderService.complete(second.getId(), false, "SN-C,SN-D,SN-E"));
        assertEquals(30045, ex.getCode());
        assertTrue(ex.getMessage().contains(first.getDocNo()), "要能一眼看出被哪张工单占了：" + ex.getMessage());
        assertEquals(3, serialCount(), "第二张工单被拒后不能插入自己的号");
    }

    @Test
    @DisplayName("非 SERIAL 物料传号：忽略、不落库、payload 无 serialNos（放行交给 ERP 裁决）")
    void nonSerialMaterialIgnoresNos() {
        WorkOrder order = readyToComplete();   // 默认 tracking = NONE

        workOrderService.complete(order.getId(), false, "SN-A,SN-B,SN-C");

        assertEquals("COMPLETED", statusOf(order.getId()));
        assertEquals(0, serialCount());
        assertNull(lastCompletedPayload().getSerialNos());
    }

    @Test
    @DisplayName("超长序列号（65 字符）→ 30046，文案截断显示不糊满屏")
    void overlongSerialRejected() {
        serialTracked();
        WorkOrder order = readyToComplete();
        String longSn = "SN" + "9".repeat(64);

        var ex = assertThrows(com.yichen.mes.common.BusinessException.class,
                () -> workOrderService.complete(order.getId(), false, longSn + ",SN-B,SN-C"));
        assertEquals(30046, ex.getCode());
        assertTrue(ex.getMessage().contains("64"), ex.getMessage());
    }

    @Test
    @DisplayName("混排分隔符：换行 / 逗号 / 分号 / 顿号 / 制表 + 多余空格都能认")
    void mixedSeparatorsParsed() {
        serialTracked();
        WorkOrder order = readyToComplete();

        workOrderService.complete(order.getId(), false, "  SN-A ,\nSN-B;\tSN-C、  ");

        assertEquals("SN-A,SN-B,SN-C", lastCompletedPayload().getSerialNos());
    }

    @Test
    @DisplayName("物料镜像缺失：MES 无法判断是否按号管理 → 放行，payload 不带号，由 ERP 最终裁决")
    void missingMaterialImagePassesThrough() {
        WorkOrder order = readyToComplete();
        // 报工之后才把镜像删掉：模拟「物料刚在 ERP 改成 SERIAL，MES 还没同步」的滞后窗口
        jdbc.update("DELETE FROM md_material WHERE erp_material_id = ?", PRODUCT);

        workOrderService.complete(order.getId(), false, null);

        assertEquals("COMPLETED", statusOf(order.getId()));
        assertNull(lastCompletedPayload().getSerialNos());
        assertTrue(serialCount() == 0);
    }

    @Test
    @DisplayName("合格数为小数（3.5）：一台一个号无从对应 → 30046 且文案写明当前数量")
    void fractionalQtyRejected() {
        serialTracked();
        WorkOrder order = readyToComplete();
        jdbc.update("UPDATE wo_order SET produced_qty = 3.5 WHERE id = ?", order.getId());

        var ex = assertThrows(com.yichen.mes.common.BusinessException.class,
                () -> workOrderService.complete(order.getId(), false, "SN-A,SN-B,SN-C"));
        assertEquals(30046, ex.getCode());
        assertTrue(ex.getMessage().contains("3.5"), ex.getMessage());
    }

    @Test
    @DisplayName("先失败后成功：第一次漏号被拒 → 状态与留痕不变；补号后正常完工")
    void retryAfterFailureSucceeds() {
        serialTracked();
        WorkOrder order = readyToComplete();

        assertThrows(com.yichen.mes.common.BusinessException.class,
                () -> workOrderService.complete(order.getId(), false, "SN-A"));
        assertEquals("IN_PROGRESS", statusOf(order.getId()));
        assertEquals(0, serialCount());

        workOrderService.complete(order.getId(), false, "SN-A,SN-B,SN-C");
        assertEquals("COMPLETED", statusOf(order.getId()));
        assertEquals(3, serialCount());
    }

    @Test
    @DisplayName("部分报废：计划 10 / 合格 3 / 报废 7（planQty=10 由工单携带）→ 只按合格数要 3 个号")
    void onlyQualifiedQtyNeedsSerialNos() {
        serialTracked();
        // 计划 10 全部报完（倒冲按 10 展开已清缺口），事后把结果改成「合格 3 / 报废 7」
        WorkOrder order = readyToComplete(new BigDecimal("10"));
        jdbc.update("UPDATE wo_order SET produced_qty = 3, scrap_qty = 7 WHERE id = ?", order.getId());

        workOrderService.complete(order.getId(), false, "SN-A,SN-B,SN-C");

        assertEquals(3, serialCount());
        assertEquals("SN-A,SN-B,SN-C", lastCompletedPayload().getSerialNos());
    }

    // ---------------------------------------------------------------- 辅助

    /** 产出物料改成按序列号管理（模拟 ERP 物料同步下来的 tracking） */
    private void serialTracked() {
        jdbc.update("UPDATE md_material SET tracking = 'SERIAL' WHERE erp_material_id = ?", PRODUCT);
    }

    private WorkOrder readyToComplete() {
        return readyToComplete(PLAN);
    }

    /** 建工单 → 下达 → 报工满额 → 工序任务完成（等完工） */
    private WorkOrder readyToComplete(BigDecimal planQty) {
        publishBom();
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(PRODUCT);
        order.setRoutingId(ROUTING);
        order.setPlanQty(planQty);
        WorkOrder created = workOrderService.create(order);
        workOrderService.schedule(created.getId());
        workOrderService.release(created.getId());

        OperationTask task = workOrderService.tasks(created.getId()).get(0);
        taskService.dispatch(task.getId(), 1L, null, null);
        taskService.start(task.getId());
        ReportRequest report = new ReportRequest();
        report.setQualifiedQty(planQty);
        report.setScrapQty(BigDecimal.ZERO);
        taskService.report(task.getId(), report);
        taskService.completeTask(task.getId());
        return created;
    }

    private String statusOf(Long orderId) {
        return jdbc.queryForObject("SELECT status FROM wo_order WHERE id = ?", String.class, orderId);
    }

    private int serialCount() {
        return jdbc.queryForObject("SELECT count(*) FROM wo_order_serial WHERE deleted = FALSE", Integer.class);
    }

    private int completedOutboxCount() {
        return jdbc.queryForObject("SELECT count(*) FROM sys_outbox WHERE topic = 'WO_COMPLETED'", Integer.class);
    }

    private WorkOrderCompletedPayload lastCompletedPayload() {
        String raw = jdbc.queryForObject(
                "SELECT payload FROM sys_outbox WHERE topic = 'WO_COMPLETED' ORDER BY id DESC LIMIT 1", String.class);
        try {
            return objectMapper.readValue(raw, WorkOrderCompletedPayload.class);
        } catch (Exception e) {
            throw new IllegalStateException("载荷解析失败", e);
        }
    }

    private void publishBom() {
        if (bomService.findActiveByProduct(PRODUCT) != null) {
            return;
        }
        BomCreateRequest req = new BomCreateRequest();
        req.setCode("BOM-P800");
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
                        + "tracking, version, deleted) VALUES (?, 1, ?, ?, ?, ?, 'NONE', 0, FALSE)",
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
