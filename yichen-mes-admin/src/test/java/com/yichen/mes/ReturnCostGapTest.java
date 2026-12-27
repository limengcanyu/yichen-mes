package com.yichen.mes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.CostGapBackfillResult;
import com.yichen.mes.openapi.dto.CostGapPage;
import com.yichen.mes.openapi.dto.CostGapRow;
import com.yichen.mes.openapi.dto.ErpCostDto;
import com.yichen.mes.openapi.service.MaterialCostGapService;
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
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M109 退料成本缺口与偏差纠正。口径见 docs/return-cost-gap-design.md。
 *
 * <p>这一批用例锁的是三个真机缺陷：
 * <ol>
 *   <li>退料回填从没被触发（台账不列退料行）→ {@code returnGapWhenNeverWritten}；</li>
 *   <li>分次退被「已写就跳过」吞掉（真机 RT…003/004 少 3.2）→ {@code partialReturnTwiceWritesFullAmount}；</li>
 *   <li>ERP 成本聚合把 {@code COST_ADJ}（数量 0）算进退货成本 → {@code adjustedRowsDoNotPolluteCost}。</li>
 * </ol>
 *
 * <p>造数要点：退料偏差行必须 {@code issued_cost_amount > 0}（否则归领料缺口），
 * 且 {@code returned_cost_amount} 与 {@code round(issued/issue_qty*returned_qty, 4)} 不等。
 */
@Import(ReturnCostGapTest.Stub.class)
class ReturnCostGapTest extends PostgresIntegrationTest {

    private static final Long MATERIAL_A = 9_300_001L;
    private static final String BATCH_A = "B-M109-A";

    @Autowired
    private MaterialCostGapService gapService;

    private long idSeq = 9_400_000L;

    @BeforeEach
    void resetStub() {
        Stub.costs = List.of();
    }

    @Test
    @DisplayName("领料没成本的行归 ISSUE，不算退料偏差（同一次退料不能出现两行）")
    void issueGapOnlyWhenNoCost() {
        long issueId = seedIssue("MR-M109-01", "ISSUED", "WO-M109-01");
        seedLine(issueId, 1, "2", "0", BATCH_A, "1", "0");

        CostGapPage page = gapService.page(1, 20, null, null, null);

        assertEquals(1, page.getTotal(), "一行只算一次");
        CostGapRow row = page.getRecords().get(0);
        assertEquals("ISSUE", row.getGapType());
        assertNull(row.getExpectedReturnedCost(), "领料缺口没有应回写退料成本");
        assertEquals(1, page.getSummary().getIssueGapLines());
        assertEquals(0, page.getSummary().getReturnGapLines(), "领料没成本时退料成本无从算起，不得记成退料偏差");
    }

    @Test
    @DisplayName("退过料、退成本为 0 → 台账一行 RETURN，应回写 = 原领料单价 × 退量")
    void returnGapWhenNeverWritten() {
        long issueId = seedIssue("MR-M109-11", "ISSUED", "WO-1");
        seedLine(issueId, 1, "8", "80", BATCH_A, "8", "0");

        CostGapPage page = gapService.page(1, 20, null, null, null);

        assertEquals(1, page.getTotal());
        CostGapRow row = page.getRecords().get(0);
        assertEquals("RETURN", row.getGapType());
        assertEquals(0, new BigDecimal("80").compareTo(row.getExpectedReturnedCost()), "8 件 80 元全退 → 80");
        assertEquals(0, BigDecimal.ZERO.compareTo(row.getReturnedCostAmount()));
        assertEquals(1, page.getSummary().getReturnGapLines());
        assertEquals(0, page.getSummary().getIssueGapLines());
        assertEquals(0, new BigDecimal("8").compareTo(page.getSummary().getGapQty()), "退料偏差的数量计 returned_qty");
    }

    @Test
    @DisplayName("分次退：写了 3.2、应 6.4 的行也算偏差，补齐后覆盖成全量（B 类缺陷回归锁）")
    void partialReturnTwiceWritesFullAmount() {
        long issueId = seedIssue("MR-M109-21", "ISSUED", "WO-1");
        seedLine(issueId, 1, "2", "6.4", BATCH_A, "2", "3.2");
        // 两张退料单各退 1 件，累计退量 2
        long returnId1 = seedReturn("RT-M109-2101", "MR-M109-21", issueId);
        seedReturnLine(returnId1, 1, issueLineId("MR-M109-21", 1), "1");
        long returnId2 = seedReturn("RT-M109-2102", "MR-M109-21", issueId);
        seedReturnLine(returnId2, 1, issueLineId("MR-M109-21", 1), "1");

        CostGapPage before = gapService.page(1, 20, null, null, null);
        assertEquals(1, before.getTotal(), "写了一半的行必须进台账（判据是「不一致」不是「=0」）");

        CostGapBackfillResult r = gapService.backfill(List.of("MR-M109-21"));

        assertEquals(1, r.getReturnCorrectedLines(), "第二张退料单不能因为「已有金额」被吞掉");
        assertEquals(0, r.getGapLinesAfter());
        assertEquals(0, new BigDecimal("6.4").compareTo(lineReturnedCost("MR-M109-21", 1)));
    }

    @Test
    @DisplayName("应回写值来自原领料单价：3 件 30 元退 2 件 → 20.0000（不多不少）")
    void unitComesFromIssueCost() {
        long issueId = seedIssue("MR-M109-31", "ISSUED", "WO-1");
        seedLine(issueId, 1, "3", "30", BATCH_A, "2", "0");

        CostGapBackfillResult r = gapService.backfill(List.of("MR-M109-31"));

        assertEquals(1, r.getReturnCorrectedLines());
        assertEquals(0, new BigDecimal("20").compareTo(lineReturnedCost("MR-M109-31", 1)));
    }

    @Test
    @DisplayName("纠偏幂等：连点两次，第二次 returnCorrected=0、金额不变")
    void resyncIsIdempotent() {
        long issueId = seedIssue("MR-M109-41", "ISSUED", "WO-1");
        seedLine(issueId, 1, "4", "40", BATCH_A, "1", "0");
        Stub.costs = List.of(cost("MR-M109-41", MATERIAL_A, BATCH_A, "4", "10", "40"));

        CostGapBackfillResult first = gapService.backfill(List.of("MR-M109-41"));
        assertEquals(1, first.getReturnCorrectedLines());
        CostGapBackfillResult second = gapService.backfill(List.of("MR-M109-41"));

        assertEquals(0, second.getReturnCorrectedLines(), "第二次不该再改一遍");
        assertEquals(0, second.getGapLinesAfter());
        assertEquals(0, new BigDecimal("10").compareTo(lineReturnedCost("MR-M109-41", 1)));
    }

    @Test
    @DisplayName("领料成本还是 0 的行不写退成本：等领料缺口先补，别写出凭空来的金额")
    void skipReturnWhenIssueCostMissing() {
        long issueId = seedIssue("MR-M109-51", "ISSUED", "WO-1");
        seedLine(issueId, 1, "2", "0", BATCH_A, "2", "0");
        Stub.costs = List.of();

        CostGapBackfillResult r = gapService.backfill(List.of("MR-M109-51"));

        assertEquals(0, r.getReturnCorrectedLines());
        assertEquals(0, BigDecimal.ZERO.compareTo(lineReturnedCost("MR-M109-51", 1)));
        assertEquals(1, r.getGapLinesAfter(), "该行仍是领料缺口");
    }

    @Test
    @DisplayName("数量为 0 的调整流水（COST_ADJ）不参与成本聚合：单价不被重估金额污染")
    void adjustedRowsDoNotPolluteCost() {
        long issueId = seedIssue("MR-M109-61", "ISSUED", "WO-1");
        seedLine(issueId, 1, "4", "0", BATCH_A, "0", "0");
        // ERP：真实出库 8 件 80 元（单价 10）+ 一条数量 0、金额 999 的重估调整行
        Stub.costs = List.of(
                cost("MR-M109-61", MATERIAL_A, "DEFAULT", "8", "10", "80"),
                cost("MR-M109-61", MATERIAL_A, "DEFAULT", "0", "0", "999"));

        CostGapBackfillResult r = gapService.backfill(List.of("MR-M109-61"));

        assertEquals(1, r.getPricedLines());
        assertEquals(0, new BigDecimal("40").compareTo(lineCost("MR-M109-61", 1)),
                "4 件 × 单价 10 = 40；含调整行会算成 4 × (1079/8) = 539.5");
    }

    @Test
    @DisplayName("传 RT 单号也能补齐：解析到原领料单，不落 missing")
    void rtDocNoResolvesToIssueDoc() {
        long issueId = seedIssue("MR-M109-71", "ISSUED", "WO-1");
        seedLine(issueId, 1, "2", "6.4", BATCH_A, "1", "0");
        long returnId = seedReturn("RT-M109-7101", "MR-M109-71", issueId);
        seedReturnLine(returnId, 1, issueLineId("MR-M109-71", 1), "1");

        CostGapBackfillResult r = gapService.backfill(List.of("RT-M109-7101"));

        assertTrue(r.getMissingDocs().isEmpty(), "RT 单号不该进 missing：" + r.getMissingDocs());
        assertEquals(1, r.getReturnCorrectedLines());
        assertEquals(0, new BigDecimal("3.2").compareTo(lineReturnedCost("MR-M109-71", 1)), "退 1 件 = 3.2");
        assertEquals(0, r.getGapLinesAfter());
    }

    @Test
    @DisplayName("汇总按类型拆分：issueGapLines + returnGapLines = gapLines，筛选同口径")
    void summarySplitsByGapType() {
        long issueA = seedIssue("MR-M109-81", "ISSUED", "WO-A");
        seedLine(issueA, 1, "5", "0", BATCH_A, "0", "0");          // 领料缺口
        seedLine(issueA, 2, "3", "0", BATCH_A, "0", "0");          // 领料缺口
        long issueB = seedIssue("MR-M109-82", "ISSUED", "WO-B");
        seedLine(issueB, 1, "4", "40", BATCH_A, "4", "0");         // 退料偏差

        CostGapPage page = gapService.page(1, 20, null, null, null);

        assertEquals(3, page.getSummary().getGapLines());
        assertEquals(2, page.getSummary().getIssueGapLines());
        assertEquals(1, page.getSummary().getReturnGapLines());
        assertEquals(2, page.getSummary().getGapDocs());
        assertEquals(0, new BigDecimal("12").compareTo(page.getSummary().getGapQty()),
                "5 + 3（领料缺口按 issue_qty） + 4（退料偏差按 returned_qty）");
        // 筛选要同时作用于两条口径
        CostGapPage filtered = gapService.page(1, 20, "MR-M109-82", null, null);
        assertEquals(1, filtered.getTotal());
        assertEquals(0, filtered.getSummary().getIssueGapLines());
        assertEquals(1, filtered.getSummary().getReturnGapLines());
    }

    // ---------- 造数 ----------

    private long seedIssue(String docNo, String status, String woDocNo) {
        long id = ++idSeq;
        jdbc.update("INSERT INTO wo_material_issue (id, tenant_id, doc_no, work_order_id, work_order_doc_no, "
                        + "issue_time, status) VALUES (?, 0, ?, ?, ?, now(), ?)",
                id, docNo, id, woDocNo, status);
        return id;
    }

    private void seedLine(long issueId, int lineNo, String qty, String cost, String batchNo,
                          String returnedQty, String returnedCost) {
        long id = ++idSeq;
        jdbc.update("INSERT INTO wo_material_issue_line (id, tenant_id, issue_id, line_no, material_id, "
                        + "material_code, issue_qty, returned_qty, batch_no, issued_cost_amount, returned_cost_amount) "
                        + "VALUES (?, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, issueId, lineNo, MATERIAL_A, "M-A", new BigDecimal(qty),
                new BigDecimal(returnedQty), batchNo, new BigDecimal(cost), new BigDecimal(returnedCost));
    }

    private long seedReturn(String docNo, String issueDocNo, long issueId) {
        long id = ++idSeq;
        jdbc.update("INSERT INTO wo_material_return (id, tenant_id, doc_no, work_order_id, work_order_doc_no, "
                        + "issue_id, issue_doc_no, return_time, status) VALUES (?, 0, ?, ?, ?, ?, ?, now(), 'RETURNED')",
                id, docNo, issueId, "WO-" + docNo, issueId, issueDocNo);
        return id;
    }

    private void seedReturnLine(long returnId, int lineNo, long issueLineId, String qty) {
        jdbc.update("INSERT INTO wo_material_return_line (id, tenant_id, doc_no, return_id, line_no, issue_line_id, "
                        + "material_id, material_code, batch_no, qty, status) "
                        + "VALUES (?, 0, ?, ?, ?, ?, ?, 'M-A', ?, ?, 'RETURNED')",
                ++idSeq, "RT-LINE-" + lineNo, returnId, lineNo, issueLineId, MATERIAL_A,
                BATCH_A, new BigDecimal(qty));
    }

    private long issueLineId(String docNo, int lineNo) {
        Long id = jdbc.queryForObject("SELECT l.id FROM wo_material_issue_line l "
                + "JOIN wo_material_issue h ON h.id = l.issue_id WHERE h.doc_no = ? AND l.line_no = ?",
                Long.class, docNo, lineNo);
        return id == null ? -1L : id;
    }

    private BigDecimal lineCost(String docNo, int lineNo) {
        return jdbc.queryForObject("SELECT COALESCE(l.issued_cost_amount, 0) FROM wo_material_issue_line l "
                + "JOIN wo_material_issue h ON h.id = l.issue_id WHERE h.doc_no = ? AND l.line_no = ?",
                BigDecimal.class, docNo, lineNo);
    }

    private BigDecimal lineReturnedCost(String docNo, int lineNo) {
        return jdbc.queryForObject("SELECT COALESCE(l.returned_cost_amount, 0) FROM wo_material_issue_line l "
                + "JOIN wo_material_issue h ON h.id = l.issue_id WHERE h.doc_no = ? AND l.line_no = ?",
                BigDecimal.class, docNo, lineNo);
    }

    private static ErpCostDto cost(String bizNo, Long materialId, String batchNo,
                                   String qty, String unitCost, String amount) {
        ErpCostDto dto = new ErpCostDto();
        dto.setBizNo(bizNo);
        dto.setMaterialId(materialId);
        dto.setBatchNo(batchNo);
        dto.setDirection("OUT");
        dto.setQuantity(new BigDecimal(qty));
        dto.setUnitCost(new BigDecimal(unitCost));
        dto.setCostAmount(new BigDecimal(amount));
        return dto;
    }

    @TestConfiguration
    static class Stub {

        static volatile List<ErpCostDto> costs = List.of();

        @Bean
        @Primary
        ErpOpenApiClient stubErpClient(ErpIntegrationProperties properties, ObjectMapper objectMapper) {
            return new ErpOpenApiClient(properties, objectMapper) {
                @Override
                public List<ErpCostDto> fetchCosts(List<String> bizNos) {
                    return costs.stream().filter(c -> bizNos.contains(c.getBizNo())).toList();
                }
            };
        }
    }
}
