package com.yichen.mes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.CostGapRevalueRequest;
import com.yichen.mes.openapi.dto.CostGapRevalueResult;
import com.yichen.mes.openapi.dto.CostGapRevalueRow;
import com.yichen.mes.openapi.dto.ErpCostAdjustRequest;
import com.yichen.mes.openapi.dto.ErpCostAdjustResponse;
import com.yichen.mes.openapi.dto.ErpCostDto;
import com.yichen.mes.openapi.dto.ErpReceiptBreakdown;
import com.yichen.mes.openapi.service.FinishedCostGapRevalueService;
import com.yichen.mes.openapi.service.FinishedCostRevaluator;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M125 完工成本收口：把「ERP 完工入库没拆出材料/人工/费用」的工单批量补一次重估。
 *
 * <p>要锁住的事实：</p>
 * <ol>
 *   <li><b>补分项必须发请求</b>——ERP 只在「目标金额一致（SKIPPED）」分支里回填三列；
 *       只改本地 {@code finished_cost_amount} 的写法是假修复。</li>
 *   <li><b>金额一致时也必须发</b>（{@code revalued} 计入 REVALUE），否则「金额对了但分项空」
 *       那批永远修不掉（真机 64/71 笔就是这个形态）。</li>
 *   <li><b>成本算不齐就一个字都不发</b>（SKIP 并给出原因），半截金额比暂估更危险。</li>
 *   <li>{@code dryRun} 必须真的什么都不做：不发请求、不改库。</li>
 * </ol>
 */
class FinishedCostGapRevalueTest extends PostgresIntegrationTest {

    private static final Long MATERIAL = 885701L;
    private static final Long WO_DIFF = 8857021L;
    private static final Long WO_SAME = 8857022L;
    private static final Long WO_UNCOSTED = 8857023L;
    private static final Long WO_ZERO = 8857024L;
    private static final Long WO_OPEN = 8857025L;
    private static final Long WO_FAIL = 8857026L;
    private static final Long WO_NO_RECEIPT = 8857027L;
    private static final Long WO_NOT_LISTED = 8857028L;
    private static final Long WO_TOLERANCE = 8857029L;

    @Autowired private FinishedCostGapRevalueService gapService;
    @Autowired private FinishedCostRevaluator revaluator;
    @Autowired private ErpIntegrationProperties erpProperties;
    @Autowired private StubErpClient stub;
    @Autowired private JdbcTemplate jdbc;

    private boolean originalEnabled;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        originalEnabled = erpProperties.isEnabled();
        cleanup();
        stub.reset();
        erpProperties.setEnabled(true);
        seed();
    }

    @AfterEach
    void tearDown() {
        erpProperties.setEnabled(originalEnabled);
        cleanup();
        TenantContext.clear();
    }

    @Test
    @DisplayName("N1 dryRun：只出计划，不发请求也不改库")
    void dryRunDoesNothing() {
        CostGapRevalueRequest request = new CostGapRevalueRequest();
        request.setDocNos(List.of("WO-M125-DIFF"));
        request.setDryRun(true);

        CostGapRevalueResult result = gapService.run(request);

        assertTrue(result.isDryRun());
        assertEquals(1, result.getRevalued(), "计划里应算出「要重估」");
        assertEquals(0, stub.adjustCalls.size(), "dryRun 不许发请求");
        assertEquals(0, new BigDecimal("10").compareTo(finishedOf(WO_DIFF)), "dryRun 不许改 finished_cost_amount");
    }

    @Test
    @DisplayName("N2 金额不一致：重估并更新 finished_cost_amount")
    void amountDiffersTriggersRevalue() {
        CostGapRevalueResult result = gapService.run(request("WO-M125-DIFF"));

        assertEquals(1, result.getRevalued(), result.getRows().toString());
        assertEquals(1, stub.adjustCalls.size());
        CostGapRevalueRow row = result.getRows().get(0);
        assertEquals("REVALUE", row.getAction());
        assertEquals(0, new BigDecimal("30").compareTo(finishedOf(WO_DIFF)));
    }

    @Test
    @DisplayName("N3 金额一致但缺分项：仍然发请求（ERP 侧走 SKIPPED 回填三列）")
    void sameAmountButUnsplitStillPushed() {
        CostGapRevalueResult result = gapService.run(request("WO-M125-SAME"));

        assertEquals(1, result.getRevalued(), result.getRows().toString());
        assertEquals(1, stub.adjustCalls.size(), "金额一致也必须发，否则分项永远补不上");
        assertNotNull(stub.adjustCalls.get(0).getMaterialCostAmount(), "请求里必须带分项");
        assertEquals(0, new BigDecimal("30").compareTo(finishedOf(WO_SAME)));
        assertTrue(result.getUnsplitBefore() > 0);
        assertEquals(0, result.getUnsplitAfter(), "桩在收到请求后把分项标记为齐，模拟 ERP 回填");
    }

    @Test
    @DisplayName("N4 有领料行成本未回填：SKIP，一个字都不发")
    void uncostedLineSkips() {
        CostGapRevalueResult result = gapService.run(request("WO-M125-UNCOSTED"));

        assertEquals(1, result.getSkipped());
        assertEquals(0, stub.adjustCalls.size(), "半截金额不许发");
        assertTrue(result.getRows().get(0).getReason().contains("未归集"), result.getRows().get(0).getReason());
    }

    @Test
    @DisplayName("N5 材料净额为 0（全额退回）：SKIP")
    void zeroNetAmountSkips() {
        CostGapRevalueResult result = gapService.run(request("WO-M125-ZERO"));

        assertEquals(1, result.getSkipped());
        assertEquals(0, stub.adjustCalls.size());
    }

    @Test
    @DisplayName("N6 点名一张未完工工单：出现在结果里并给出 SKIP 原因")
    void openWorkOrderReportedAsSkip() {
        CostGapRevalueResult result = gapService.run(request("WO-M125-OPEN"));

        assertEquals(1, result.getScanned());
        assertEquals("SKIP", result.getRows().get(0).getAction());
        assertTrue(result.getRows().get(0).getReason().contains("未完工"));
    }

    @Test
    @DisplayName("N7 tryAutoRevalue：finished 非空但金额不一致，不再跳过（D1 判据对齐）")
    void autoRevalueNoLongerBlockedByNonNullFinished() {
        // 这张单的 finished_cost_amount 被写成了「当初的暂估价 10」，现在算出来是 30
        FinishedCostRevaluator.Result pushed = revaluator.tryAutoRevalue("WO-M125-DIFF");

        assertTrue(pushed.revalued(), pushed.message());
        assertEquals(1, stub.adjustCalls.size());
    }

    @Test
    @DisplayName("N8 单张失败不影响其余：failed 计数并保留原因")
    void oneFailureDoesNotStopOthers() {
        stub.failDocNo = "WO-M125-FAIL";

        CostGapRevalueResult result = gapService.run(request("WO-M125-FAIL", "WO-M125-DIFF"));

        assertEquals(2, result.getScanned());
        assertEquals(1, result.getFailed());
        assertEquals(1, result.getRevalued(), result.getRows().toString());
        assertEquals("FAIL", result.getRows().stream()
                .filter(r -> "WO-M125-FAIL".equals(r.getDocNo())).findFirst().orElseThrow().getAction());
    }

    @Test
    @DisplayName("N9 ERP 侧查不到完工入库流水（10004）：归 SKIP 并点明去看事件投递，不算失败")
    void noReceiptInErpIsSkipNotFailure() {
        stub.notFoundDocNo = "WO-M125-NORCPT";
        CostGapRevalueResult result = gapService.run(request("WO-M125-NORCPT"));

        assertEquals(0, result.getFailed(), "查不到流水不是我方调用失败");
        assertEquals(1, result.getSkipped());
        CostGapRevalueRow row = result.getRows().get(0);
        assertEquals("SKIP", row.getAction());
        assertTrue(row.getReason().contains("没有这张单的完工入库流水"), row.getReason());
    }

    @Test
    @DisplayName("N10 ERP 清单里没有这张工单（receiptCount=0）：预检直接 SKIP，不发请求")
    void workOrderMissingInErpListIsSkippedWithoutCall() {
        CostGapRevalueResult result = gapService.run(request("WO-M125-NOLIST"));

        assertEquals(1, result.getSkipped());
        assertEquals(0, stub.adjustCalls.size(), "已知 ERP 没流水就不该再发一次注定失败的请求");
        assertTrue(result.getRows().get(0).getReason().contains("没有这张单的完工入库流水"),
                result.getRows().get(0).getReason());
    }

    @Test
    @DisplayName("N11 差额在 1 分钱容差内：判「金额已一致」，不再无意义重估")
    void subCentDifferenceCountsAsSame() {
        CostGapRevalueResult result = gapService.run(request("WO-M125-TOL"));

        assertEquals("SKIP", result.getRows().get(0).getAction(), result.getRows().toString());
        assertEquals(0, stub.adjustCalls.size());
    }

    // ------------------------------------------------------------------ 造数

    private CostGapRevalueRequest request(String... docNos) {
        CostGapRevalueRequest request = new CostGapRevalueRequest();
        request.setDocNos(List.of(docNos));
        return request;
    }

    private void seed() {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, tracking, "
                        + "status, version, deleted) VALUES (?, 1, ?, 'M125-MAT', 'M125 物料', 'PCS', 'NONE', "
                        + "'ENABLED', 0, FALSE) ON CONFLICT (id) DO NOTHING",
                MATERIAL, 885711L);

        workOrder(WO_DIFF, "WO-M125-DIFF", "COMPLETED", "10");
        workOrder(WO_SAME, "WO-M125-SAME", "COMPLETED", "30");
        workOrder(WO_UNCOSTED, "WO-M125-UNCOSTED", "COMPLETED", null);
        workOrder(WO_ZERO, "WO-M125-ZERO", "COMPLETED", null);
        workOrder(WO_OPEN, "WO-M125-OPEN", "IN_PROGRESS", null);
        workOrder(WO_FAIL, "WO-M125-FAIL", "COMPLETED", null);
        workOrder(WO_NO_RECEIPT, "WO-M125-NORCPT", "COMPLETED", null);
        // ERP 清单里根本没有它：receiptCount=0 → 预检就该拦掉，不需要真发一次注定 10004 的请求
        workOrder(WO_NOT_LISTED, "WO-M125-NOLIST", "COMPLETED", null);
        // 差 0.005 在 ERP 的 1 分钱容差内 → 应判「金额已一致」
        workOrder(WO_TOLERANCE, "WO-M125-TOL", "COMPLETED", "30.005");

        issue(8857031L, "MI-M125-1", WO_DIFF, "30", "0");
        issue(8857032L, "MI-M125-2", WO_SAME, "30", "0");
        issue(8857033L, "MI-M125-3", WO_UNCOSTED, "0", "0");
        issue(8857034L, "MI-M125-4", WO_ZERO, "30", "30");
        issue(8857035L, "MI-M125-5", WO_FAIL, "30", "0");
        issue(8857036L, "MI-M125-6", WO_NO_RECEIPT, "30", "0");
        issue(8857037L, "MI-M125-7", WO_NOT_LISTED, "30", "0");
        issue(8857038L, "MI-M125-8", WO_TOLERANCE, "30", "0");

        // ERP 分项清单：DIFF/SAME/FAIL 各缺 1 行，SAME 的金额恰好一致（模拟真机形态）
        stub.breakdowns.put("WO-M125-DIFF", breakdown("WO-M125-DIFF", 1, "30"));
        stub.breakdowns.put("WO-M125-SAME", breakdown("WO-M125-SAME", 1, "30"));
        stub.breakdowns.put("WO-M125-FAIL", breakdown("WO-M125-FAIL", 1, "30"));
        stub.breakdowns.put("WO-M125-NORCPT", breakdown("WO-M125-NORCPT", 1, "30"));
    }

    private ErpReceiptBreakdown breakdown(String docNo, long unsplit, String amount) {
        ErpReceiptBreakdown view = new ErpReceiptBreakdown();
        view.setWorkOrderNo(docNo);
        view.setReceiptCount(unsplit);
        view.setUnsplitCount(unsplit);
        view.setUnsplitAmount(new BigDecimal(amount));
        view.setReceiptAmount(new BigDecimal(amount));
        return view;
    }

    private void workOrder(Long id, String docNo, String status, String finishedCost) {
        jdbc.update("INSERT INTO wo_order (id, tenant_id, doc_no, routing_id, product_material_id, plan_qty, "
                        + "status, finished_cost_amount, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, 10, ?, ?, 0, FALSE) ON CONFLICT (id) DO NOTHING",
                id, docNo, 8857000L, MATERIAL, status,
                finishedCost == null ? null : new BigDecimal(finishedCost));
    }

    private void issue(Long id, String docNo, Long workOrderId, String cost, String returnedCost) {
        jdbc.update("INSERT INTO wo_material_issue (id, tenant_id, doc_no, work_order_id, issue_time, status, "
                        + "issue_scene, deleted) VALUES (?, 1, ?, ?, now(), 'ISSUED', 'NORMAL', FALSE) "
                        + "ON CONFLICT (id) DO NOTHING",
                id, docNo, workOrderId);
        jdbc.update("INSERT INTO wo_material_issue_line (id, tenant_id, issue_id, line_no, material_id, material_code, "
                        + "issue_qty, issued_cost_amount, returned_qty, returned_cost_amount, status, deleted) "
                        + "VALUES (?, 1, ?, 1, ?, 'M125-MAT', 10, ?, 0, ?, 'ISSUED', FALSE) ON CONFLICT (id) DO NOTHING",
                id + 100, id, MATERIAL, new BigDecimal(cost), new BigDecimal(returnedCost));
    }

    private BigDecimal finishedOf(Long id) {
        return jdbc.queryForObject("SELECT finished_cost_amount FROM wo_order WHERE id = ?", BigDecimal.class, id);
    }

    private void cleanup() {
        jdbc.update("DELETE FROM wo_material_issue_line WHERE issue_id IN "
                + "(SELECT id FROM wo_material_issue WHERE doc_no LIKE 'MI-M125-%')");
        jdbc.update("DELETE FROM wo_material_issue WHERE doc_no LIKE 'MI-M125-%'");
        jdbc.update("DELETE FROM wo_order WHERE doc_no LIKE 'WO-M125-%'");
        jdbc.update("DELETE FROM md_material WHERE id = ?", MATERIAL);
    }

    // ------------------------------------------------------------------ 桩

    @TestConfiguration
    static class StubConfig {

        @Bean
        @Primary
        StubErpClient stubErpClient(ErpIntegrationProperties properties, ObjectMapper objectMapper) {
            return new StubErpClient(properties, objectMapper);
        }
    }

    static class StubErpClient extends ErpOpenApiClient {

        final List<ErpCostAdjustRequest> adjustCalls = new ArrayList<>();
        final Map<String, ErpReceiptBreakdown> breakdowns = new LinkedHashMap<>();
        String failDocNo;
        String notFoundDocNo;

        StubErpClient(ErpIntegrationProperties properties, ObjectMapper objectMapper) {
            super(properties, objectMapper);
        }

        void reset() {
            adjustCalls.clear();
            breakdowns.clear();
            failDocNo = null;
            notFoundDocNo = null;
        }

        @Override
        public List<ErpReceiptBreakdown> fetchReceiptBreakdowns(List<String> workOrderNos) {
            List<ErpReceiptBreakdown> out = new ArrayList<>();
            for (String no : workOrderNos) {
                ErpReceiptBreakdown view = breakdowns.get(no);
                if (view != null) {
                    out.add(view);
                }
            }
            return out;
        }

        @Override
        public ErpCostAdjustResponse adjustCost(ErpCostAdjustRequest request) {
            adjustCalls.add(request);
            if (request.getWorkOrderNo() != null && request.getWorkOrderNo().equals(failDocNo)) {
                throw new ErpCallException(30002, "ERP 成本重估失败：模拟故障", false);
            }
            if (request.getWorkOrderNo() != null && request.getWorkOrderNo().equals(notFoundDocNo)) {
                throw new ErpCallException(10004, "ERP 业务错误：工单 " + notFoundDocNo + " 没有对应的完工入库流水", false);
            }
            // 真机语义：收到带分项的重估请求后，ERP 会把入库流水的三列填上。
            // 桩在这里把该工单的「未拆行数」清 0，好让 unsplitAfter 有变化可断。
            ErpReceiptBreakdown view = breakdowns.get(request.getWorkOrderNo());
            if (view != null) {
                view.setUnsplitCount(0);
                view.setUnsplitAmount(BigDecimal.ZERO);
            }
            ErpCostAdjustResponse response = new ErpCostAdjustResponse();
            response.setDocNo("CA-M125");
            response.setWorkOrderNo(request.getWorkOrderNo());
            response.setStatus("ADJUSTED");
            response.setOldAmount(BigDecimal.ZERO);
            response.setNewAmount(request.getTargetAmount());
            response.setDiffAmount(request.getTargetAmount());
            return response;
        }

        @Override
        public List<ErpCostDto> fetchCosts(List<String> bizNos) {
            // 防止回填/重估顺带打到真实 HTTP：这条链路在测试里一律返回空
            return List.of();
        }
    }
}
