package com.yichen.mes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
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
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M107 领料成本缺口台账与一键补齐。口径见 docs/material-cost-gap-design.md。
 *
 * <p>最容易错的四件事（对应用例）：
 * <ol>
 *   <li>缺口口径四条同时成立才算缺口（DRAFT / REVERSED / 0 数量 / 已有金额都不算）；</li>
 *   <li>事件状态要能分辨「没推成功」和「推成功但没回写」，同单多事件取最差；</li>
 *   <li>汇总必须是全量筛选结果，不是当前页；</li>
 *   <li>补齐是整单覆盖写，第二次是 skipped 不是 priced（服务里已有「金额相等则跳过」）。</li>
 * </ol>
 *
 * <p><b>造数注意</b>：缺口行＝「有实发量 + {@code issued_cost_amount = 0}」，所以凡是「应当出现在台账里」的行，
 * {@code seedLine} 的 cost 参数必须是 {@code "0"}（第一版把 cost 当 qty 传，10 例挂了 7 例）。
 */
@Import(MaterialCostGapTest.Stub.class)
class MaterialCostGapTest extends PostgresIntegrationTest {

    private static final Long MATERIAL_A = 9_100_001L;
    private static final String BATCH_A = "B-M107-A";

    @Autowired
    private MaterialCostGapService gapService;

    private long idSeq = 9_200_000L;

    @BeforeEach
    void resetStub() {
        Stub.costs = List.of();
    }

    // ---------- 1. 缺口口径 ----------

    @Test
    @DisplayName("台账只列 ISSUED + 有量 + 金额 0 的行：草稿/红冲/零数量/已有金额都不算")
    void onlyIssuedLinesWithQtyAndZeroCost() {
        seedIssue("MR-M107-01", "ISSUED", "WO-M107-01");
        seedLine(1, "10", "0", BATCH_A);              // 唯一缺口：qty 10、cost 0
        seedIssue("MR-M107-02", "DRAFT", "WO-M107-02");
        seedLine(1, "1", "0", BATCH_A);               // 草稿不算
        seedIssue("MR-M107-03", "REVERSED", "WO-M107-03");
        seedLine(1, "1", "0", BATCH_A);               // 红冲不算
        seedIssue("MR-M107-04", "ISSUED", "WO-M107-04");
        seedLine(1, "0", "0", BATCH_A);               // 零数量不算
        seedLine(2, "1", "12.5", BATCH_A);            // 已有金额不算

        CostGapPage page = gapService.page(1, 20, null, null, null);

        assertEquals(1, page.getTotal(), "只有 MR-M107-01 第 1 行是缺口");
        assertEquals("MR-M107-01", page.getRecords().get(0).getIssueDocNo());
        assertEquals(1, page.getSummary().getGapLines());
        assertEquals(1, page.getSummary().getGapDocs());
        assertEquals(0, new BigDecimal("10").compareTo(page.getSummary().getGapQty()));
    }

    // ---------- 2. 事件状态 ----------

    @Test
    @DisplayName("事件状态四态：SENT / PENDING / DEAD / 无事件，同单多事件取最差")
    void eventStateAndWorstOfSameDoc() {
        seedIssue("MR-M107-11", "ISSUED", "WO-1");
        seedLine(1, "1", "0", BATCH_A);
        seedIssue("MR-M107-12", "ISSUED", "WO-2");
        seedLine(1, "1", "0", BATCH_A);
        seedIssue("MR-M107-13", "ISSUED", "WO-3");
        seedLine(1, "1", "0", BATCH_A);
        seedIssue("MR-M107-14", "ISSUED", "WO-4");
        seedLine(1, "1", "0", BATCH_A);
        // MR-M107-13：一条 SENT + 一条 DEAD → 取 DEAD
        seedEvent("MR-M107-11", "SENT");
        seedEvent("MR-M107-12", "NEW");
        seedEvent("MR-M107-13", "SENT");
        seedEvent("MR-M107-13", "DEAD");
        // MR-M107-14 没有事件

        CostGapPage page = gapService.page(1, 20, null, null, null);
        assertEquals(4, page.getTotal(), "四张单都有缺口行");
        assertEquals("SENT", stateOf(page, "MR-M107-11"));
        assertEquals("PENDING", stateOf(page, "MR-M107-12"));
        assertEquals("DEAD", stateOf(page, "MR-M107-13"));
        assertEquals("NONE", stateOf(page, "MR-M107-14"));
    }

    // ---------- 3. 筛选 ----------

    @Test
    @DisplayName("关键词筛选：单号 / 工单号 / 物料编码各命中，汇总跟着筛选走")
    void filtersApplyToBothRowsAndSummary() {
        seedIssue("MR-M107-21", "ISSUED", "WO-AAA");
        seedLine(1, "2", "0", BATCH_A);
        seedIssue("MR-M107-22", "ISSUED", "WO-BBB");
        seedLine(1, "3", "0", BATCH_A);
        jdbc.update("UPDATE wo_material_issue_line SET material_code = 'M-ALPHA' WHERE line_no = 1 AND issue_id = "
                + issueId("MR-M107-21"));
        jdbc.update("UPDATE wo_material_issue_line SET material_code = 'M-BETA' WHERE line_no = 1 AND issue_id = "
                + issueId("MR-M107-22"));

        assertEquals(1, gapService.page(1, 20, "MR-M107-21", null, null).getTotal());
        assertEquals(1, gapService.page(1, 20, null, "WO-BBB", null).getTotal());
        CostGapPage byCode = gapService.page(1, 20, null, null, "ALPHA");
        assertEquals(1, byCode.getTotal());
        assertEquals(0, new BigDecimal("2").compareTo(byCode.getSummary().getGapQty()), "汇总必须跟着筛选");
        assertEquals(0, gapService.page(1, 20, "NOPE", null, null).getTotal());
    }

    // ---------- 4. 汇总口径 ----------

    @Test
    @DisplayName("汇总取全量筛选结果，与 pageSize 无关")
    void summaryIsNotPaged() {
        seedIssue("MR-M107-31", "ISSUED", "WO-1");
        seedLine(1, "1", "0", BATCH_A);
        seedLine(2, "2", "0", BATCH_A);
        seedLine(3, "3", "0", BATCH_A);

        CostGapPage one = gapService.page(1, 1, null, null, null);
        assertEquals(1, one.getRecords().size());
        assertEquals(3, one.getTotal());
        assertEquals(3, one.getSummary().getGapLines());
        assertEquals(1, one.getSummary().getGapDocs());
        assertEquals(0, new BigDecimal("6").compareTo(one.getSummary().getGapQty()));
    }

    // ---------- 5~6. 一键补齐 ----------

    @Test
    @DisplayName("传 docNos 补齐：金额落库、缺口收敛、返回 pricedLines")
    void backfillWithExplicitDocNos() {
        seedIssue("MR-M107-41", "ISSUED", "WO-1");
        seedLine(1, "10", "0", BATCH_A);
        Stub.costs = List.of(cost("MR-M107-41", MATERIAL_A, BATCH_A, "10", "2.5", "25"));

        CostGapBackfillResult r = gapService.backfill(List.of("MR-M107-41"));

        assertEquals(1, r.getRequestedDocs());
        assertFalse(r.isTruncated());
        assertEquals(1, r.getPricedLines());
        assertEquals(0, r.getGapLinesAfter(), "补齐后不应再有缺口");
        assertTrue(r.getMissingDocs().isEmpty());
        assertEquals(0, new BigDecimal("25").compareTo(lineCost("MR-M107-41")), "金额必须落库");
    }

    @Test
    @DisplayName("不传 docNos：自动取台账单号")
    void backfillUsesLedgerDocNos() {
        seedIssue("MR-M107-51", "ISSUED", "WO-1");
        seedLine(1, "4", "0", BATCH_A);
        seedIssue("MR-M107-52", "ISSUED", "WO-2");
        seedLine(1, "6", "0", BATCH_A);
        Stub.costs = List.of(
                cost("MR-M107-51", MATERIAL_A, BATCH_A, "4", "1", "4"),
                cost("MR-M107-52", MATERIAL_A, BATCH_A, "6", "1", "6"));

        CostGapBackfillResult r = gapService.backfill(List.of());

        assertEquals(2, r.getRequestedDocs());
        assertEquals(2, r.getPricedLines());
        assertEquals(0, r.getGapLinesAfter());
    }

    // ---------- 7. 截断 ----------

    @Test
    @DisplayName("缺口单号超过 50：截断到 50 并置 truncated，不静默丢弃")
    void truncatesToFiftyDocs() {
        for (int i = 0; i < 51; i++) {
            String docNo = String.format("MR-M107-6%03d", i);
            seedIssue(docNo, "ISSUED", "WO-" + i);
            seedLine(1, "1", "0", BATCH_A);
        }
        Stub.costs = List.of();

        CostGapBackfillResult r = gapService.backfill(null);

        assertTrue(r.isTruncated(), "51 张单必须报截断");
        assertEquals(50, r.getRequestedDocs());
        assertEquals(51, r.getGapLinesAfter(), "ERP 没有成本，缺口不变");
        assertEquals(50, r.getMissingDocs().size(), "查不到的 50 张进 missing");
    }

    // ---------- 8. ERP 查不到 ----------

    @Test
    @DisplayName("ERP 查不到流水：进 missingDocs，行金额保持 0，不写 0 覆盖")
    void missingCostsDoNotOverwrite() {
        seedIssue("MR-M107-71", "ISSUED", "WO-1");
        seedLine(1, "8", "0", BATCH_A);
        Stub.costs = List.of();

        CostGapBackfillResult r = gapService.backfill(List.of("MR-M107-71"));

        assertEquals(List.of("MR-M107-71"), r.getMissingDocs());
        assertEquals(0, r.getPricedLines());
        assertEquals(0, BigDecimal.ZERO.compareTo(lineCost("MR-M107-71")));
        assertEquals(1, r.getGapLinesAfter());
    }

    // ---------- 9. 上限校验 ----------

    @Test
    @DisplayName("显式传 51 个单号 → 10001")
    void rejectsMoreThanFiftyExplicitDocNos() {
        List<String> docNos = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            docNos.add("MR-X-" + i);
        }
        BusinessException ex = assertThrows(BusinessException.class, () -> gapService.backfill(docNos));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    // ---------- 10. 幂等 ----------

    @Test
    @DisplayName("补齐两次：金额不变，第二次 priced=0 / skipped>0（服务对相等金额跳过）")
    void secondBackfillIsSkipped() {
        seedIssue("MR-M107-81", "ISSUED", "WO-1");
        seedLine(1, "10", "0", BATCH_A);
        Stub.costs = List.of(cost("MR-M107-81", MATERIAL_A, BATCH_A, "10", "3", "30"));

        CostGapBackfillResult first = gapService.backfill(List.of("MR-M107-81"));
        assertEquals(1, first.getPricedLines());
        CostGapBackfillResult second = gapService.backfill(List.of("MR-M107-81"));

        assertEquals(0, second.getPricedLines(), "第二次不该再写一遍");
        assertTrue(second.getSkippedLines() > 0, "已有相等金额必须记 skipped");
        assertEquals(0, new BigDecimal("30").compareTo(lineCost("MR-M107-81")));
        assertEquals(0, second.getGapLinesAfter());
    }

    // ---------- 11~13. 批次兜底（真机 MES_OUT 流水绝大多数落 DEFAULT） ----------

    @Test
    @DisplayName("批次对不上：MES 有批次、ERP 记 DEFAULT → 按物料级单价 × 本行数量兜底")
    void fallsBackToMaterialLevelUnitCost() {
        seedIssue("MR-M107-91", "ISSUED", "WO-1");
        seedLine(1, "4", "0", BATCH_A);
        // ERP 只有 DEFAULT 批次：数量 8、金额 80 → 单价 10 → 本行 4 × 10 = 40
        Stub.costs = List.of(cost("MR-M107-91", MATERIAL_A, "DEFAULT", "8", "10", "80"));

        CostGapBackfillResult r = gapService.backfill(List.of("MR-M107-91"));

        assertEquals(1, r.getPricedLines());
        assertEquals(1, r.getFallbackLines(), "兜底补的要单独计数，不能混进精确匹配");
        assertEquals(0, new BigDecimal("40").compareTo(lineCost("MR-M107-91")));
        assertEquals(0, r.getGapLinesAfter());
    }

    @Test
    @DisplayName("兜底按行数量分摊：同物料两个批次各补各的，不是整单金额只给第一行")
    void fallbackScalesPerLine() {
        seedIssue("MR-M107-92", "ISSUED", "WO-1");
        seedLine(1, "2", "0", "B-M107-X");
        seedLine(2, "6", "0", "B-M107-Y");
        Stub.costs = List.of(cost("MR-M107-92", MATERIAL_A, "DEFAULT", "8", "10", "80"));

        CostGapBackfillResult r = gapService.backfill(List.of("MR-M107-92"));

        assertEquals(2, r.getPricedLines());
        assertEquals(2, r.getFallbackLines());
        assertEquals(0, new BigDecimal("20").compareTo(lineCostAt("MR-M107-92", 1)), "2 × 10");
        assertEquals(0, new BigDecimal("60").compareTo(lineCostAt("MR-M107-92", 2)), "6 × 10");
    }

    @Test
    @DisplayName("精确批次优先：ERP 同时有 DEFAULT 与真实批次时，用真实批次金额")
    void exactBatchWinsOverDefault() {
        seedIssue("MR-M107-93", "ISSUED", "WO-1");
        seedLine(1, "4", "0", BATCH_A);
        Stub.costs = List.of(
                cost("MR-M107-93", MATERIAL_A, "DEFAULT", "8", "10", "80"),
                cost("MR-M107-93", MATERIAL_A, BATCH_A, "4", "12.5", "50"));

        CostGapBackfillResult r = gapService.backfill(List.of("MR-M107-93"));

        assertEquals(1, r.getPricedLines());
        assertEquals(0, r.getFallbackLines(), "精确命中就不算兜底");
        assertEquals(0, new BigDecimal("50").compareTo(lineCost("MR-M107-93")));
    }

    // ---------- 造数 ----------

    private void seedIssue(String docNo, String status, String woDocNo) {
        long id = ++idSeq;
        jdbc.update("INSERT INTO wo_material_issue (id, tenant_id, doc_no, work_order_id, work_order_doc_no, "
                        + "issue_time, status) VALUES (?, 0, ?, ?, ?, now(), ?)",
                id, docNo, id, woDocNo, status);
    }

    /**
     * 往「最近插入的那张领料单」挂一行；qty / cost 用字符串传，避免 BigDecimal 字面量噪声。
     *
     * <p>缺口行＝「有实发量 + 已发成本为 0」，所以期望出现在台账里的行，cost 必须传 {@code "0"}。
     */
    private void seedLine(int lineNo, String qty, String cost, String batchNo) {
        long issueId = jdbc.queryForObject(
                "SELECT id FROM wo_material_issue ORDER BY id DESC LIMIT 1", Long.class);
        jdbc.update("INSERT INTO wo_material_issue_line (id, tenant_id, issue_id, line_no, material_id, "
                        + "material_code, issue_qty, batch_no, issued_cost_amount, returned_qty) "
                        + "VALUES (?, 0, ?, ?, ?, ?, ?, ?, ?, 0)",
                ++idSeq, issueId, lineNo, MATERIAL_A, "M-A", new BigDecimal(qty),
                batchNo, new BigDecimal(cost));
    }

    private void seedEvent(String docNo, String sendStatus) {
        jdbc.update("INSERT INTO sys_outbox (id, tenant_id, doc_no, topic, payload, send_status, status) "
                        + "VALUES (?, 0, ?, 'MATERIAL_ISSUED', '{}', ?, 'NEW')",
                ++idSeq, docNo, sendStatus);
    }

    private long issueId(String docNo) {
        Long id = jdbc.queryForObject("SELECT id FROM wo_material_issue WHERE doc_no = ?", Long.class, docNo);
        assertNotNull(id);
        return id;
    }

    private BigDecimal lineCost(String docNo) {
        return jdbc.queryForObject("SELECT COALESCE(l.issued_cost_amount, 0) FROM wo_material_issue_line l "
                + "JOIN wo_material_issue h ON h.id = l.issue_id WHERE h.doc_no = ? ORDER BY l.line_no LIMIT 1",
                BigDecimal.class, docNo);
    }

    private BigDecimal lineCostAt(String docNo, int lineNo) {
        return jdbc.queryForObject("SELECT COALESCE(l.issued_cost_amount, 0) FROM wo_material_issue_line l "
                        + "JOIN wo_material_issue h ON h.id = l.issue_id WHERE h.doc_no = ? AND l.line_no = ?",
                BigDecimal.class, docNo, lineNo);
    }

    private static String stateOf(CostGapPage page, String docNo) {
        for (CostGapRow row : page.getRecords()) {
            if (docNo.equals(row.getIssueDocNo())) {
                return row.getEventState();
            }
        }
        return null;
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
