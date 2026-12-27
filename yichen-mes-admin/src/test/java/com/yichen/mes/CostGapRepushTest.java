package com.yichen.mes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.CostGapBackfillResult;
import com.yichen.mes.openapi.dto.CostGapPage;
import com.yichen.mes.openapi.dto.CostGapRepushResult;
import com.yichen.mes.openapi.dto.ErpCostDto;
import com.yichen.mes.openapi.dto.StockWriteRequest;
import com.yichen.mes.openapi.dto.StockWriteResponse;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.service.MaterialCostGapService;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M108 缺口一键重推 DEAD 事件。口径见 docs/cost-gap-repush-design.md。
 *
 * <p>最容易错的四件事（对应用例）：
 * <ol>
 *   <li>只重推 FAILED/DEAD —— SENT 与 NEW 一律不动（否则会把已经推成功的事件再推一遍）；</li>
 *   <li>只重推台账里的单号 —— 库里别处的 DEAD 不属于这个动作的责任；</li>
 *   <li>重置要清 retry_count / next_retry_at，但 <b>保留 last_error</b>（下次投递覆盖，便于对照）；</li>
 *   <li>「台账有缺口但一条事件都没有」必须单独报出来，不能悄悄当成成功。</li>
 * </ol>
 *
 * <p>测试环境 {@code yichen.mes.erp.enabled} 默认 false：{@code dispatchOnce()} 直接返回 0，
 * 事件停在被重置后的 NEW 上，状态断言才稳定。需要投递的用例自己把开关打开，并在 {@link #restore()}
 * 里还原——{@link ErpIntegrationProperties} 是单例 bean，改了会影响别的用例。
 */
@Import(CostGapRepushTest.Stub.class)
class CostGapRepushTest extends PostgresIntegrationTest {

    private static final Long MATERIAL_A = 9_300_001L;
    private static final String BATCH_A = "B-M108-A";

    @Autowired
    private MaterialCostGapService gapService;

    @Autowired
    private ErpIntegrationProperties properties;

    private long idSeq = 9_400_000L;

    @BeforeEach
    void resetStub() {
        Stub.costs = List.of();
        Stub.outboundCalls = new ArrayList<>();
        Stub.outboundCost = null;
        properties.setEnabled(false);
    }

    @AfterEach
    void restore() {
        properties.setEnabled(false);
        properties.setDefaultIssueWarehouseId(null);
        Stub.outboundCost = null;
    }

    // ---------- 1. 只重推 DEAD ----------

    @Test
    @DisplayName("只重推 DEAD/FAILED：SENT 与 NEW 保持原状，跳过数如实返回")
    void onlyDeadAndFailedAreReset() {
        seedGapIssue("MR-M108-01");
        seedGapIssue("MR-M108-02");
        seedGapIssue("MR-M108-03");
        seedEvent("MR-M108-01", "DEAD", 5, "ERP 连接超时");
        seedEvent("MR-M108-02", "SENT", 0, null);
        seedEvent("MR-M108-03", "NEW", 1, null);

        CostGapRepushResult r = gapService.repush(List.of("MR-M108-01", "MR-M108-02", "MR-M108-03"));

        assertEquals(3, r.getRequestedDocs());
        assertEquals(1, r.getEventsReset(), "只有 DEAD 那条可重置");
        assertEquals(0, r.getEventsSkipped(), "SENT/NEW 不在候选里，交给查询过滤，不该算 skipped");
        assertEquals("NEW", sendStatus("MR-M108-01"));
        assertEquals("SENT", sendStatus("MR-M108-02"), "SENT 不能被改回 NEW，否则会重复投递");
        assertEquals("NEW", sendStatus("MR-M108-03"));
        assertTrue(r.getDocsWithoutEvent().isEmpty());
    }

    @Test
    @DisplayName("FAILED 也能重推：不只看 DEAD")
    void failedIsRetryable() {
        seedGapIssue("MR-M108-04");
        seedEvent("MR-M108-04", "FAILED", 2, "ERP 500");

        CostGapRepushResult r = gapService.repush(List.of("MR-M108-04"));

        assertEquals(1, r.getEventsReset());
        assertEquals("NEW", sendStatus("MR-M108-04"));
    }

    // ---------- 2. 只碰台账里的单号 ----------

    @Test
    @DisplayName("库里别处的 DEAD 事件不受影响：重推范围只由入参单号决定")
    void otherDocsUntouched() {
        seedGapIssue("MR-M108-11");
        seedEvent("MR-M108-11", "DEAD", 5, "boom");
        // 另一张没有任何缺口的单（或者根本没进台账）也有 DEAD
        seedEvent("MR-M108-99", "DEAD", 5, "boom");

        CostGapRepushResult r = gapService.repush(List.of("MR-M108-11"));

        assertEquals(1, r.getEventsReset());
        assertEquals("NEW", sendStatus("MR-M108-11"));
        assertEquals("DEAD", sendStatus("MR-M108-99"), "不在台账里的 DEAD 不该被这个动作顺手改掉");
    }

    // ---------- 3. 重置的字段口径 ----------

    @Test
    @DisplayName("重置清 retry_count 与 next_retry_at，但保留 last_error 供下次投递对照")
    void resetClearsBackoffKeepsLastError() {
        seedGapIssue("MR-M108-21");
        seedEvent("MR-M108-21", "DEAD", 7, "ERP 连接超时：connect timed out");

        gapService.repush(List.of("MR-M108-21"));

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT send_status, retry_count, next_retry_at, last_error FROM sys_outbox WHERE doc_no = ?",
                "MR-M108-21");
        assertEquals("NEW", row.get("send_status"));
        assertEquals(0, ((Number) row.get("retry_count")).intValue());
        assertNull(row.get("next_retry_at"), "退避时间必须清掉，否则重投后还要干等");
        assertEquals("ERP 连接超时：connect timed out", row.get("last_error"), "last_error 保留到下次投递覆盖");
    }

    // ---------- 4. 不传单号：从台账取 DEAD ----------

    @Test
    @DisplayName("不传单号：自动取台账里 DEAD 的单号，SENT 的单不进候选")
    void defaultsToDeadDocsInLedger() {
        seedGapIssue("MR-M108-31");
        seedGapIssue("MR-M108-32");
        seedEvent("MR-M108-31", "DEAD", 5, "boom");
        seedEvent("MR-M108-32", "SENT", 0, null);

        CostGapRepushResult r = gapService.repush(null);

        assertEquals(1, r.getRequestedDocs(), "只有 DEAD 那单进候选");
        assertEquals(1, r.getEventsReset());
        assertFalse(r.isTruncated());
        assertEquals("NEW", sendStatus("MR-M108-31"));
        assertEquals("SENT", sendStatus("MR-M108-32"));
    }

    @Test
    @DisplayName("显式单号超过 50 个 → 10001；不传单号时超 50 张只处理 50 张并置 truncated")
    void limitIsEnforced() {
        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            tooMany.add("MR-M108-X" + i);
        }
        BusinessException ex = assertThrows(BusinessException.class, () -> gapService.repush(tooMany));
        assertTrue(ex.getMessage().contains("最多 50"));

        for (int i = 0; i < 51; i++) {
            seedGapIssue("MR-M108-Y" + i);
            seedEvent("MR-M108-Y" + i, "DEAD", 5, "boom");
        }
        CostGapRepushResult r = gapService.repush(null);
        assertTrue(r.isTruncated(), "51 张要报截断，不能悄悄少处理一张");
        assertEquals(50, r.getRequestedDocs());
        assertEquals(50, r.getEventsReset());
    }

    // ---------- 5. 没有事件 ----------

    @Test
    @DisplayName("台账有缺口但一条事件都没有：进 docsWithoutEvent，不算失败")
    void docWithoutEventIsReported() {
        seedGapIssue("MR-M108-41");
        seedGapIssue("MR-M108-42");
        seedEvent("MR-M108-41", "DEAD", 5, "boom");
        // MR-M108-42 没有事件

        CostGapRepushResult r = gapService.repush(List.of("MR-M108-41", "MR-M108-42"));

        assertEquals(1, r.getEventsReset());
        assertEquals(List.of("MR-M108-42"), r.getDocsWithoutEvent(), "没有事件的单只能人工处理，必须报出来");
        assertTrue(r.getGapLinesAfter() >= 2, "两个缺口都还在（enabled=false 没投递、也没补成本）");
    }

    // ---------- 6. 集成关闭 ----------

    @Test
    @DisplayName("ERP 集成关闭：dispatched=0，事件停在 NEW 等调度器，接口不报错")
    void disabledIntegrationLeavesEventsNew() {
        seedGapIssue("MR-M108-51");
        seedEvent("MR-M108-51", "DEAD", 5, "boom");

        CostGapRepushResult r = gapService.repush(List.of("MR-M108-51"));

        assertEquals(0, r.getDispatched());
        assertEquals("NEW", sendStatus("MR-M108-51"));
        assertEquals(1, r.getGapLinesAfter());

        // 失败原因必须能带到台账上：重推后仍失败时，用户靠它判断该补库存还是改主数据
        CostGapPage page = gapService.page(1, 20, "MR-M108-51", null, null);
        assertEquals("boom", page.getRecords().get(0).getEventError(), "DEAD 遗留的失败原因必须带到台账上");
    }

    // ---------- 7. 全链路：重推 → 投递 → 成本回写 → 缺口归零 ----------

    @Test
    @DisplayName("重推 + 投递成功：成本回写到领料行，剩余缺口归零（M107 补齐不再是必需品）")
    void repushThenDispatchClosesGap() {
        Long lineId = seedGapIssueWithLine("MR-M108-61", "4");
        seedEvent("MR-M108-61", "DEAD", 5, "ERP 连接超时");
        properties.setEnabled(true);
        properties.setDefaultIssueWarehouseId(1_000L);
        Stub.outboundCost = new BigDecimal("40.0000");

        CostGapRepushResult r = gapService.repush(List.of("MR-M108-61"));

        assertEquals(1, r.getEventsReset());
        assertEquals(1, r.getDispatched(), "开启集成后同步投递应成功 1 条");
        assertEquals("SENT", sendStatus("MR-M108-61"));
        assertEquals(0, r.getGapLinesAfter(), "成本回写后缺口应归零");
        assertEquals(0, new BigDecimal("40").compareTo(
                jdbc.queryForObject("SELECT issued_cost_amount FROM wo_material_issue_line WHERE id = ?",
                        BigDecimal.class, lineId)));
        assertEquals(1, Stub.outboundCalls.size());
        assertEquals("MR:MR-M108-61:1", Stub.outboundCalls.get(0),
                "幂等键按「单号 + 行号」推导，重推不会重复扣 ERP 库存");

        // 再点一次：没有可重置的事件，也不会重复投递
        CostGapRepushResult again = gapService.repush(List.of("MR-M108-61"));
        assertEquals(0, again.getEventsReset());
        assertEquals(1, Stub.outboundCalls.size(), "SENT 不该被再推一遍");

        // 账已平，M107 补齐只是空转
        CostGapBackfillResult backfill = gapService.backfill(List.of("MR-M108-61"));
        assertEquals(0, backfill.getPricedLines());
        assertEquals(0, backfill.getGapLinesAfter());
        assertNotNull(gapService.page(1, 20, "MR-M108-61", null, null));
    }

    // ---------- 8. 同步投递不能弄丢调用方的租户 ----------

    @Test
    @DisplayName("同步投递失败后，调用方租户上下文必须原样保留（否则同请求里的查询落到 tenant 0）")
    void tenantContextSurvivesSyncDispatch() {
        // 真机坑：OutboxDispatcher.dispatch 的 finally 曾无条件 clear()，
        // 请求线程的租户被清掉后 gapLinesAfter 查成 0（库里还有缺口）。
        // 测试默认数据都在 tenant 0，清掉后仍是 0 查得到 —— 所以这条必须显式切到 tenant 1。
        long issueId = ++idSeq;
        jdbc.update("INSERT INTO wo_material_issue (id, tenant_id, doc_no, work_order_id, work_order_doc_no, "
                        + "issue_time, status) VALUES (?, 1, ?, ?, ?, now(), 'ISSUED')",
                issueId, "MR-M108-71", issueId, "WO-MR-M108-71");
        jdbc.update("INSERT INTO wo_material_issue_line (id, tenant_id, issue_id, line_no, material_id, "
                        + "material_code, issue_qty, batch_no, issued_cost_amount, returned_qty) "
                        + "VALUES (?, 1, ?, 1, ?, 'M-A', 4, ?, 0, 0)",
                ++idSeq, issueId, MATERIAL_A, BATCH_A);
        jdbc.update("INSERT INTO sys_outbox (id, tenant_id, doc_no, topic, payload, send_status, status, retry_count) "
                        + "VALUES (?, 1, 'MR-M108-71', 'MATERIAL_ISSUED', ?, 'DEAD', 'NEW', 5)",
                ++idSeq, payloadOf("MR-M108-71"));
        properties.setEnabled(true);
        properties.setDefaultIssueWarehouseId(1_000L);
        Stub.failOutbound = true;

        TenantContext.setTenantId(1L);
        try {
            CostGapRepushResult r = gapService.repush(List.of("MR-M108-71"));

            assertEquals(1L, TenantContext.getTenantId(), "投递结束必须还原调用方租户，不能清空");
            assertEquals(1, r.getRequestedDocs());
            assertEquals(1, r.getEventsReset());
            assertEquals(0, r.getDispatched(), "ERP 拒了，本轮投递成功 0 条");
            assertEquals(1, r.getGapLinesAfter(), "缺口还在：投递失败后回查必须看到这 1 行");
        } finally {
            TenantContext.clear();
            Stub.failOutbound = false;
        }
    }

    // ---------- 造数 ----------

    private void seedGapIssue(String docNo) {
        seedGapIssueWithLine(docNo, "1");
    }

    /** 一张 ISSUED 领料单 + 一行「有实发量、成本 0」的缺口行；返回领料行 id */
    private Long seedGapIssueWithLine(String docNo, String qty) {
        long issueId = ++idSeq;
        jdbc.update("INSERT INTO wo_material_issue (id, tenant_id, doc_no, work_order_id, work_order_doc_no, "
                        + "issue_time, status) VALUES (?, 0, ?, ?, ?, now(), 'ISSUED')",
                issueId, docNo, issueId, "WO-" + docNo);
        long lineId = ++idSeq;
        jdbc.update("INSERT INTO wo_material_issue_line (id, tenant_id, issue_id, line_no, material_id, "
                        + "material_code, issue_qty, batch_no, issued_cost_amount, returned_qty) "
                        + "VALUES (?, 0, ?, 1, ?, 'M-A', ?, ?, 0, 0)",
                lineId, issueId, MATERIAL_A, new BigDecimal(qty), BATCH_A);
        return lineId;
    }

    /**
     * 事件载荷必须是合法 JSON 且带 lines —— 投递用例会真走 {@code MaterialIssueHandler.handle}，
     * 缺行、缺物料都会直接判 DEAD。
     */
    private String payloadOf(String docNo) {
        return "{\"issueDocNo\":\"" + docNo + "\",\"workOrderDocNo\":\"WO-" + docNo + "\","
                + "\"lines\":[{\"lineNo\":1,\"materialId\":" + MATERIAL_A
                + ",\"quantity\":4,\"batchNo\":\"" + BATCH_A + "\"}]}";
    }

    private void seedEvent(String docNo, String sendStatus, int retryCount, String lastError) {
        jdbc.update("INSERT INTO sys_outbox (id, tenant_id, doc_no, topic, payload, send_status, status, "
                        + "retry_count, last_error) VALUES (?, 0, ?, 'MATERIAL_ISSUED', ?, ?, 'NEW', ?, ?)",
                ++idSeq, docNo, payloadOf(docNo), sendStatus, retryCount, lastError);
    }

    private String sendStatus(String docNo) {
        return jdbc.queryForObject("SELECT send_status FROM sys_outbox WHERE doc_no = ? ORDER BY id DESC LIMIT 1",
                String.class, docNo);
    }

    @TestConfiguration
    static class Stub {

        static volatile List<ErpCostDto> costs = List.of();

        /** 每次 outbound 的幂等键，用来断言「重推用同一把幂等键」 */
        static volatile List<String> outboundCalls = new ArrayList<>();

        /** 非 null 时 outbound 返回该成本金额（模拟 ERP 过账成功并回写成本） */
        static volatile BigDecimal outboundCost;

        /** true 时 outbound 抛不可恢复错误（模拟 ERP 拒单，例如库存不足） */
        static volatile boolean failOutbound;

        @Bean
        @Primary
        ErpOpenApiClient stubErpClient(ErpIntegrationProperties properties, ObjectMapper objectMapper) {
            return new ErpOpenApiClient(properties, objectMapper) {
                @Override
                public List<ErpCostDto> fetchCosts(List<String> bizNos) {
                    return costs.stream().filter(c -> bizNos.contains(c.getBizNo())).toList();
                }

                @Override
                public StockWriteResponse outbound(StockWriteRequest request) {
                    outboundCalls.add(request.getIdempotencyKey());
                    if (failOutbound) {
                        throw new ErpCallException(-1, "ERP 业务错误：库存不足：可用 0，需要 4", false);
                    }
                    StockWriteResponse response = new StockWriteResponse();
                    response.setBizNo("MO" + outboundCalls.size());
                    response.setCostAmount(outboundCost);
                    return response;
                }
            };
        }
    }
}
