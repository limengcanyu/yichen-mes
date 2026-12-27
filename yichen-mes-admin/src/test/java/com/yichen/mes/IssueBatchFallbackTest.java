package com.yichen.mes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.StockWriteRequest;
import com.yichen.mes.openapi.dto.StockWriteResponse;
import com.yichen.mes.openapi.outbox.MaterialIssueHandler;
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
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M111 领料出库批次降级与回写。口径见 docs/issue-batch-fallback-design.md。
 *
 * <p>要锁死的四件事（对应用例）：
 * <ol>
 *   <li>只在「带了 MES 自造批次 + ERP 说 30001」时才换方式重试，且只降一次；</li>
 *   <li>降级请求<b>不带批次</b>、<b>幂等键不变</b>——首次已被 30001 拒、库存未动；</li>
 *   <li>成功后把 ERP 实际批次写回领料行，<b>batch_id 显式清空</b>（否则指向一个没出库的批次）；</li>
 *   <li>备注留痕必须幂等——事件重试会重复走降级，`[M111]` 不能攒成多段。</li>
 * </ol>
 *
 * <p>桩用 {@code @TestConfiguration} + {@code @Primary}（AGENTS 坑 26：Mockito inline 在本机 JDK 上会
 * 连 Spring 上下文一起弄挂），并显式 {@code TenantContext.setTenantId(1L)}（坑 166：投放器清租户后
 * 回查会落到 tenant 0，批量跑才暴露）。
 */
@Import(IssueBatchFallbackTest.Stub.class)
class IssueBatchFallbackTest extends PostgresIntegrationTest {

    private static final Long MATERIAL_ID = 9_500_001L;

    /** MES 自造批次：ERP 里根本没有这个批次桶 */
    private static final String MES_BATCH = "MAT-001-20261216-9001";

    /** ERP 真实批次（跨批出库时逗号串） */
    private static final String ERP_BATCHES = "C-2128703411397332993-20261226-0001,DEFAULT";

    @Autowired
    private MaterialIssueHandler handler;

    @Autowired
    private ErpIntegrationProperties properties;

    @Autowired
    private ObjectMapper objectMapper;

    private long idSeq = 9_600_000L;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        Stub.reset();
        jdbc.update("DELETE FROM wo_material_issue_line");
        jdbc.update("DELETE FROM wo_material_issue");
        properties.setEnabled(true);
        properties.setIssueBatchFallback(true);
        properties.setDefaultIssueWarehouseId(1_000L);
    }

    @AfterEach
    void tearDown() {
        properties.setIssueBatchFallback(true);
        properties.setDefaultIssueWarehouseId(null);
        Stub.reset();
        TenantContext.clear();
    }

    // ---------- 1. 降级本身 ----------

    @Test
    @DisplayName("MES 批次在 ERP 无可用量 → 第二次请求不带批次、按 FIFO，幂等键不变")
    void batchMismatchFallsBackToFifo() {
        Long lineId = seedIssue("MR-M111-01", MES_BATCH);
        Stub.failWithBatch = ErpOpenApiClient.ERP_STOCK_NOT_ENOUGH;

        String note = handler.handle(event("MR-M111-01", lineId, MES_BATCH, null));

        assertEquals(2, Stub.calls.size(), "第一次带批次被拒，第二次降级");
        StockWriteRequest first = Stub.calls.get(0);
        StockWriteRequest second = Stub.calls.get(1);
        assertEquals(MES_BATCH, first.getBatchNo());
        assertNull(second.getBatchNo(), "降级请求必须不带批次，交给 ERP 跨批分配");
        assertEquals("FIFO", second.getStrategy());
        assertEquals(first.getIdempotencyKey(), second.getIdempotencyKey(),
                "幂等键必须不变：首次已被 30001 拒、库存未动；超时重投也靠它挡重复扣减");
        assertEquals("MR:MR-M111-01:1", second.getIdempotencyKey());
        assertTrue(note.contains("批次降级 1 行"), "投递说明里要留下降级行数，运维页才看得见");
    }

    @Test
    @DisplayName("降级成功后把 ERP 实际批次写回领料行")
    void fallbackWritesErpBatch() {
        Long lineId = seedIssue("MR-M111-02", MES_BATCH);
        Stub.failWithBatch = ErpOpenApiClient.ERP_STOCK_NOT_ENOUGH;

        handler.handle(event("MR-M111-02", lineId, MES_BATCH, null));

        assertEquals(ERP_BATCHES, jdbc.queryForObject(
                "SELECT batch_no FROM wo_material_issue_line WHERE id = ?", String.class, lineId));
    }

    @Test
    @DisplayName("回写批次时必须清空 batch_id：旧 id 指向本地批次，而 ERP 是按另几个批次出的")
    void fallbackClearsBatchId() {
        Long lineId = seedIssue("MR-M111-03", MES_BATCH, 7_777L);
        Stub.failWithBatch = ErpOpenApiClient.ERP_STOCK_NOT_ENOUGH;

        handler.handle(event("MR-M111-03", lineId, MES_BATCH, null));

        assertNull(jdbc.queryForObject("SELECT batch_id FROM wo_material_issue_line WHERE id = ?",
                Long.class, lineId), "batch_id 必须显式置 NULL（updateById 跳 null，只能走 SQL）");
    }

    @Test
    @DisplayName("成本照常回写：降级只换批次，不改变金额来源")
    void fallbackStillRecordsCost() {
        Long lineId = seedIssue("MR-M111-04", MES_BATCH);
        Stub.failWithBatch = ErpOpenApiClient.ERP_STOCK_NOT_ENOUGH;
        Stub.costAmount = new BigDecimal("95.5000");

        handler.handle(event("MR-M111-04", lineId, MES_BATCH, null));

        assertEquals(0, new BigDecimal("95.5000").compareTo(jdbc.queryForObject(
                "SELECT issued_cost_amount FROM wo_material_issue_line WHERE id = ?", BigDecimal.class, lineId)));
    }

    @Test
    @DisplayName("备注留痕：写清「原批次 → ERP 批次」")
    void fallbackAppendsRemark() {
        Long lineId = seedIssue("MR-M111-05", MES_BATCH);
        Stub.failWithBatch = ErpOpenApiClient.ERP_STOCK_NOT_ENOUGH;

        handler.handle(event("MR-M111-05", lineId, MES_BATCH, null));

        String remark = jdbc.queryForObject("SELECT remark FROM wo_material_issue_line WHERE id = ?",
                String.class, lineId);
        assertTrue(remark.contains("[M111]"), "留痕前缀必须一眼可搜");
        assertTrue(remark.contains(MES_BATCH), "要留下原批次，否则事后说不清改过什么");
        assertTrue(remark.contains(ERP_BATCHES), "要留下 ERP 实际批次");
    }

    // ---------- 2. 不该降级的场合（反向） ----------

    @Test
    @DisplayName("本来就带序列号 → 不降级：跨批分配会破坏「哪几件出库」的事实")
    void serialLineDoesNotFallback() {
        Long lineId = seedIssue("MR-M111-11", MES_BATCH);
        Stub.failWithBatch = ErpOpenApiClient.ERP_STOCK_NOT_ENOUGH;

        assertThrows(ErpCallException.class,
                () -> handler.handle(event("MR-M111-11", lineId, MES_BATCH, "SN-1,SN-2")));

        assertEquals(1, Stub.calls.size(), "序列号物料只允许一次尝试");
        assertEquals(MES_BATCH, jdbc.queryForObject(
                "SELECT batch_no FROM wo_material_issue_line WHERE id = ?", String.class, lineId),
                "没降级就不能动批次");
    }

    @Test
    @DisplayName("本来没带批次 → 不降级：ERP 已经按 FIFO 跨批了，再试一次没有意义")
    void noBatchFromStartDoesNotFallback() {
        Long lineId = seedIssue("MR-M111-12", null);
        Stub.failWithoutBatch = ErpOpenApiClient.ERP_STOCK_NOT_ENOUGH;

        assertThrows(ErpCallException.class, () -> handler.handle(event("MR-M111-12", lineId, null, null)));

        assertEquals(1, Stub.calls.size());
        assertNull(Stub.calls.get(0).getBatchNo());
    }

    @Test
    @DisplayName("非 30001 的错误不降级：签名/参数/权限错误换方式也不会好")
    void otherErrorCodeDoesNotFallback() {
        Long lineId = seedIssue("MR-M111-13", MES_BATCH);
        Stub.failWithBatch = 401;

        ErpCallException e = assertThrows(ErpCallException.class,
                () -> handler.handle(event("MR-M111-13", lineId, MES_BATCH, null)));

        assertEquals(401, e.getCode());
        assertEquals(1, Stub.calls.size());
    }

    @Test
    @DisplayName("开关关掉 → 回到老行为，一次都不多试")
    void fallbackDisabledByConfig() {
        properties.setIssueBatchFallback(false);
        Long lineId = seedIssue("MR-M111-14", MES_BATCH);
        Stub.failWithBatch = ErpOpenApiClient.ERP_STOCK_NOT_ENOUGH;

        assertThrows(ErpCallException.class, () -> handler.handle(event("MR-M111-14", lineId, MES_BATCH, null)));

        assertEquals(1, Stub.calls.size());
    }

    // ---------- 3. 降级也失败 ----------

    @Test
    @DisplayName("降级后仍不足：消息同时给出「跨批可用量」与原批次，运维能分清没货还是批次不对")
    void fallbackFailureMessageKeepsOriginal() {
        Long lineId = seedIssue("MR-M111-21", MES_BATCH);
        Stub.failWithBatch = ErpOpenApiClient.ERP_STOCK_NOT_ENOUGH;
        Stub.failWithoutBatch = ErpOpenApiClient.ERP_STOCK_NOT_ENOUGH;
        Stub.messageWithoutBatch = "库存不足：跨 2 个批次可用 34，需要 80";

        ErpCallException e = assertThrows(ErpCallException.class,
                () -> handler.handle(event("MR-M111-21", lineId, MES_BATCH, null)));

        assertTrue(e.getMessage().contains("[M111]"), "必须标出这是降级后的失败");
        assertTrue(e.getMessage().contains("跨 2 个批次可用 34"), "新口径的可用量要透出来");
        assertTrue(e.getMessage().contains(MES_BATCH), "原批次要保留，否则看不出根因是批次对不上");
        assertEquals(ErpOpenApiClient.ERP_STOCK_NOT_ENOUGH, e.getCode());
    }

    // ---------- 4. 重复投递（事件重试） ----------

    @Test
    @DisplayName("重复走降级：批次与备注都不重复攒，第二次降级不再追加 [M111]")
    void remarkAppendIsIdempotent() {
        Long lineId = seedIssue("MR-M111-31", MES_BATCH);
        Stub.failWithBatch = ErpOpenApiClient.ERP_STOCK_NOT_ENOUGH;

        handler.handle(event("MR-M111-31", lineId, MES_BATCH, null));
        // 第二次模拟「投放器重试」：载荷仍是老批次（事件里的快照不会变）
        handler.handle(event("MR-M111-31", lineId, MES_BATCH, null));

        String remark = jdbc.queryForObject("SELECT remark FROM wo_material_issue_line WHERE id = ?",
                String.class, lineId);
        assertEquals(1, countOccurrences(remark, "[M111]"), "重试 5 次不能攒 5 段备注把 varchar(500) 撑满");
        assertEquals(ERP_BATCHES, jdbc.queryForObject(
                "SELECT batch_no FROM wo_material_issue_line WHERE id = ?", String.class, lineId));
        assertFalse(remark.length() > 500, "备注不能超列宽");
    }

    // ---------- 造数 ----------

    private Long seedIssue(String docNo, String batchNo) {
        return seedIssue(docNo, batchNo, null);
    }

    private Long seedIssue(String docNo, String batchNo, Long batchId) {
        long issueId = ++idSeq;
        jdbc.update("INSERT INTO wo_material_issue (id, tenant_id, doc_no, work_order_id, work_order_doc_no, "
                        + "issue_time, status) VALUES (?, 1, ?, ?, ?, now(), 'ISSUED')",
                issueId, docNo, issueId, "WO-" + docNo);
        long lineId = ++idSeq;
        jdbc.update("INSERT INTO wo_material_issue_line (id, tenant_id, issue_id, line_no, material_id, "
                        + "material_code, issue_qty, batch_id, batch_no, issued_cost_amount, returned_qty) "
                        + "VALUES (?, 1, ?, 1, ?, 'MAT-001', 20, ?, ?, 0, 0)",
                lineId, issueId, MATERIAL_ID, batchId, batchNo);
        return lineId;
    }

    private OutboxEvent event(String docNo, Long lineId, String batchNo, String serialNos) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("issueDocNo", docNo);
        payload.put("workOrderDocNo", "WO-" + docNo);
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("lineNo", 1);
        line.put("materialId", MATERIAL_ID);
        line.put("quantity", 20);
        line.put("batchNo", batchNo);
        line.put("serialNos", serialNos);
        line.put("issueLineId", lineId);
        payload.put("lines", List.of(line));

        OutboxEvent event = new OutboxEvent();
        event.setTopic("MATERIAL_ISSUED");
        try {
            event.setPayload(objectMapper.writeValueAsString(payload));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return event;
    }

    private int countOccurrences(String text, String needle) {
        int count = 0;
        int from = 0;
        while (true) {
            int at = text.indexOf(needle, from);
            if (at < 0) {
                return count;
            }
            count++;
            from = at + needle.length();
        }
    }

    /**
     * ERP 桩：带批次时按 {@link #failWithBatch} 抛错（默认 30001，模拟「该批次桶可用 0」），
     * 不带批次时按 {@link #failWithoutBatch} 抛错（默认成功，模拟 ERP 跨批分配成功）。
     */
    @TestConfiguration
    static class Stub {

        /** 每次 outbound 的完整请求，用来断言「第二次不带批次、幂等键不变」 */
        static volatile List<StockWriteRequest> calls = new ArrayList<>();

        /** 带批次时抛的错误码；null = 成功 */
        static volatile Integer failWithBatch = ErpOpenApiClient.ERP_STOCK_NOT_ENOUGH;

        /** 不带批次时抛的错误码；null = 成功 */
        static volatile Integer failWithoutBatch;

        /** 不带批次失败时的原文（模拟 ERP 的跨批提示） */
        static volatile String messageWithoutBatch = "库存不足：可用 0，需要 20";

        static volatile BigDecimal costAmount = new BigDecimal("100.0000");

        static void reset() {
            calls = new ArrayList<>();
            failWithBatch = ErpOpenApiClient.ERP_STOCK_NOT_ENOUGH;
            failWithoutBatch = null;
            messageWithoutBatch = "库存不足：可用 0，需要 20";
            costAmount = new BigDecimal("100.0000");
        }

        @Bean
        @Primary
        ErpOpenApiClient stubErpClient(ErpIntegrationProperties properties, ObjectMapper objectMapper) {
            return new ErpOpenApiClient(properties, objectMapper) {
                @Override
                public StockWriteResponse outbound(StockWriteRequest request) {
                    calls.add(request);
                    boolean withBatch = StringUtils.hasText(request.getBatchNo());
                    Integer code = withBatch ? failWithBatch : failWithoutBatch;
                    if (code != null) {
                        throw new ErpCallException(code,
                                "ERP 业务错误：" + (withBatch ? "库存不足：可用 0，需要 20"
                                        + "（同一物料其它批次尚有可用量：批次 C-… 18、批次 DEFAULT 16，请指定批次出库）"
                                        : messageWithoutBatch),
                                code == ErpOpenApiClient.ERP_STOCK_NOT_ENOUGH);
                    }
                    StockWriteResponse response = new StockWriteResponse();
                    response.setBizNo("MO" + calls.size());
                    response.setBatchNos(withBatch ? request.getBatchNo() : ERP_BATCHES);
                    response.setCostAmount(costAmount);
                    response.setIdempotent(false);
                    return response;
                }
            };
        }
    }
}
