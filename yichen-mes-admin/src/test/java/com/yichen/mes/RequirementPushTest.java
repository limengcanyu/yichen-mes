package com.yichen.mes;

import com.yichen.mes.support.PostgresIntegrationTest;
import org.springframework.boot.test.context.SpringBootTest;
import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.RequisitionPushResponse;
import com.yichen.mes.execution.entity.PurchaseRequisitionPush;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.procurement.PurchaseRequisitionPort;
import com.yichen.mes.execution.procurement.RequisitionProgress;
import com.yichen.mes.execution.procurement.RequisitionProgressPort;
import com.yichen.mes.execution.procurement.RequisitionPushCommand;
import com.yichen.mes.execution.procurement.RequisitionPushLine;
import com.yichen.mes.execution.procurement.RequisitionPushResult;
import com.yichen.mes.execution.service.PurchaseRequisitionPushService;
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
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M11-C 净需求一键生成采购申请（对标 SAP MD04 → PR）。
 *
 * <p>夹具（号段 9_930_*，勿与其它测试类复用）：
 * <pre>
 * PROD ─┬─ SHEET(采购) ×2 损耗 10%  → 10 台 = 22 张，采购价 5
 *       └─ BOLT(采购)  ×3           → 10 台 = 30 件，采购价 2
 * </pre>
 * 端口用假实现记录调用，不真的打 ERP。
 */
@SpringBootTest
@Import(RequirementPushTest.PortStub.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RequirementPushTest extends PostgresIntegrationTest {

    private static final Long PROD = 9_930_001L;
    private static final Long SHEET = 9_930_002L;
    private static final Long BOLT = 9_930_003L;
    private static final Long ROUTING = 9_930_010L;
    private static final Long OPERATION = 9_930_011L;

    @Autowired private BomService bomService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private PurchaseRequisitionPushService pushService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        PortStub.reset();
        StockStubClear();
        jdbc.update("DELETE FROM req_purchase_push");
        jdbc.update("DELETE FROM wo_material_issue_line");
        jdbc.update("DELETE FROM wo_material_issue");
        jdbc.update("DELETE FROM wo_order");
        jdbc.update("DELETE FROM base_bom_line");
        jdbc.update("DELETE FROM base_bom");
        jdbc.update("DELETE FROM base_operation WHERE routing_id = ?", ROUTING);
        jdbc.update("DELETE FROM base_routing WHERE id = ?", ROUTING);
        jdbc.update("DELETE FROM md_material WHERE erp_material_id IN (?,?,?)", PROD, SHEET, BOLT);

        insertMaterial(PROD, "PQ-PROD", "整机", null);
        insertMaterial(SHEET, "PQ-SHEET", "铝板", new BigDecimal("5.00"));
        insertMaterial(BOLT, "PQ-BOLT", "螺栓", new BigDecimal("2.00"));

        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, ?, 'RT-PQ', 'RT-PQ', '1.0', ?, 'ACTIVE', 0, FALSE)",
                ROUTING, "RT" + ROUTING, PROD);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, version, deleted) "
                        + "VALUES (?, 1, ?, ?, 10, 'OP10', '加工', 0, FALSE)",
                OPERATION, "OP" + OPERATION, ROUTING);

        BomCreateRequest req = new BomCreateRequest();
        req.setCode("BOM-PQ");
        req.setBomVersion("1.0");
        req.setProductMaterialId(PROD);
        req.setRoutingId(ROUTING);
        req.setBaseQty(BigDecimal.ONE);
        req.setItems(List.of(line(SHEET, "2", "0.1"), line(BOLT, "3", "0")));
        Long bomId = bomService.create(req).getHeader().getId();
        bomService.publish(bomId);
    }

    @AfterEach
    void tearDown() {
        PortStub.reset();
        PortStub.stockValues.clear();
        TenantContext.clear();
    }

    private void StockStubClear() {
        PortStub.stockValues.clear();
    }

    @Test
    @DisplayName("只推净需求 > 0 的行：数量是净需求、单价取采购价、金额一致")
    void pushOnlyShortageLines() {
        order("10");
        // 螺栓够用、铝板缺 22-10=12（结存 10）
        PortStub.stockValues.put(SHEET, new BigDecimal("10"));
        PortStub.stockValues.put(BOLT, new BigDecimal("100"));

        RequisitionPushResponse response = toResponse(
                pushService.push(null, null, null, true, null, "本周补料"));

        assertNotNull(response);
        assertEquals(1, response.getLineCount());
        assertEquals(0, new BigDecimal("60.00").compareTo(response.getTotalAmount()));
        assertEquals("PR-TEST-001", response.getErpBizNo());
        assertEquals("SUBMITTED", response.getStatus());

        RequisitionPushCommand command = PortStub.commands.get(0);
        assertEquals(1, command.getLines().size());
        RequisitionPushLine line = command.getLines().get(0);
        assertEquals(SHEET, line.getMaterialId());
        assertEquals(0, new BigDecimal("12").compareTo(line.getQuantity()));
        assertEquals(0, new BigDecimal("5.00").compareTo(line.getPrice()));
        assertTrue(command.getDocNo().startsWith("RP"));
        assertEquals("MES-" + command.getDocNo(), command.getIdempotencyKey());
        assertEquals(command.getDocNo(), command.getExternalNo());
    }

    @Test
    @DisplayName("结存未知的行不推：库存未知不等于缺料")
    void unknownStockSkipped() {
        order("10");
        PortStub.stockValues.put(SHEET, new BigDecimal("10"));
        // BOLT 没有结存 → unknown，必须跳过

        PurchaseRequisitionPushService.PushOutcome outcome =
                pushService.push(null, null, null, true, null, null);

        assertEquals(1, PortStub.commands.size());
        assertEquals(1, PortStub.commands.get(0).getLines().size(), "只推结存已知的铝板");
        assertEquals(SHEET, PortStub.commands.get(0).getLines().get(0).getMaterialId());
        assertEquals(1, outcome.result().getLineCount());
    }

    @Test
    @DisplayName("没有缺料时拒绝推送，且不落批次记录")
    void rejectWhenNothingShortage() {
        order("10");
        PortStub.stockValues.put(SHEET, new BigDecimal("1000"));
        PortStub.stockValues.put(BOLT, new BigDecimal("1000"));

        BusinessException error = assertThrows(BusinessException.class,
                () -> pushService.push(null, null, null, true, null, null));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), error.getCode());
        assertTrue(PortStub.commands.isEmpty(), "不该调端口");
        assertEquals(0, countPushes());
    }

    @Test
    @DisplayName("ERP 失败要留痕：记录 FAILED + 错误信息，异常向上抛")
    void failureRecorded() {
        order("10");
        PortStub.stockValues.put(SHEET, BigDecimal.ZERO);
        PortStub.stockValues.put(BOLT, BigDecimal.ZERO);
        PortStub.failNext = true;

        BusinessException error = assertThrows(BusinessException.class,
                () -> pushService.push(null, null, null, true, null, null));
        assertEquals(ErrorCode.ERP_UNAVAILABLE.getCode(), error.getCode());

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT doc_no, status, error_msg, erp_biz_no FROM req_purchase_push");
        assertEquals("FAILED", row.get("status"));
        assertNotNull(row.get("error_msg"));
        assertTrue(String.valueOf(row.get("error_msg")).contains("模拟 ERP 不可用"));
        assertNull(row.get("erp_biz_no"));
    }

    @Test
    @DisplayName("同批次重试：失败批次可重推、成功后不再重复推送")
    void retrySameBatch() {
        order("10");
        PortStub.stockValues.put(SHEET, BigDecimal.ZERO);
        PortStub.stockValues.put(BOLT, new BigDecimal("1000"));
        PortStub.failNext = true;

        assertThrows(BusinessException.class,
                () -> pushService.push(null, null, null, true, null, null));
        String docNo = jdbc.queryForObject("SELECT doc_no FROM req_purchase_push", String.class);

        // 重试同一批次：状态回到 SUCCESS，批次号不变，只留一条记录
        RequisitionPushResponse response = toResponse(
                pushService.push(null, null, null, true, docNo, null));
        assertEquals(docNo, response.getDocNo());
        assertEquals("PR-TEST-001", response.getErpBizNo());
        assertEquals(1, countPushes());
        assertEquals("SUCCESS", jdbc.queryForObject(
                "SELECT status FROM req_purchase_push WHERE doc_no = ?", String.class, docNo));

        int callsBefore = PortStub.commands.size();
        // 已成功的批次再点：直接回原结果，不再调 ERP
        RequisitionPushResponse again = toResponse(
                pushService.push(null, null, null, true, docNo, null));
        assertEquals("PR-TEST-001", again.getErpBizNo());
        assertTrue(again.getIdempotent());
        assertEquals(callsBefore, PortStub.commands.size(), "成功批次不应再调 ERP");
    }

    @Test
    @DisplayName("推送历史倒序返回，含 ERP 单号与状态")
    void recentPushes() {
        order("10");
        PortStub.stockValues.put(SHEET, BigDecimal.ZERO);
        PortStub.stockValues.put(BOLT, new BigDecimal("1000"));
        pushService.push(null, null, null, true, null, "第一次");
        StockRecharge();

        List<PurchaseRequisitionPush> records = pushService.recent(10);
        assertEquals(1, records.size());
        PurchaseRequisitionPush first = records.get(0);
        assertEquals("SUCCESS", first.getStatus());
        assertEquals("PR-TEST-001", first.getErpBizNo());
        assertNotNull(first.getPayloadJson());
        assertTrue(first.getPayloadJson().contains("PQ-SHEET"), "快照要能复现推了什么");
    }

    @Test
    @DisplayName("M31 真缺陷：ERP 侧已驳回的批次不再复用，新建批次重新推一张单")
    void rejectedBatchIsNotReused() {
        order("10");
        PortStub.stockValues.put(SHEET, new BigDecimal("10"));
        PortStub.stockValues.put(BOLT, new BigDecimal("1000"));
        // 第一次推送成功后 ERP 侧把它驳回了（推送当时还不知道）
        PortStub.progressValues.put("PR-TEST-001", progress("REJECTED"));

        RequisitionPushResponse first = toResponse(
                pushService.push(null, null, null, true, null, "第一次"));
        RequisitionPushResponse second = toResponse(
                pushService.push(null, null, null, true, null, "驳回后重推"));

        assertNotEquals(first.getDocNo(), second.getDocNo(), "驳回后必须新建批次（新幂等键 = ERP 新单）");
        assertNotEquals(first.getErpBizNo(), second.getErpBizNo(), "ERP 侧要出现新单");
        assertFalse(second.getIdempotent(), "不能再标记为命中复用");
        assertEquals(2, PortStub.commands.size(), "ERP 端口要被打第二次");
        assertEquals(2, countPushes());
    }

    @Test
    @DisplayName("M31：ERP 回查失败时保守不复用，照常推送新批次")
    void progressFailureFallsBackToNewPush() {
        order("10");
        PortStub.stockValues.put(SHEET, new BigDecimal("10"));
        PortStub.stockValues.put(BOLT, new BigDecimal("1000"));

        RequisitionPushResponse first = toResponse(
                pushService.push(null, null, null, true, null, "第一次"));
        PortStub.progressFails = true;

        RequisitionPushResponse second = toResponse(
                pushService.push(null, null, null, true, null, "回查不可用时重推"));

        assertNotEquals(first.getDocNo(), second.getDocNo(), "不能确认存活就不复用");
        assertEquals(2, PortStub.commands.size());
    }

    @Test
    @DisplayName("M31：审批中是「仍在途」，同快照照常复用（原行为不退化）")
    void runningApprovalStillReusable() {
        order("10");
        PortStub.stockValues.put(SHEET, new BigDecimal("10"));
        PortStub.stockValues.put(BOLT, new BigDecimal("1000"));
        PortStub.progressValues.put("PR-TEST-001", progress("SUBMITTED"));

        RequisitionPushResponse first = toResponse(
                pushService.push(null, null, null, true, null, "第一次"));
        RequisitionPushResponse second = toResponse(
                pushService.push(null, null, null, true, null, "再点一次"));

        assertEquals(first.getDocNo(), second.getDocNo());
        assertTrue(second.getIdempotent());
        assertEquals(1, PortStub.commands.size());
    }

    /** ERP 进度桩：只关心状态与审批字段 */
    private RequisitionProgress progress(String erpStatus) {
        boolean rejected = "REJECTED".equals(erpStatus);
        return new RequisitionProgress("PR-TEST-001", erpStatus, null, null,
                new BigDecimal("22"), BigDecimal.ZERO, new BigDecimal("22"), BigDecimal.ZERO, false,
                rejected ? "REJECTED" : "NONE", rejected ? "请购审批" : null,
                rejected ? 1 : null, rejected ? 1 : null,
                rejected ? "数量口径不对" : null);
    }

    @Test
    @DisplayName("M12-A 推送记录带 ERP 执行进度：审批/转单/入库一次查回")
    void pushesWithProgress() {
        order("10");
        PortStub.stockValues.put(SHEET, BigDecimal.ZERO);
        PortStub.stockValues.put(BOLT, new BigDecimal("1000"));
        pushService.push(null, null, null, true, null, "带进度");
        PortStub.progressValues.put("PR-TEST-001", new RequisitionProgress(
                "PR-TEST-001", "CONVERTED", "PO-TEST-001", "DRAFT",
                new BigDecimal("22"), new BigDecimal("22"), BigDecimal.ZERO, new BigDecimal("10"), false,
                "APPROVED", "采购请购审批（1 步）", 1, 1, null));

        List<PurchaseRequisitionPush> records = pushService.recent(10, true);

        assertEquals(1, records.size());
        PurchaseRequisitionPush record = records.get(0);
        assertNotNull(record.getProgress(), "要带回 ERP 进度");
        assertEquals("CONVERTED", record.getProgress().status());
        assertEquals("PO-TEST-001", record.getProgress().orderNo());
        assertEquals(0, new BigDecimal("10").compareTo(record.getProgress().receivedQty()));
        assertEquals(0, new BigDecimal("22").compareTo(record.getProgress().convertedQty()));
        assertEquals(0, BigDecimal.ZERO.compareTo(record.getProgress().remainingQty()));
        assertNull(record.getProgressError());
    }

    @Test
    @DisplayName("M12-A 进度查询失败降级：列表照常返回，只标状态未知")
    void pushesProgressDegrades() {
        order("10");
        PortStub.stockValues.put(SHEET, BigDecimal.ZERO);
        PortStub.stockValues.put(BOLT, new BigDecimal("1000"));
        pushService.push(null, null, null, true, null, "会失败");
        PortStub.progressFails = true;

        List<PurchaseRequisitionPush> records = pushService.recent(10, true);

        assertEquals(1, records.size(), "ERP 查询失败不能把列表打空");
        PurchaseRequisitionPush record = records.get(0);
        assertNotNull(record.getProgressError(), "要告诉页面状态未知");
        assertNull(record.getProgress());
        assertEquals("SUCCESS", record.getStatus(), "推送本身的结果不受影响");
    }

    @Test
    @DisplayName("M11-D 重复点击：同明细快照当天复用批次，不新建也不打 ERP")
    void duplicatePushReusesBatch() {
        order("10");
        PortStub.stockValues.put(SHEET, new BigDecimal("10"));
        PortStub.stockValues.put(BOLT, new BigDecimal("1000"));
        // M31 起复用前要回查 ERP：只有那张 PR 仍在途才复用
        PortStub.progressValues.put("PR-TEST-001", progress("SUBMITTED"));

        RequisitionPushResponse first = toResponse(
                pushService.push(null, null, null, true, null, "第一次"));
        RequisitionPushResponse second = toResponse(
                pushService.push(null, null, null, true, null, "第二次"));

        assertEquals(first.getDocNo(), second.getDocNo(), "复用同一批次号");
        assertEquals(first.getErpBizNo(), second.getErpBizNo(), "复用同一 ERP 请购单");
        assertTrue(second.getIdempotent(), "第二次标记为命中复用");
        assertEquals(1, PortStub.commands.size(), "ERP 端口只被打一次");
        assertEquals(1, countPushes(), "只留一条批次记录");
    }

    @Test
    @DisplayName("M11-D 明细变化（净需求变了）仍要新建批次，不能被防呆挡住")
    void changedSnapshotCreatesNewBatch() {
        order("10");
        PortStub.stockValues.put(SHEET, new BigDecimal("10"));
        PortStub.stockValues.put(BOLT, new BigDecimal("1000"));
        RequisitionPushResponse first = toResponse(pushService.push(null, null, null, true, null, null));

        // 结存清零 → 净需求 12 变 22，属于另一笔采购需求
        PortStub.stockValues.put(SHEET, BigDecimal.ZERO);
        RequisitionPushResponse second = toResponse(pushService.push(null, null, null, true, null, null));

        assertNotEquals(first.getDocNo(), second.getDocNo(), "明细变了就是新批次");
        assertFalse(second.getIdempotent());
        assertEquals(2, PortStub.commands.size());
        assertEquals(2, countPushes());
        assertEquals(0, new BigDecimal("110.00").compareTo(second.getTotalAmount()));
    }

    // ---------------------------------------------------------------- 辅助

    private void StockRecharge() {
        PortStub.stockValues.put(SHEET, BigDecimal.ZERO);
        PortStub.stockValues.put(BOLT, new BigDecimal("1000"));
    }

    private RequisitionPushResponse toResponse(PurchaseRequisitionPushService.PushOutcome outcome) {
        RequisitionPushResponse response = new RequisitionPushResponse();
        response.setDocNo(outcome.result().getExternalNo());
        response.setErpBizNo(outcome.result().getBizNo());
        response.setStatus(outcome.result().getStatus());
        response.setLineCount(outcome.result().getLineCount());
        response.setTotalAmount(outcome.result().getTotalAmount());
        response.setIdempotent(outcome.result().getIdempotent());
        return response;
    }

    private int countPushes() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM req_purchase_push", Integer.class);
        return count == null ? 0 : count;
    }

    private void order(String qty) {
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(PROD);
        order.setRoutingId(ROUTING);
        order.setPlanQty(new BigDecimal(qty));
        WorkOrder created = workOrderService.create(order);
        workOrderService.schedule(created.getId());
    }

    private BomLineRequest line(Long materialId, String qty, String lossRate) {
        BomLineRequest line = new BomLineRequest();
        line.setComponentMaterialId(materialId);
        line.setQtyPer(new BigDecimal(qty));
        line.setLossRate(new BigDecimal(lossRate));
        return line;
    }

    private void insertMaterial(Long erpMaterialId, String code, String name, BigDecimal purchasePrice) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "purchase_price, version, deleted) VALUES (?, 1, ?, ?, ?, '件', ?, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name, purchasePrice);
    }

    @TestConfiguration
    static class PortStub {

        static final List<RequisitionPushCommand> commands = new ArrayList<>();
        static final Map<Long, BigDecimal> stockValues = new HashMap<>();
        static final Map<String, RequisitionProgress> progressValues = new HashMap<>();
        static boolean failNext = false;
        static boolean progressFails = false;
        static int seq = 0;

        static void reset() {
            commands.clear();
            progressValues.clear();
            failNext = false;
            progressFails = false;
            seq = 0;
        }

        @Bean
        @Primary
        PurchaseRequisitionPort stubPort() {
            return command -> {
                commands.add(command);
                if (failNext) {
                    failNext = false;
                    throw new BusinessException(ErrorCode.ERP_UNAVAILABLE, "模拟 ERP 不可用");
                }
                RequisitionPushResult result = new RequisitionPushResult();
                result.setBizNo("PR-TEST-" + String.format("%03d", ++seq));
                result.setExternalNo(command.getExternalNo());
                result.setStatus("SUBMITTED");
                result.setLineCount(command.getLines().size());
                BigDecimal total = BigDecimal.ZERO;
                for (RequisitionPushLine line : command.getLines()) {
                    if (line.getPrice() != null) {
                        total = total.add(line.getQuantity().multiply(line.getPrice()));
                    }
                }
                result.setTotalAmount(total);
                result.setIdempotent(false);
                return result;
            };
        }

        @Bean
        @Primary
        RequisitionProgressPort stubProgressPort() {
            return docNos -> {
                if (progressFails) {
                    throw new BusinessException(ErrorCode.ERP_UNAVAILABLE, "模拟 ERP 不可用");
                }
                Map<String, RequisitionProgress> result = new HashMap<>();
                for (String docNo : docNos) {
                    RequisitionProgress value = progressValues.get(docNo);
                    if (value != null) {
                        result.put(docNo, value);
                    }
                }
                return result;
            };
        }

        @Bean
        @Primary
        MaterialStockPort stubStockPort() {
            return stockValues::get;
        }
    }
}
