package com.yichen.mes;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MaterialIssueReverseResult;
import com.yichen.mes.execution.dto.OutboxRepushRequest;
import com.yichen.mes.execution.dto.OutboxRepushResult;
import com.yichen.mes.execution.dto.OutboxRevokeResult;
import com.yichen.mes.execution.service.MaterialIssueService;
import com.yichen.mes.execution.service.OutboxOpsService;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.service.MaterialCostGapService;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M122 发料死信差额本地红冲：{@code reverse} 判据、{@code revoke-local} 入口与 {@code IGNORED} 第五态。
 *
 * <p>本类锁六条口径：
 * <ol>
 *   <li>发料事件 {@code SENT} 过才通知 ERP；{@code DEAD/NEW/FAILED} 一律只做本地红冲（N1/N2）；</li>
 *   <li>委外发料同样只做本地红冲，不走 M121 的委外退货校验（N3）；</li>
 *   <li>撤销入口只放开「未过账的 {@code MATERIAL_ISSUED}」，其余主题/已过账/已撤销一律拒（N5/N6/N7）；</li>
 *   <li>撤销后可查、可留痕，但不会再被一键重推捞回（N8）；</li>
 *   <li>撤销后该行自动退出成本缺口台账与 MES 侧已发合计（N9/N10）——两处都靠 {@code status='ISSUED'} 过滤。</li>
 * </ol>
 *
 * <p><b>造数注意</b>：这里直接 jdbc 造「已发料」的单据与事件，不走 {@code issueService.issue}——
 * 本类要控制的是事件状态（NEW/FAILED/DEAD/SENT）与场景（NORMAL/SUBCONTRACT），
 * 而真实发料链路的事件状态恒为 NEW，由 {@code MaterialIssueFlowTest} 覆盖。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MaterialIssueReverseLocalTest extends PostgresIntegrationTest {

    private static final String DOC = "MR202612310001";
    private static final long ISSUE = 9_600_001L;
    private static final long LINE = 9_600_002L;
    private static final long EVENT = 9_600_003L;

    @Autowired private MaterialIssueService issueService;
    @Autowired private OutboxOpsService opsService;
    @Autowired private MaterialCostGapService gapService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        cleanup();
    }

    @AfterEach
    void tearDown() {
        cleanup();
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- D1 判据

    @Test
    @DisplayName("N1 发料 DEAD 后红冲：单据 REVERSED，不产生 MATERIAL_RETURNED")
    void deadIssueReversesLocallyOnly() {
        seed("DEAD", "NORMAL", null);

        MaterialIssueReverseResult result = issueService.reverse(ISSUE);

        assertFalse(result.isErpNotified(), "发料没过账，红冲不能通知 ERP");
        assertTrue(result.getReason().contains("ERP 从未记账"), "回执要说明判定依据: " + result.getReason());
        assertEquals("REVERSED", statusOfIssue());
        assertEquals(0, countReturnedEvents(), "不得写反向入库事件：ERP 会退回一笔从没收到过的料");
        assertEquals("DEAD", statusOfEvent(), "原发料事件不动：它是错误证据，撤销要显式走入口");
    }

    @Test
    @DisplayName("N2 发料 SENT 后红冲：老行为不变，仍推 MATERIAL_RETURNED 并保留 scene")
    void syncedIssueReversesWithReturnEvent() {
        seed("SENT", "NORMAL", null);

        MaterialIssueReverseResult result = issueService.reverse(ISSUE);

        assertTrue(result.isErpNotified(), "发料已过账，红冲必须通知 ERP");
        assertEquals(1, countReturnedEvents());
        Map<String, Object> payload = returnedPayload();
        assertEquals(DOC, payload.get("issueDocNo"), "被冲的就是本单");
        assertEquals("NORMAL", payload.get("scene"), "普通领料场景要带 NORMAL，否则处理器无法分流");
    }

    @Test
    @DisplayName("N3 委外发料 DEAD 后红冲：只本地红冲，不写事件（不触发委外退货校验）")
    void subcontractDeadIssueReversesLocallyOnly() {
        seed("DEAD", "SUBCONTRACT", "SC202612-099");

        MaterialIssueReverseResult result = issueService.reverse(ISSUE);

        assertFalse(result.isErpNotified());
        assertEquals("REVERSED", statusOfIssue());
        assertEquals(0, countReturnedEvents(), "委外场景推退货会被 ERP 按「可退 0」拒成新死信（M122 的起因）");
    }

    // ---------------------------------------------------------------- D2/D3 撤销入口

    @Test
    @DisplayName("N4 撤销入口 happy path：IGNORED + 错误留痕 + 原因落 remark，领料单 REVERSED")
    void revokeLocalArchivesEventAndReversesIssue() {
        seed("DEAD", "NORMAL", null);

        OutboxRevokeResult result = opsService.revokeLocal(EVENT, "发料超发 7 件，错单作废");

        assertEquals("IGNORED", result.getStatus());
        assertFalse(result.isErpNotified());
        assertEquals(DOC, result.getIssueDocNo());
        assertEquals(ISSUE, result.getIssueId());
        assertEquals("IGNORED", statusOfEvent());
        String lastError = jdbc.queryForObject("SELECT last_error FROM sys_outbox WHERE id = " + EVENT, String.class);
        assertTrue(lastError.contains("已本地撤销"), "原错误必须留在 last_error 里（撤了不代表错没错）: " + lastError);
        String remark = jdbc.queryForObject("SELECT remark FROM sys_outbox WHERE id = " + EVENT, String.class);
        assertTrue(remark.contains("发料超发 7 件"), "撤销原因要落 remark: " + remark);
        assertEquals("REVERSED", statusOfIssue());
        assertTrue(issueRemark().contains("撤销："), "领料单 remark 也要留痕: " + issueRemark());
        assertEquals(0, countReturnedEvents());
    }

    @Test
    @DisplayName("N5 撤销已 SENT 的事件：30048，且不动单据")
    void revokeSentRejected() {
        seed("SENT", "NORMAL", null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> opsService.revokeLocal(EVENT, "误操作"));
        assertEquals(ErrorCode.OUTBOX_REVOKE_REJECTED.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("已过账"), "提示要说清为什么不能撤: " + ex.getMessage());
        assertEquals("ISSUED", statusOfIssue());
        assertEquals("SENT", statusOfEvent());
    }

    @Test
    @DisplayName("N6 撤销 MATERIAL_RETURNED 死信：30048（撤退货要另一套补偿链）")
    void revokeOtherTopicRejected() {
        seed("DEAD", "NORMAL", null);
        jdbc.update("UPDATE sys_outbox SET topic = 'MATERIAL_RETURNED' WHERE id = " + EVENT);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> opsService.revokeLocal(EVENT, "误操作"));
        assertEquals(ErrorCode.OUTBOX_REVOKE_REJECTED.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("MATERIAL_RETURNED"), ex.getMessage());
        assertEquals("ISSUED", statusOfIssue());
    }

    @Test
    @DisplayName("N7 撤销有退料记录的领料单：30035，事件与单据都不动（与 reverse 同口径）")
    void revokeWithReturnRecordsRejected() {
        seed("DEAD", "NORMAL", null);
        jdbc.update("INSERT INTO wo_material_return (id, tenant_id, doc_no, work_order_id, issue_id, "
                        + "status, version, deleted) VALUES (?, 1, 'RT202612310001', ?, ?, 'RETURNED', 0, FALSE)",
                9_600_010L, ISSUE, ISSUE);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> opsService.revokeLocal(EVENT, "整单作废"));
        assertEquals(ErrorCode.MATERIAL_RETURN_CONFLICT.getCode(), ex.getCode());
        assertEquals("ISSUED", statusOfIssue());
        assertEquals("DEAD", statusOfEvent(), "撤销失败不能把事件置成 IGNORED");
    }

    @Test
    @DisplayName("N8 撤销后一键重推：IGNORED 不会被重新捞回，也不会重试")
    void ignoredNotPickedByRepush() {
        seed("DEAD", "NORMAL", null);
        opsService.revokeLocal(EVENT, "错单作废");

        OutboxRepushResult repush = opsService.repush(new OutboxRepushRequest());
        assertEquals(0, repush.getMatched(), "撤销完不该还有可推的事件: matched=" + repush.getMatched());
        assertEquals("IGNORED", statusOfEvent(), "重推不得改写已归档的事件");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> opsService.revokeLocal(EVENT, "再撤一次"));
        assertEquals(ErrorCode.OUTBOX_REVOKE_REJECTED.getCode(), ex.getCode(), "重复撤销要拒");
    }

    // ---------------------------------------------------------------- D4 下游口径

    @Test
    @DisplayName("N9 撤销后退出成本缺口台账：改为 REVERSED 即不再算「已发无成本」")
    void reversedLineLeavesCostGap() {
        seed("DEAD", "NORMAL", null);
        assertEquals(1, gapService.page(1, 20, DOC, null, null).getTotal(), "造数应落在缺口台账里（已发 10、成本 0）");

        opsService.revokeLocal(EVENT, "错单作废");

        assertEquals(0, gapService.page(1, 20, DOC, null, null).getTotal(),
                "红冲后不该再被催补成本：这张单的料根本没发出去");
    }

    @Test
    @DisplayName("N10 撤销后不再计入「MES 已发」：对账口径同样只看 ISSUED")
    void reversedLineExcludedFromIssuedTotal() {
        seed("DEAD", "NORMAL", null);
        assertEquals(0, issuedQtyOfDoc().compareTo(new BigDecimal("10")));

        opsService.revokeLocal(EVENT, "错单作废");

        assertEquals(0, issuedQtyOfDoc().compareTo(BigDecimal.ZERO), "已发合计要回到 0，否则对账差永远挂着");
    }

    // ---------------------------------------------------------------- 辅助

    /** 造一张 ISSUED 领料单 + 一行（无批次、成本 0）+ 一条指定状态的事件 */
    private void seed(String eventStatus, String scene, String subcontractNo) {
        jdbc.update("INSERT INTO wo_material_issue (id, tenant_id, doc_no, work_order_id, work_order_doc_no, "
                        + "issue_time, status, issue_scene, subcontract_no, version, deleted) "
                        + "VALUES (?, 1, ?, 9_600_100, 'WO-M122-1', CURRENT_TIMESTAMP, 'ISSUED', ?, ?, 0, FALSE)",
                ISSUE, DOC, scene, subcontractNo);
        jdbc.update("INSERT INTO wo_material_issue_line (id, tenant_id, doc_no, issue_id, line_no, material_id, "
                        + "material_code, issue_qty, returned_qty, scrapped_qty, issued_cost_amount, "
                        + "returned_cost_amount, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, 1, 9_600_200, 'M-M122-A', 10, 0, 0, 0, 0, 'ISSUED', 0, FALSE)",
                LINE, DOC, ISSUE);
        jdbc.update("INSERT INTO sys_outbox (id, tenant_id, doc_no, topic, payload, send_status, status, "
                        + "retry_count, version, deleted) VALUES (?, 1, ?, 'MATERIAL_ISSUED', ?, ?, 'NEW', 0, 0, FALSE)",
                EVENT, DOC, "{\"issueDocNo\":\"" + DOC + "\",\"workOrderDocNo\":\"WO-M122-1\"}", eventStatus);
    }

    private void cleanup() {
        jdbc.update("DELETE FROM sys_outbox WHERE doc_no = ? OR id >= 9790000", DOC);
        jdbc.update("DELETE FROM wo_material_return WHERE issue_id = ?", ISSUE);
        jdbc.update("DELETE FROM wo_material_issue_line WHERE issue_id = ?", ISSUE);
        jdbc.update("DELETE FROM wo_material_issue WHERE id = ?", ISSUE);
    }

    private String statusOfIssue() {
        return jdbc.queryForObject("SELECT status FROM wo_material_issue WHERE id = " + ISSUE, String.class);
    }

    private String issueRemark() {
        String remark = jdbc.queryForObject("SELECT remark FROM wo_material_issue WHERE id = " + ISSUE, String.class);
        return remark == null ? "" : remark;
    }

    private String statusOfEvent() {
        return jdbc.queryForObject("SELECT send_status FROM sys_outbox WHERE id = " + EVENT, String.class);
    }

    private int countReturnedEvents() {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_outbox WHERE topic = 'MATERIAL_RETURNED' AND doc_no = ?", Integer.class, DOC);
        return count == null ? 0 : count;
    }

    private Map<String, Object> returnedPayload() {
        String payload = jdbc.queryForObject(
                "SELECT payload FROM sys_outbox WHERE topic = 'MATERIAL_RETURNED' AND doc_no = ?", String.class, DOC);
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(payload, Map.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private BigDecimal issuedQtyOfDoc() {
        return jdbc.queryForObject("SELECT COALESCE(SUM(l.issue_qty), 0) FROM wo_material_issue_line l "
                + "JOIN wo_material_issue h ON h.id = l.issue_id "
                + "WHERE h.deleted = FALSE AND l.deleted = FALSE AND h.status = 'ISSUED' AND h.doc_no = ?",
                BigDecimal.class, DOC);
    }
}
