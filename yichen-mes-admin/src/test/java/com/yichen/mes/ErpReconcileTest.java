package com.yichen.mes;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.dto.ErpTransactionDto;
import com.yichen.mes.openapi.reconcile.ErpReconcileResult;
import com.yichen.mes.openapi.reconcile.ErpReconcileRow;
import com.yichen.mes.openapi.reconcile.ErpReconcileService;
import com.yichen.mes.openapi.reconcile.ErpTransactionQueryPort;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M106 出入库对账：单据 → Outbox 事件 → ERP 流水（带凭证号）三段判定。
 *
 * <p>ERP 侧用记录型假端口（{@link FakeErpPort}）替换，不用 Mockito——本机 Java 25 上 inline mock
 * 会连 Spring 上下文一起弄挂（见 AGENTS 坑 26）。假端口能记住「问了哪些单号」，用来验证
 * 「事件没送达的单号不该去打扰 ERP」这条设计约束。
 */
@Import(ErpReconcileTest.FakeErpConfig.class)
class ErpReconcileTest extends PostgresIntegrationTest {

    private static final LocalDate DAY = LocalDate.now();

    private static final String ISSUE = "ISSUE";
    private static final String RETURN = "RETURN";
    private static final String COMPLETE = "COMPLETE";

    @TestConfiguration
    static class FakeErpConfig {

        @Bean
        @Primary
        FakeErpPort fakeErpPort() {
            return new FakeErpPort();
        }
    }

    /** 记录型假端口：enabled / 失败注入 / 按单号给流水，并记录被问到的单号批次 */
    static class FakeErpPort implements ErpTransactionQueryPort {

        boolean enabled = true;

        RuntimeException failure;

        final Map<String, List<ErpTransactionDto>> byDoc = new HashMap<>();

        final List<List<String>> calls = new ArrayList<>();

        @Override
        public boolean enabled() {
            return enabled;
        }

        @Override
        public List<ErpTransactionDto> fetchTransactions(List<String> bizNos) {
            calls.add(new ArrayList<>(bizNos));
            if (failure != null) {
                throw failure;
            }
            List<ErpTransactionDto> out = new ArrayList<>();
            for (String docNo : bizNos) {
                out.addAll(byDoc.getOrDefault(docNo, List.of()));
            }
            return out;
        }

        void reset() {
            enabled = true;
            failure = null;
            byDoc.clear();
            calls.clear();
        }

        /** 给某单配一条 ERP 流水 */
        void tx(String docNo, String transType, String qty, String amount, String voucherNo) {
            ErpTransactionDto dto = new ErpTransactionDto();
            dto.setBizNo(docNo);
            dto.setBizType("MES_WORK_ORDER");
            dto.setTransType(transType);
            dto.setMaterialId("1001");
            dto.setQuantity(new BigDecimal(qty));
            dto.setCostAmount(new BigDecimal(amount));
            dto.setVoucherNo(voucherNo);
            byDoc.computeIfAbsent(docNo, k -> new ArrayList<>()).add(dto);
        }
    }

    @Autowired
    private ErpReconcileService service;

    @Autowired
    private FakeErpPort port;

    private long idSeq;

    @BeforeEach
    void resetState() {
        port.reset();
        idSeq = 1;
    }

    // ---------------- 全对 ----------------

    @Test
    @DisplayName("领料单与 ERP 出库流水数量、金额、凭证齐全 → OK")
    void matchedIssueIsOk() {
        issue("MI-001", "ISSUED", "WO-001", "10", "100");
        event("MI-001", "MATERIAL_ISSUED", "SENT", null);
        port.tx("MI-001", "MES_OUT", "-10", "100", "PZ-001");

        ErpReconcileResult result = service.reconcile(DAY, DAY, null, false);

        assertEquals(1, result.getRows().size());
        ErpReconcileRow row = result.getRows().get(0);
        assertEquals(ErpReconcileRow.OK, row.getDiffCode());
        assertEquals("SENT", row.getEventStatus());
        assertEquals(0, new BigDecimal("-10").compareTo(row.getErpQty()));
        assertEquals(List.of("PZ-001"), row.getVoucherNos());
        assertEquals(1, result.getSummary().getOkCount());
        assertEquals(0, result.getSummary().getDiffCount());
        assertEquals(1, result.getSummary().getIssueCount());
        assertTrue(result.isErpReachable());
    }

    @Test
    @DisplayName("退料单在 ERP 是入库（正数），数量对得上 → OK")
    void matchedReturnIsOk() {
        issue("MI-002", "ISSUED", "WO-002", "10", "100");
        materialReturn("MR-002", "MI-002", "WO-002", "3");
        event("MI-002", "MATERIAL_ISSUED", "SENT", null);
        event("MR-002", "MATERIAL_RETURNED", "SENT", null);
        port.tx("MI-002", "MES_OUT", "-10", "100", "PZ-002");
        port.tx("MR-002", "MES_IN", "3", "30", "PZ-003");

        ErpReconcileResult result = service.reconcile(DAY, DAY, RETURN, false);

        assertEquals(1, result.getRows().size());
        assertEquals(ErpReconcileRow.OK, result.getRows().get(0).getDiffCode());
        assertEquals(0, new BigDecimal("3").compareTo(result.getRows().get(0).getErpQty()));
    }

    @Test
    @DisplayName("工单完工按累计完工量比 ERP 入库合计 → OK")
    void matchedCompletionIsOk() {
        workOrder("WO-003", "5");
        event("WO-003", "WO_COMPLETED", "SENT", null);
        port.tx("WO-003", "MES_IN", "5", "500", "PZ-004");

        ErpReconcileResult result = service.reconcile(DAY, DAY, COMPLETE, false);

        assertEquals(1, result.getRows().size());
        assertEquals(ErpReconcileRow.OK, result.getRows().get(0).getDiffCode());
        assertEquals(0, new BigDecimal("5").compareTo(result.getRows().get(0).getMesQty()));
    }

    // ---------------- 事件层 ----------------

    @Test
    @DisplayName("单据过账但没有 Outbox 事件 → EVENT_MISSING，且不去查 ERP")
    void missingEventReported() {
        issue("MI-004", "ISSUED", "WO-004", "10", "100");

        ErpReconcileResult result = service.reconcile(DAY, DAY, null, false);

        assertEquals(ErpReconcileRow.EVENT_MISSING, result.getRows().get(0).getDiffCode());
        assertEquals("MISSING", result.getRows().get(0).getEventStatus());
        assertTrue(port.calls.isEmpty(), "没有事件就不该去查 ERP");
    }

    @Test
    @DisplayName("事件 FAILED → EVENT_PENDING，说明里带失败原因与重试次数")
    void failedEventReported() {
        issue("MI-005", "ISSUED", "WO-005", "10", "100");
        event("MI-005", "MATERIAL_ISSUED", "FAILED", "ERP 500");

        ErpReconcileRow row = service.reconcile(DAY, DAY, null, false).getRows().get(0);

        assertEquals(ErpReconcileRow.EVENT_PENDING, row.getDiffCode());
        assertEquals("FAILED", row.getEventStatus());
        assertTrue(row.getDiffNote().contains("ERP 500"), row.getDiffNote());
        assertTrue(port.calls.isEmpty());
    }

    @Test
    @DisplayName("同一单多条事件，任一条未送达就报 EVENT_PENDING")
    void anyPendingEventReported() {
        // 分批完工：一条已送达、一条还是 NEW
        workOrder("WO-006", "8");
        event("WO-006", "WO_COMPLETED", "SENT", null);
        event("WO-006", "WO_COMPLETED", "NEW", null);
        port.tx("WO-006", "MES_IN", "8", "800", "PZ-006");

        ErpReconcileRow row = service.reconcile(DAY, DAY, null, false).getRows().get(0);

        assertEquals(ErpReconcileRow.EVENT_PENDING, row.getDiffCode());
        assertEquals("NEW", row.getEventStatus());
    }

    @Test
    @DisplayName("只有质检判定事件等于没有业务事件 → EVENT_MISSING")
    void inspectionDecidedEventIgnored() {
        issue("MI-007", "ISSUED", "WO-007", "10", "100");
        event("MI-007", "INSPECTION_DECIDED", "SENT", null);

        assertEquals(ErpReconcileRow.EVENT_MISSING,
                service.reconcile(DAY, DAY, null, false).getRows().get(0).getDiffCode());
    }

    @Test
    @DisplayName("区间内 doc_no 为空的历史事件只计数，不参与对账")
    void legacyEventsCounted() {
        issue("MI-008", "ISSUED", "WO-008", "10", "100");
        event(null, "MATERIAL_ISSUED", "SENT", null);

        ErpReconcileResult result = service.reconcile(DAY, DAY, null, false);

        assertEquals(1, result.getLegacyEvents());
        assertEquals(1, result.getRows().size());
        assertEquals(ErpReconcileRow.EVENT_MISSING, result.getRows().get(0).getDiffCode());
    }

    // ---------------- 流水层 / 凭证层 ----------------

    @Test
    @DisplayName("事件已送达但 ERP 查不到流水 → ERP_TX_MISSING")
    void sentButNoErpTx() {
        issue("MI-009", "ISSUED", "WO-009", "10", "100");
        event("MI-009", "MATERIAL_ISSUED", "SENT", null);

        ErpReconcileRow row = service.reconcile(DAY, DAY, null, false).getRows().get(0);

        assertEquals(ErpReconcileRow.ERP_TX_MISSING, row.getDiffCode());
        assertEquals(1, port.calls.size());
    }

    @Test
    @DisplayName("ERP 流水数量与单据不符 → QTY_MISMATCH")
    void qtyMismatch() {
        issue("MI-010", "ISSUED", "WO-010", "10", "100");
        event("MI-010", "MATERIAL_ISSUED", "SENT", null);
        port.tx("MI-010", "MES_OUT", "-8", "80", "PZ-010");

        ErpReconcileRow row = service.reconcile(DAY, DAY, null, false).getRows().get(0);

        assertEquals(ErpReconcileRow.QTY_MISMATCH, row.getDiffCode());
        assertTrue(row.getDiffNote().contains("-8"), row.getDiffNote());
    }

    @Test
    @DisplayName("领料单整单红冲（REVERSED）期望净量 0：出库 + 回冲相加为 0 → OK")
    void reversedIssueExpectsZero() {
        issue("MI-011", "REVERSED", "WO-011", "10", "100");
        event("MI-011", "MATERIAL_ISSUED", "SENT", null);
        event("MI-011", "MATERIAL_RETURNED", "SENT", null);
        port.tx("MI-011", "MES_OUT", "-10", "100", "PZ-011");
        port.tx("MI-011", "MES_IN", "10", "100", "PZ-012");

        assertEquals(ErpReconcileRow.OK,
                service.reconcile(DAY, DAY, ISSUE, false).getRows().get(0).getDiffCode());
    }

    @Test
    @DisplayName("领料单已红冲但 ERP 只有出库行 → QTY_MISMATCH（不能按 issue_qty 比）")
    void reversedIssueWithoutOffsetIsMismatch() {
        issue("MI-012", "REVERSED", "WO-012", "10", "100");
        event("MI-012", "MATERIAL_ISSUED", "SENT", null);
        port.tx("MI-012", "MES_OUT", "-10", "100", "PZ-013");

        assertEquals(ErpReconcileRow.QTY_MISMATCH,
                service.reconcile(DAY, DAY, ISSUE, false).getRows().get(0).getDiffCode());
    }

    @Test
    @DisplayName("MES 已回写成本但 ERP 流水金额为 0 → AMOUNT_MISSING")
    void amountMissing() {
        issue("MI-013", "ISSUED", "WO-013", "10", "100");
        event("MI-013", "MATERIAL_ISSUED", "SENT", null);
        port.tx("MI-013", "MES_OUT", "-10", "0", "PZ-014");

        assertEquals(ErpReconcileRow.AMOUNT_MISSING,
                service.reconcile(DAY, DAY, null, false).getRows().get(0).getDiffCode());
    }

    @Test
    @DisplayName("数量金额都对但 ERP 流水没有凭证号 → VOUCHER_MISSING")
    void voucherMissing() {
        issue("MI-014", "ISSUED", "WO-014", "10", "100");
        event("MI-014", "MATERIAL_ISSUED", "SENT", null);
        port.tx("MI-014", "MES_OUT", "-10", "100", null);

        ErpReconcileRow row = service.reconcile(DAY, DAY, null, false).getRows().get(0);

        assertEquals(ErpReconcileRow.VOUCHER_MISSING, row.getDiffCode());
        assertTrue(row.getVoucherNos().isEmpty());
    }

    // ---------------- 降级 ----------------

    @Test
    @DisplayName("ERP 不可达时降级：事件层照常出结论，流水层一律 ERP_UNREACHABLE")
    void erpUnreachableDegrades() {
        issue("MI-015", "ISSUED", "WO-015", "10", "100");
        event("MI-015", "MATERIAL_ISSUED", "SENT", null);
        issue("MI-016", "ISSUED", "WO-016", "4", "40");
        port.failure = new ErpCallException(10005, "ERP 连接超时", true);

        ErpReconcileResult result = service.reconcile(DAY, DAY, null, false);

        assertFalse(result.isErpReachable());
        assertEquals(ErpReconcileRow.ERP_UNREACHABLE, rowOf(result, "MI-015").getDiffCode());
        assertEquals(ErpReconcileRow.EVENT_MISSING, rowOf(result, "MI-016").getDiffCode());
    }

    @Test
    @DisplayName("ERP 集成开关关闭时同样降级，且一次请求都不发")
    void erpDisabledDegradesWithoutCall() {
        issue("MI-017", "ISSUED", "WO-017", "10", "100");
        event("MI-017", "MATERIAL_ISSUED", "SENT", null);
        port.enabled = false;

        ErpReconcileResult result = service.reconcile(DAY, DAY, null, false);

        assertFalse(result.isErpReachable());
        assertEquals(ErpReconcileRow.ERP_UNREACHABLE, result.getRows().get(0).getDiffCode());
        assertTrue(port.calls.isEmpty());
    }

    // ---------------- 汇总与参数 ----------------

    @Test
    @DisplayName("diffOnly=true 只返回差异行，但汇总仍按全量统计")
    void diffOnlyFiltersRowsButSummaryIsFull() {
        issue("MI-018", "ISSUED", "WO-018", "10", "100");
        event("MI-018", "MATERIAL_ISSUED", "SENT", null);
        port.tx("MI-018", "MES_OUT", "-10", "100", "PZ-018");
        issue("MI-019", "ISSUED", "WO-019", "2", "20");

        ErpReconcileResult diffOnly = service.reconcile(DAY, DAY, null, true);
        assertEquals(1, diffOnly.getRows().size());
        assertEquals("MI-019", diffOnly.getRows().get(0).getDocNo());
        assertEquals(1, diffOnly.getSummary().getOkCount());
        assertEquals(1, diffOnly.getSummary().getDiffCount());
        assertEquals(1, diffOnly.getSummary().getByCode().get(ErpReconcileRow.EVENT_MISSING));

        ErpReconcileResult all = service.reconcile(DAY, DAY, null, false);
        assertEquals(2, all.getRows().size());
        assertEquals(2, all.getScannedDocs());
    }

    @Test
    @DisplayName("日期区间非法或晚于今天 → 10001")
    void dateValidation() {
        BusinessException reversed = assertThrows(BusinessException.class,
                () -> service.reconcile(DAY, DAY.minusDays(1), null, true));
        assertEquals(10001, reversed.getCode());

        BusinessException future = assertThrows(BusinessException.class,
                () -> service.reconcile(DAY, DAY.plusDays(1), null, true));
        assertEquals(10001, future.getCode());
        assertTrue(future.getMessage().contains("不能晚于今天"));
    }

    @Test
    @DisplayName("单次扫描超过 2000 单直接拒绝，而不是分页各算一份汇总")
    void tooManyDocsRejected() {
        List<Object[]> batch = new ArrayList<>();
        for (int i = 0; i < 2001; i++) {
            long id = 100_000L + i;
            batch.add(new Object[]{id, "MI-BULK-" + i, Timestamp.valueOf(DAY.atTime(9, 0))});
        }
        jdbc.batchUpdate("INSERT INTO wo_material_issue "
                + "(id, tenant_id, doc_no, work_order_id, work_order_doc_no, issue_time, status, deleted) "
                + "VALUES (?, 0, ?, 1, 'WO-BULK', ?, 'ISSUED', FALSE)", batch);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.reconcile(DAY, DAY, null, true));
        assertEquals(10001, ex.getCode());
        assertTrue(ex.getMessage().contains("2000"), ex.getMessage());
    }

    @Test
    @DisplayName("M122 撤销本地单据：事件 IGNORED 判 OK，不打扰 ERP、不计入不一致")
    void ignoredEventCountsAsOk() {
        issue("MR-M122-1", "REVERSED", "WO-M122-1", "10", "0");
        event("MR-M122-1", "MATERIAL_ISSUED", "IGNORED", "ERP 业务错误：发料数量超过应发数量（已本地撤销：错单作废）");

        ErpReconcileResult result = service.reconcile(DAY, DAY, ISSUE, false);

        ErpReconcileRow row = rowOf(result, "MR-M122-1");
        assertEquals(ErpReconcileRow.OK, row.getDiffCode(),
                "撤销本地单据的单据从未在 ERP 记账，不该被当成「ERP 丢了流水」");
        assertEquals("IGNORED", row.getEventStatus(), "状态要如实显示 IGNORED，不能伪装成 SENT");
        assertTrue(row.getDiffNote().contains("不参与比对"), row.getDiffNote());
        assertTrue(port.calls.isEmpty(), "IGNORED 的单号不该送去 ERP 查流水");
        assertEquals(0, result.getSummary().getDiffCount());
    }

    @Test
    @DisplayName("区间内没有单据：返回空结果且标记 ERP 可达，不发请求")
    void emptyRange() {
        ErpReconcileResult result = service.reconcile(DAY, DAY, null, true);

        assertNotNull(result.getRows());
        assertTrue(result.getRows().isEmpty());
        assertEquals(0, result.getScannedDocs());
        assertTrue(result.isErpReachable());
        assertTrue(port.calls.isEmpty());
    }

    // ---------------- 造数 ----------------

    private void issue(String docNo, String status, String workOrderDocNo, String qty, String costAmount) {
        long id = idSeq++;
        jdbc.update("INSERT INTO wo_material_issue "
                        + "(id, tenant_id, doc_no, work_order_id, work_order_doc_no, issue_time, status, deleted) "
                        + "VALUES (?, 0, ?, 1, ?, ?, ?, FALSE)",
                id, docNo, workOrderDocNo, Timestamp.valueOf(DAY.atTime(10, 0)), status);
        jdbc.update("INSERT INTO wo_material_issue_line "
                        + "(id, tenant_id, issue_id, line_no, material_id, issue_qty, issued_cost_amount, deleted) "
                        + "VALUES (?, 0, ?, 1, 1001, ?, ?, FALSE)",
                idSeq++, id, new BigDecimal(qty), new BigDecimal(costAmount));
    }

    private void materialReturn(String docNo, String issueDocNo, String workOrderDocNo, String qty) {
        long id = idSeq++;
        jdbc.update("INSERT INTO wo_material_return "
                        + "(id, tenant_id, doc_no, work_order_id, work_order_doc_no, issue_id, issue_doc_no, "
                        + "return_time, status, deleted) "
                        + "VALUES (?, 0, ?, 1, ?, 1, ?, ?, 'RETURNED', FALSE)",
                id, docNo, workOrderDocNo, issueDocNo, Timestamp.valueOf(DAY.atTime(11, 0)));
        jdbc.update("INSERT INTO wo_material_return_line "
                        + "(id, tenant_id, return_id, line_no, issue_line_id, material_id, qty, deleted) "
                        + "VALUES (?, 0, ?, 1, 1, 1001, ?, FALSE)",
                idSeq++, id, new BigDecimal(qty));
    }

    private void workOrder(String docNo, String producedQty) {
        jdbc.update("INSERT INTO wo_order "
                        + "(id, tenant_id, doc_no, routing_id, plan_qty, produced_qty, actual_end_time, status, deleted) "
                        + "VALUES (?, 0, ?, 1, ?, ?, ?, 'COMPLETED', FALSE)",
                idSeq++, docNo, new BigDecimal(producedQty), new BigDecimal(producedQty),
                Timestamp.valueOf(DAY.atTime(12, 0)));
    }

    private void event(String docNo, String topic, String sendStatus, String lastError) {
        jdbc.update("INSERT INTO sys_outbox "
                        + "(id, tenant_id, doc_no, topic, payload, send_status, retry_count, last_error, "
                        + "created_time, deleted) "
                        + "VALUES (?, 0, ?, ?, '{}', ?, 0, ?, ?, FALSE)",
                idSeq++, docNo, topic, sendStatus, lastError,
                Timestamp.valueOf(DAY.atTime(10, 30)));
    }

    private ErpReconcileRow rowOf(ErpReconcileResult result, String docNo) {
        return result.getRows().stream()
                .filter(r -> docNo.equals(r.getDocNo()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有这一行：" + docNo));
    }
}
