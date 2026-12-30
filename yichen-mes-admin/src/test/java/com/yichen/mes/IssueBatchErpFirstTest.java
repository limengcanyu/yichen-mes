package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MaterialIssueCreateRequest;
import com.yichen.mes.execution.dto.MaterialIssueDetail;
import com.yichen.mes.execution.dto.MaterialIssueLineRequest;
import com.yichen.mes.execution.dto.ReportRequest;
import com.yichen.mes.execution.entity.BackflushRecord;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.entity.WorkReport;
import com.yichen.mes.execution.service.BackflushService;
import com.yichen.mes.execution.service.MaterialIssueService;
import com.yichen.mes.execution.service.OperationTaskService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.execution.stock.MaterialStockPort;
import com.yichen.mes.execution.trace.BatchAllocation;
import com.yichen.mes.execution.trace.ErpBatchScope;
import com.yichen.mes.execution.trace.ErpBatchScopePort;
import com.yichen.mes.execution.trace.ErpBatchSnapshot;
import com.yichen.mes.execution.trace.ErpBatchSource;
import com.yichen.mes.execution.trace.MaterialConsumePort;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.support.PostgresIntegrationTest;
import com.yichen.mes.trace.entity.Batch;
import com.yichen.mes.trace.service.BatchService;
import com.yichen.mes.trace.service.ErpBatchMirrorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.Ordered;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M123 ERP 优先的批次分配。口径见 {@code docs/issue-batch-erp-first-design.md}。
 *
 * <p>要锁死的核心事实：<b>「本地有」不算有，「ERP 有」才算有</b>。
 * 真机 {@code MB202612170002} 就是本地自造批次（{@code source=MANUAL}、ERP 无此桶）被倒冲选中 →
 * ERP 按批号精确扣桶报 30001 → M111 降级也不够 → DEAD → M122 撤销又把料回补到假批次上。
 *
 * <p>桩用 {@code @TestConfiguration} + {@code @Primary} 覆写 {@link ErpBatchSource}（AGENTS 坑 26：
 * 本机 JDK 上 Mockito inline 会连 Spring 上下文一起弄挂）。
 */
@Import(IssueBatchErpFirstTest.ErpBatchStub.class)
class IssueBatchErpFirstTest extends PostgresIntegrationTest {

    private static final Long PRODUCT = 9_310_001L;
    private static final Long COMP_A = 9_310_002L;
    private static final Long ROUTING = 9_310_010L;
    private static final Long OPERATION = 9_310_011L;

    /** 本地自造批次：ERP 里从来没有这个桶 */
    private static final String MANUAL_BATCH = "C-931-20261216-9001";

    /** ERP 真桶 */
    private static final String ERP_BATCH = "C-931-20261226-0001";

    @Autowired
    private BomService bomService;

    @Autowired
    private WorkOrderService workOrderService;

    @Autowired
    private OperationTaskService taskService;

    @Autowired
    private BackflushService backflushService;

    @Autowired
    private MaterialIssueService materialIssueService;

    @Autowired
    private BatchService batchService;

    @Autowired
    private ErpBatchMirrorService mirrorService;

    @Autowired
    private ErpBatchScopePort scopePort;

    @Autowired
    private MaterialConsumePort consumePort;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        ErpBatchStub.reset();
        jdbc.update("DELETE FROM sys_outbox");
        jdbc.update("DELETE FROM wo_material_issue_line");
        jdbc.update("DELETE FROM wo_material_issue");
        jdbc.update("DELETE FROM wo_backflush");
        jdbc.update("DELETE FROM wo_exception_event");
        jdbc.update("DELETE FROM wo_work_report");
        jdbc.update("DELETE FROM wo_operation_task");
        jdbc.update("DELETE FROM wo_order");
        jdbc.update("DELETE FROM tr_genealogy_edge");
        jdbc.update("DELETE FROM tr_batch WHERE material_id IN (?,?)", COMP_A, PRODUCT);
        jdbc.update("DELETE FROM base_bom_line");
        jdbc.update("DELETE FROM base_bom");
        jdbc.update("DELETE FROM base_operation WHERE id = ?", OPERATION);
        jdbc.update("DELETE FROM base_routing WHERE id = ?", ROUTING);
        jdbc.update("DELETE FROM md_material WHERE erp_material_id IN (?,?)", PRODUCT, COMP_A);
        insertMaterial(PRODUCT, "P-931", "泵体", "台");
        insertMaterial(COMP_A, "C-931", "密封圈", "件");
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT202612300001', 'RT-931', '总装', '1.0', ?, 'ACTIVE', 0, FALSE)",
                ROUTING, PRODUCT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "version, deleted) VALUES (?, 1, 'OP202612300001', ?, 10, 'OP10', '装配', 0, FALSE)",
                OPERATION, ROUTING);
    }

    @AfterEach
    void tearDown() {
        ErpBatchStub.reset();
        TenantContext.clear();
    }

    // ---------- N1/N2：分配只认 ERP 真桶 ----------

    @Test
    @DisplayName("N1 本地自造 80、ERP 另有真桶 100 → 分配 ERP 桶，payload 带 ERP 批号，自造批次不被动")
    void allocatesFromErpBucket() {
        seedManualBatch(MANUAL_BATCH, new BigDecimal("80"));
        ErpBatchStub.buckets.put(COMP_A, List.of(snapshot(ERP_BATCH, new BigDecimal("100"))));

        BackflushRecord record = reportAndBackflush("10");

        assertEquals("DONE", record.getStatus(), record.getMessage());
        assertEquals(ERP_BATCH, jdbc.queryForObject(
                "SELECT batch_no FROM wo_material_issue_line", String.class));
        assertEquals(0, batchRemaining(MANUAL_BATCH).compareTo(new BigDecimal("80.0000")),
                "自造批次一分都不能动：它不在 ERP 里，扣了就是凭空消失");
        assertTrue(outboxPayload().contains(ERP_BATCH), outboxPayload());
    }

    @Test
    @DisplayName("N2 ERP 该物料零桶（不按批管理）→ 本地照常分配记账，但 payload 批号置空走 DEFAULT 桶")
    void noBucketSuppressesBatchNo() {
        seedManualBatch(MANUAL_BATCH, new BigDecimal("80"));
        ErpBatchStub.buckets.put(COMP_A, List.of());

        BackflushRecord record = reportAndBackflush("10");

        assertEquals("DONE", record.getStatus(), record.getMessage());
        assertEquals(MANUAL_BATCH, jdbc.queryForObject(
                "SELECT batch_no FROM wo_material_issue_line", String.class), "本地谱系仍记本地批号");
        String payload = outboxPayload();
        assertTrue(payload.contains("\"batchNo\":null"), "payload 必须不带批号，否则 ERP 按不存在的桶拒单：" + payload);
        assertFalse(payload.contains(MANUAL_BATCH), payload);
    }

    // ---------- N3/N4：ERP 可用量是硬判据 ----------

    @Test
    @DisplayName("N3 ERP 真桶只有 14、本次需 20 → 倒冲落 BACKFLUSH_SHORTAGE，不建单不写事件")
    void erpShortageStopsBackflush() {
        seedManualBatch(MANUAL_BATCH, new BigDecimal("80"));
        ErpBatchStub.buckets.put(COMP_A, List.of(snapshot(ERP_BATCH, new BigDecimal("14"))));

        BackflushRecord record = reportAndBackflush("10");

        assertEquals("FAILED", record.getStatus(), record.getMessage());
        assertTrue(record.getMessage().contains("ERP 可用 14"), record.getMessage());
        assertTrue(record.getMessage().contains("本次需 20"), record.getMessage());
        assertEquals(0, countIssues(), "不能建出「先扣 14」的半张单");
        assertEquals(0, countOutbox());
        assertTrue(jdbc.queryForList("SELECT type FROM wo_exception_event", String.class)
                .contains("BACKFLUSH_SHORTAGE"), "安灯要能看见缺料事件");
    }

    @Test
    @DisplayName("N4 手工领料同场景 → 30002 拦下，单据留在 DRAFT、无 outbox")
    void manualIssueRejectsWhenErpShort() {
        seedManualBatch(MANUAL_BATCH, new BigDecimal("80"));
        ErpBatchStub.buckets.put(COMP_A, List.of(snapshot(ERP_BATCH, new BigDecimal("14"))));
        WorkOrder order = releasedOrder();
        MaterialIssueDetail draft = materialIssueService.create(manualRequest(order, MANUAL_BATCH));

        BusinessException e = assertThrows(BusinessException.class,
                () -> materialIssueService.issue(draft.getHeader().getId()));

        assertEquals(ErrorCode.INSUFFICIENT_MATERIAL.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("ERP 可用 14"), e.getMessage());
        assertEquals("DRAFT", jdbc.queryForObject(
                "SELECT status FROM wo_material_issue WHERE id = ?", String.class, draft.getHeader().getId()));
        assertEquals(0, countOutbox(), "拦在写事件之前，不该留下会被重试的事件");
    }

    // ---------- N5：ERP 不可达放行 ----------

    @Test
    @DisplayName("N5 ERP 不可达 → 正常建单、备注留 [M123]、payload 不带批号（最不可能失败的路）")
    void erpUnreachableFallsBackWithoutBatchNo() {
        seedManualBatch(MANUAL_BATCH, new BigDecimal("80"));
        ErpBatchStub.failure = new IllegalStateException("connect timed out");

        BackflushRecord record = reportAndBackflush("10");

        assertEquals("DONE", record.getStatus(), record.getMessage());
        String remark = jdbc.queryForObject(
                "SELECT remark FROM wo_material_issue WHERE status = 'ISSUED'", String.class);
        assertTrue(remark != null && remark.contains("[M123]"), "留痕必须能搜到：" + remark);
        assertTrue(outboxPayload().contains("\"batchNo\":null"), outboxPayload());
    }

    // ---------- N6：镜像打标 ----------

    @Test
    @DisplayName("N6 一次 resolve 之后：出现的批号 YES，其余 MANUAL 行 NO，ERP 镜像行 YES")
    void resolveMarksBuckets() {
        seedManualBatch(MANUAL_BATCH, new BigDecimal("80"));
        ErpBatchStub.buckets.put(COMP_A, List.of(snapshot(ERP_BATCH, new BigDecimal("100"))));

        ErpBatchScope scope = scopePort.resolve(List.of(COMP_A), null);

        assertTrue(scope.isQueried(), scope.describe());
        assertEquals(0, scope.availableOf(COMP_A).compareTo(new BigDecimal("100")));
        assertEquals(Batch.ERP_BUCKET_NO, bucketOf(MANUAL_BATCH), "本地自造批次必须标 NO 才能被停用");
        assertEquals(Batch.ERP_BUCKET_YES, bucketOf(ERP_BATCH), "ERP 桶落地后标 YES");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM tr_batch WHERE material_id = ? AND source = 'ERP' AND erp_bucket = 'YES'",
                Integer.class, COMP_A), "ERP 桶要落成镜像行，分配才拿得到 batch_id");
    }

    // ---------- N7/N8：停用批次 ----------

    @Test
    @DisplayName("N7 停用：状态 VOID、余量清零、备注含原因、写一条 VOID 谱系边")
    void voidBatchClearsQtyAndLeavesEdge() {
        Long batchId = seedManualBatch(MANUAL_BATCH, new BigDecimal("50"));
        jdbc.update("UPDATE tr_batch SET erp_bucket = 'NO' WHERE id = ?", batchId);

        var result = batchService.voidBatch(batchId, "ERP 无此批号桶，本地自造");

        assertEquals(Batch.STATUS_VOID, result.getStatus());
        assertEquals(0, result.getClearedQty().compareTo(new BigDecimal("50")));
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, remaining_qty, remark FROM tr_batch WHERE id = ?", batchId);
        assertEquals("VOID", row.get("status"));
        assertEquals(0, ((BigDecimal) row.get("remaining_qty")).compareTo(BigDecimal.ZERO));
        assertTrue(String.valueOf(row.get("remark")).contains("ERP 无此批号桶"), String.valueOf(row.get("remark")));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM tr_genealogy_edge WHERE edge_type = 'VOID' AND input_batch_id = ?",
                Integer.class, batchId));
    }

    @Test
    @DisplayName("N8 停用守卫：ERP 真桶 / 未校验 / 已停用 一律 30049")
    void voidGuards() {
        Long erpBatch = seedManualBatch(ERP_BATCH, new BigDecimal("10"));
        jdbc.update("UPDATE tr_batch SET erp_bucket = 'YES' WHERE id = ?", erpBatch);
        BusinessException yes = assertThrows(BusinessException.class,
                () -> batchService.voidBatch(erpBatch, "手滑"));
        assertEquals(ErrorCode.BATCH_VOID_REJECTED.getCode(), yes.getCode());

        Long unknown = seedManualBatch(MANUAL_BATCH, new BigDecimal("10"));
        BusinessException unk = assertThrows(BusinessException.class,
                () -> batchService.voidBatch(unknown, "没校验就停"));
        assertEquals(ErrorCode.BATCH_VOID_REJECTED.getCode(), unk.getCode());
        assertTrue(unk.getMessage().contains("UNKNOWN"), unk.getMessage());

        jdbc.update("UPDATE tr_batch SET erp_bucket = 'NO' WHERE id = ?", unknown);
        batchService.voidBatch(unknown, "确认为自造");
        BusinessException again = assertThrows(BusinessException.class,
                () -> batchService.voidBatch(unknown, "再来一次"));
        assertEquals(ErrorCode.BATCH_VOID_REJECTED.getCode(), again.getCode());
    }

    // ---------- N9/N10：停用后彻底退出流转 ----------

    @Test
    @DisplayName("N9 VOID 批次不进 allocate 候选、也不出现于选批弹窗")
    void voidBatchExcludedEverywhere() {
        Long voided = seedManualBatch(MANUAL_BATCH, new BigDecimal("80"));
        // 故意留 50 的余量：真实脏数据就是这样（停用时清零失败、或事后被同步改回），
        // 只靠 remaining_qty 过滤的写法会把这个假量重新发出去
        jdbc.update("UPDATE tr_batch SET status = 'VOID', remaining_qty = 50, erp_bucket = 'NO' WHERE id = ?",
                voided);
        ErpBatchStub.buckets.put(COMP_A, List.of());

        assertTrue(consumePort.allocate(COMP_A, new BigDecimal("20"), null).isEmpty());
        assertTrue(mirrorService.listForIssue(COMP_A, null).getCandidates().isEmpty());
    }

    @Test
    @DisplayName("N10 两参 allocate 仍按本地 FEFO（老调用方与老测试不受影响）")
    void allocateTwoArgKeepsLocalFefo() {
        Long later = seedManualBatch("C-931-20261227-02", new BigDecimal("30"));
        Long earlier = seedManualBatch("C-931-20261220-01", new BigDecimal("30"));
        jdbc.update("UPDATE tr_batch SET expire_date = ? WHERE id = ?", LocalDate.now().plusDays(1), earlier);
        jdbc.update("UPDATE tr_batch SET expire_date = ? WHERE id = ?", LocalDate.now().plusDays(30), later);

        List<BatchAllocation> allocations = consumePort.allocate(COMP_A, new BigDecimal("40"));

        assertEquals(2, allocations.size());
        assertEquals(earlier, allocations.get(0).getBatchId(), "先到期先出");
        assertEquals(0, allocations.get(0).getQty().compareTo(new BigDecimal("30")));
    }

    // ---------------------------------------------------------------- 造数

    private BackflushRecord reportAndBackflush(String qty) {
        publishBom();
        WorkOrder order = releasedOrder();
        OperationTask task = workOrderService.tasks(order.getId()).get(0);
        taskService.dispatch(task.getId(), 1L, null, null);
        taskService.start(task.getId());
        ReportRequest request = new ReportRequest();
        request.setQualifiedQty(new BigDecimal(qty));
        request.setScrapQty(BigDecimal.ZERO);
        WorkReport report = taskService.report(task.getId(), request);
        return backflushService.run(report.getId());
    }

    private WorkOrder releasedOrder() {
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(PRODUCT);
        order.setRoutingId(ROUTING);
        order.setPlanQty(new BigDecimal("50"));
        WorkOrder created = workOrderService.create(order);
        workOrderService.schedule(created.getId());
        workOrderService.release(created.getId());
        return created;
    }

    private MaterialIssueCreateRequest manualRequest(WorkOrder order, String batchNo) {
        MaterialIssueCreateRequest request = new MaterialIssueCreateRequest();
        request.setWorkOrderId(order.getId());
        request.setRemark("M123 手工领料");
        MaterialIssueLineRequest line = new MaterialIssueLineRequest();
        line.setMaterialId(COMP_A);
        line.setMaterialCode("C-931");
        line.setRequiredQty(new BigDecimal("20"));
        line.setIssueQty(new BigDecimal("20"));
        Long batchId = jdbc.queryForObject(
                "SELECT id FROM tr_batch WHERE batch_no = ?", Long.class, batchNo);
        line.setBatchId(batchId);
        request.setLines(new ArrayList<>(List.of(line)));
        return request;
    }

    private void publishBom() {
        BomCreateRequest req = new BomCreateRequest();
        req.setCode("BOM-P931");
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

    private Long seedManualBatch(String batchNo, BigDecimal qty) {
        Long existing = jdbc.query("SELECT id FROM tr_batch WHERE batch_no = ?",
                rs -> rs.next() ? rs.getLong(1) : null, batchNo);
        if (existing != null) {
            jdbc.update("UPDATE tr_batch SET remaining_qty = ?, qty = ? WHERE id = ?", qty, qty, existing);
            return existing;
        }
        long id = Math.abs(batchNo.hashCode()) * 1_000L + System.nanoTime() % 1_000L;
        jdbc.update("INSERT INTO tr_batch (id, tenant_id, batch_no, material_id, material_code, batch_type, "
                        + "qty, remaining_qty, status, source, version, deleted) "
                        + "VALUES (?, 1, ?, ?, 'C-931', 'INCOMING', ?, ?, 'AVAILABLE', 'MANUAL', 0, FALSE)",
                id, batchNo, COMP_A, qty, qty);
        return id;
    }

    private String bucketOf(String batchNo) {
        return jdbc.queryForObject("SELECT erp_bucket FROM tr_batch WHERE batch_no = ?", String.class, batchNo);
    }

    private BigDecimal batchRemaining(String batchNo) {
        return jdbc.queryForObject("SELECT remaining_qty FROM tr_batch WHERE batch_no = ?", BigDecimal.class, batchNo);
    }

    private String outboxPayload() {
        List<String> payloads = jdbc.queryForList(
                "SELECT payload FROM sys_outbox ORDER BY id DESC", String.class);
        assertFalse(payloads.isEmpty(), "应该写出了一条领料出库事件");
        return payloads.get(0);
    }

    private int countIssues() {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM wo_material_issue", Integer.class);
        return n == null ? 0 : n;
    }

    private int countOutbox() {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM sys_outbox", Integer.class);
        return n == null ? 0 : n;
    }

    private void insertMaterial(Long erpMaterialId, String code, String name, String unit) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "version, deleted) VALUES (?, 1, ?, ?, ?, ?, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name, unit);
    }

    private static ErpBatchSnapshot snapshot(String batchNo, BigDecimal qty) {
        ErpBatchSnapshot snapshot = new ErpBatchSnapshot();
        snapshot.setMaterialId(COMP_A);
        snapshot.setMaterialCode("C-931");
        snapshot.setBatchNo(batchNo);
        snapshot.setQuantity(qty);
        snapshot.setBatchStatus("ACTIVE");
        snapshot.setSourceType("PURCHASE");
        return snapshot;
    }

    /** ERP 批次来源桩：按物料给桶清单，或整体抛异常（模拟不可达） */
    @TestConfiguration
    static class ErpBatchStub {

        static volatile Map<Long, List<ErpBatchSnapshot>> buckets = new LinkedHashMap<>();

        /** 非空 = 每次查询都抛这个异常（模拟 ERP 不可达） */
        static volatile RuntimeException failure;

        static void reset() {
            buckets = new LinkedHashMap<>();
            failure = null;
        }

        @Bean
        @Primary
        ErpBatchSource stubBatchSource() {
            return new StubSource();
        }

        /**
         * 必须 {@link Ordered#HIGHEST_PRECEDENCE}：{@code ErpBatchMirrorServiceImpl} 用
         * {@code orderedStream().findFirst()} 择一实现，{@code @Primary} 不参与这个排序
         * （真机踩过：桩排在生产 Adapter 之后，读到的是「ERP 未启用 → 空」，
         * 于是所有用例都变成「ERP 不按批管理」，看着像 scope 没生效）
         */
        static class StubSource implements ErpBatchSource, Ordered {

            @Override
            public int getOrder() {
                return Ordered.HIGHEST_PRECEDENCE;
            }

            @Override
            public List<ErpBatchSnapshot> fetch(Long materialId, Long warehouseId) {
                if (failure != null) {
                    throw failure;
                }
                return buckets.getOrDefault(materialId, List.of());
            }

            @Override
            public Map<Long, List<ErpBatchSnapshot>> fetchAll(List<Long> materialIds, Long warehouseId) {
                if (failure != null) {
                    throw failure;
                }
                Map<Long, List<ErpBatchSnapshot>> result = new HashMap<>();
                if (materialIds == null) {
                    return result;
                }
                for (Long materialId : materialIds) {
                    if (materialId != null) {
                        result.put(materialId, buckets.getOrDefault(materialId, List.of()));
                    }
                }
                return result;
            }
        }

        /** 让 execution 侧也有库存（倒冲本身不查它，但工单链路会用到） */
        @Bean
        @Primary
        MaterialStockPort stubStockPort() {
            return materialId -> new BigDecimal("1000");
        }
    }
}
