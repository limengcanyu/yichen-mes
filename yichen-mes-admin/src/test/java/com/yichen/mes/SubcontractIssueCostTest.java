package com.yichen.mes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.CostGapPage;
import com.yichen.mes.openapi.dto.CostGapRow;
import com.yichen.mes.openapi.dto.ErpCostDto;
import com.yichen.mes.openapi.dto.ErpSubcontractIssueRequest;
import com.yichen.mes.openapi.dto.ErpSubcontractIssueResponse;
import com.yichen.mes.openapi.dto.ErpSubcontractIssueView;
import com.yichen.mes.openapi.outbox.MaterialIssueHandler;
import com.yichen.mes.openapi.service.MaterialCostBackfillService;
import com.yichen.mes.openapi.service.MaterialCostGapService;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M124 委外发料成本按行回写 + 历史回填 + 缺口原因分型。
 *
 * <p>要锁的事实：委外发料走的是<b>整单</b>提交（不像普通领料逐行调出库），所以成本只能靠回执的
 * {@code lines[]} 按下标对齐落账；行数不齐时整批放弃、留痕交给回填——<b>写错行比不写更糟</b>
 * （金额会挂到别的物料上）。回填只认 {@code externalNo} 精确匹配，老单没有这个键就计入 missing，
 * 不按物料 + 数量 + 日期猜。</p>
 */
class SubcontractIssueCostTest extends PostgresIntegrationTest {

    private static final Long WO = 885601L;
    private static final Long MAT_A = 885602L;
    private static final Long MAT_B = 885603L;
    private static final Long ERP_MAT_A = 885612L;
    private static final Long ERP_MAT_B = 885613L;
    private static final Long ISSUE = 885604L;
    /** 领料行：A 两行（同物料分批）+ B 一行，正好覆盖「下标对齐」与「反查兜底」 */
    private static final Long LINE_1 = 885605L;
    private static final Long LINE_2 = 885606L;
    private static final Long LINE_3 = 885607L;
    private static final String ISSUE_DOC_NO = "MR-M124-001";
    private static final String SUBCONTRACT_NO = "SC202612-901";

    @Autowired private MaterialIssueHandler handler;
    @Autowired private MaterialCostBackfillService backfillService;
    @Autowired private MaterialCostGapService gapService;
    @Autowired private ErpIntegrationProperties erpProperties;
    @Autowired private StubErpClient stub;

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

    // ------------------------------------------------------------------ 回执按行落账

    @Test
    @DisplayName("N1 单行发料：回执行成本落到领料行")
    void singleLineCostApplied() {
        stub.issueLines = List.of(erpLine(1, MAT_A, "4", "10"));
        String result = handler.handle(event(payload("4")));

        assertTrue(result.contains("cost="), result);
        assertEquals(1, stub.lastIssueRequest.getLines().size());
        assertEquals(ISSUE_DOC_NO, stub.lastIssueRequest.getExternalNo(), "M124：对方单号必须随单提交");
        assertEquals(0, new BigDecimal("40").compareTo(costOf(LINE_1)), "4 × 10 = 40");
    }

    @Test
    @DisplayName("N2 多行：按下标对齐，不串行")
    void multiLineAlignedByIndex() {
        stub.issueLines = List.of(
                erpLine(1, MAT_A, "4", "10"),
                erpLine(2, MAT_A, "2", "10"),
                erpLine(3, MAT_B, "2", "25"));

        // 真机 MR202612290004 的形态：三行 line_no 全是 1（ERP 侧反而按 1/2/3 编）。
        // 若两边按 lineNo 硬配，后两行会全部对到第一行上。
        jdbc.update("UPDATE wo_material_issue_line SET line_no = 1 WHERE issue_id = ?", ISSUE);

        handler.handle(event(payloadWithSameLineNo("4", "2", "2")));

        assertEquals(0, new BigDecimal("40").compareTo(costOf(LINE_1)), "第一行 4 × 10");
        assertEquals(0, new BigDecimal("20").compareTo(costOf(LINE_2)), "第二行 2 × 10");
        assertEquals(0, new BigDecimal("50").compareTo(costOf(LINE_3)), "第三行 2 × 25（不许串到 A 上的单价）");
    }

    @Test
    @DisplayName("N3 回执行数不一致：整批不回写，逐行留痕")
    void lineCountMismatchSkipsAll() {
        stub.issueLines = List.of(erpLine(1, MAT_A, "4", "10"));

        handler.handle(event(payload("4", "2", "2")));

        assertEquals(0, BigDecimal.ZERO.compareTo(costOf(LINE_1)), "行数不齐时一行都不许写");
        assertEquals(0, BigDecimal.ZERO.compareTo(costOf(LINE_2)));
        assertTrue(remarkOf(LINE_1).contains("[M124]"), "要留痕，否则用户只看到「缺成本」不知道为什么");
        assertTrue(remarkOf(LINE_1).contains("留待回填"), remarkOf(LINE_1));
    }

    @Test
    @DisplayName("N4 回执没有行明细：整批不回写 + 留痕（不按合计硬摊）")
    void emptyLinesSkipsAll() {
        stub.issueLines = new ArrayList<>();

        handler.handle(event(payload("4")));

        assertEquals(0, BigDecimal.ZERO.compareTo(costOf(LINE_1)), "合计 40 不许硬摊到这一行");
        assertTrue(remarkOf(LINE_1).contains("未回行成本"), remarkOf(LINE_1));
    }

    @Test
    @DisplayName("N5 载荷缺 issueLineId：按「单号 + 行号」反查后照写")
    void resolveLineIdFallback() {
        stub.issueLines = List.of(erpLine(1, MAT_A, "4", "10"));

        handler.handle(event(payloadWithoutLineIds("4")));

        assertEquals(0, new BigDecimal("40").compareTo(costOf(LINE_1)), "缺 id 时按单号+行号反查");
    }

    @Test
    @DisplayName("N6 幂等重投：金额不翻倍（覆盖写）")
    void idempotentReplayDoesNotDouble() {
        stub.issueLines = List.of(erpLine(1, MAT_A, "4", "10"));
        stub.idempotent = true;

        handler.handle(event(payload("4")));
        handler.handle(event(payload("4")));

        assertEquals(0, new BigDecimal("40").compareTo(costOf(LINE_1)), "重投两次仍是 40，不是 80");
    }

    // ------------------------------------------------------------------ 历史回填

    @Test
    @DisplayName("N7 回填：externalNo 能对上 → 按行写值并计 priced")
    void backfillMatchesExternalNo() {
        stub.issueViews = List.of(issueView(ISSUE_DOC_NO, List.of(
                viewLine(1, MAT_A, "4", "10"),
                viewLine(2, MAT_A, "2", "10"),
                viewLine(3, MAT_B, "2", "25"))));

        MaterialCostBackfillService.Result result = backfillService.backfill(List.of(ISSUE_DOC_NO));

        assertEquals(3, result.getPriced());
        assertTrue(result.getMissing().isEmpty(), "能对上就不该进 missing");
        assertEquals(0, new BigDecimal("40").compareTo(costOf(LINE_1)));
        assertEquals(0, new BigDecimal("20").compareTo(costOf(LINE_2)));
        assertEquals(0, new BigDecimal("50").compareTo(costOf(LINE_3)));
    }

    @Test
    @DisplayName("N8 回填：老单既无 external_no、指纹也对不上 → 计 missing，数据不动")
    void backfillLegacyUnmatched() {
        // ERP 侧那张单 external_no 为空（M124 之前的老数据），数量还与 MES 不一致
        stub.issueViews = List.of(issueView(null, List.of(
                viewLine(1, MAT_A, "5", "10"),
                viewLine(2, MAT_A, "2", "10"),
                viewLine(3, MAT_B, "2", "25"))));

        MaterialCostBackfillService.Result result = backfillService.backfill(List.of(ISSUE_DOC_NO));

        assertEquals(0, result.getPriced());
        assertEquals(List.of(ISSUE_DOC_NO), result.getMissing(), "对不上就如实报 missing，不许猜");
        assertEquals(0, BigDecimal.ZERO.compareTo(costOf(LINE_1)), "没匹配上就一个字节都不许改");
    }

    @Test
    @DisplayName("N11 回填：老单无 external_no 但行指纹唯一 → 按指纹回填（真机 15 张老单全靠这条）")
    void backfillByFingerprint() {
        // 真机 SCL202612-010 的形态：委外单名下 3 张单行发料单（4 / 7 / 6 件），
        // MES 只留 1 行 4 件 → 只有「4 件」那张唯一同指纹
        jdbc.update("DELETE FROM wo_material_issue_line WHERE id IN (?, ?)", LINE_2, LINE_3);
        stub.issueViews = List.of(
                issueView(null, List.of(viewLine(1, MAT_A, "4", "10"))),
                issueView(null, List.of(viewLine(1, MAT_A, "7", "10"))),
                issueView(null, List.of(viewLine(1, MAT_A, "6", "10"))));

        MaterialCostBackfillService.Result result = backfillService.backfill(List.of(ISSUE_DOC_NO));

        assertEquals(1, result.getPriced(), "4 件那张唯一同指纹");
        assertEquals(0, new BigDecimal("40").compareTo(costOf(LINE_1)));
    }

    @Test
    @DisplayName("N12 回填：同委外单下两张同指纹发料单 → 无法唯一对应，整单不动")
    void backfillFingerprintAmbiguous() {
        stub.issueViews = List.of(
                issueView(null, List.of(viewLine(1, MAT_A, "4", "10"))),
                issueView(null, List.of(viewLine(1, MAT_A, "4", "10"))));
        // 三行 MES 单：两张 ERP 都是 1 行，行数不等本来就不匹配；改成同指纹需要 MES 也只有 1 行
        jdbc.update("DELETE FROM wo_material_issue_line WHERE id IN (?, ?)", LINE_2, LINE_3);
        stub.issueViews = List.of(
                issueView(null, List.of(viewLine(1, MAT_A, "4", "10"))),
                issueView(null, List.of(viewLine(1, MAT_A, "4", "10"))));

        MaterialCostBackfillService.Result result = backfillService.backfill(List.of(ISSUE_DOC_NO));

        assertEquals(0, result.getPriced());
        assertEquals(List.of(ISSUE_DOC_NO), result.getMissing());
        assertEquals(0, BigDecimal.ZERO.compareTo(costOf(LINE_1)), "两张候选时猜哪张都会挂错金额");
    }

    @Test
    @DisplayName("N13 回填：已带 external_no 的 ERP 单属于别的 MES 单，不参与指纹匹配")
    void backfillIgnoresForeignExternalNo() {
        stub.issueViews = List.of(issueView("MR-OTHER-999", List.of(viewLine(1, MAT_A, "4", "10"))));
        jdbc.update("DELETE FROM wo_material_issue_line WHERE id IN (?, ?)", LINE_2, LINE_3);

        MaterialCostBackfillService.Result result = backfillService.backfill(List.of(ISSUE_DOC_NO));

        assertEquals(0, result.getPriced(), "这张 ERP 单已明确属于另一张 MES 单");
        assertEquals(0, BigDecimal.ZERO.compareTo(costOf(LINE_1)));
    }

    @Test
    @DisplayName("N9 回填：已是非 0 的行跳过（不覆盖人工修正）")
    void backfillSkipsAlreadyCosted() {
        jdbc.update("UPDATE wo_material_issue_line SET issued_cost_amount = 999 WHERE id = ?", LINE_1);
        stub.issueViews = List.of(issueView(ISSUE_DOC_NO, List.of(
                viewLine(1, MAT_A, "4", "10"),
                viewLine(2, MAT_A, "2", "10"),
                viewLine(3, MAT_B, "2", "25"))));

        MaterialCostBackfillService.Result result = backfillService.backfill(List.of(ISSUE_DOC_NO));

        assertEquals(2, result.getPriced(), "只补两行空着的");
        assertEquals(0, new BigDecimal("999").compareTo(costOf(LINE_1)), "已有值不被回填冲掉（人工修正优先）");
        assertEquals(0, new BigDecimal("20").compareTo(costOf(LINE_2)));
        assertEquals(0, new BigDecimal("50").compareTo(costOf(LINE_3)));
    }

    // ------------------------------------------------------------------ 缺口原因

    @Test
    @DisplayName("N10 台账 gapReason：事件失败 / 成本未回写 / 历史无行成本 三态分明")
    void gapReasonThreeStates() {
        // 三行领料 → 三条缺口；事件状态分别造 SENT / DEAD / SENT
        jdbc.update("INSERT INTO sys_outbox (id, tenant_id, topic, doc_no, send_status, retry_count, version, deleted) "
                        + "VALUES (?, 1, 'MATERIAL_ISSUED', ?, 'SENT', 0, 0, FALSE) ON CONFLICT (id) DO NOTHING",
                885620L, ISSUE_DOC_NO);

        CostGapPage page = gapService.page(1, 20, ISSUE_DOC_NO, null, null);
        assertEquals(3, page.getTotal(), "三行都没成本");

        for (CostGapRow row : page.getRecords()) {
            assertEquals("COST_MISSING", row.getGapReason(), "事件已 SENT 且金额为 0 → 可回填");
            assertEquals(SUBCONTRACT_NO, row.getSubcontractNo(), "委外行要带委外单号，回填才知道去查哪张单");
            assertEquals("ISSUE", row.getGapType());
        }

        // 事件改成 DEAD：原因必须变成「事件没成功」，处置是重推而不是回填
        jdbc.update("UPDATE sys_outbox SET send_status = 'DEAD' WHERE doc_no = ?", ISSUE_DOC_NO);
        CostGapPage dead = gapService.page(1, 20, ISSUE_DOC_NO, null, null);
        for (CostGapRow row : dead.getRecords()) {
            assertEquals("EVENT_FAILED", row.getGapReason());
        }
    }

    // ------------------------------------------------------------------ 夹具

    private void seed() {
        jdbc.update("INSERT INTO wo_order (id, tenant_id, doc_no, routing_id, product_material_id, plan_qty, "
                        + "status, version, deleted) VALUES (?, 1, 'WO-M124-1', ?, ?, 10, 'IN_PROGRESS', 0, FALSE) "
                        + "ON CONFLICT (id) DO NOTHING",
                WO, 885600L, MAT_A);
        for (Long[] pair : List.of(new Long[]{MAT_A, ERP_MAT_A}, new Long[]{MAT_B, ERP_MAT_B})) {
            jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, tracking, "
                            + "status, version, deleted) VALUES (?, 1, ?, ?, 'M124 组件', 'PCS', 'NONE', "
                            + "'ENABLED', 0, FALSE) ON CONFLICT (id) DO NOTHING",
                    pair[0], pair[1], "M124-CMP-" + pair[0]);
        }
        jdbc.update("INSERT INTO wo_material_issue (id, tenant_id, doc_no, work_order_id, work_order_doc_no, "
                        + "issue_time, status, issue_scene, subcontract_no, deleted) "
                        + "VALUES (?, 1, ?, ?, 'WO-M124-1', CURRENT_TIMESTAMP, 'ISSUED', 'SUBCONTRACT', ?, FALSE)",
                ISSUE, ISSUE_DOC_NO, WO, SUBCONTRACT_NO);
        line(LINE_1, 1, MAT_A, "4");
        line(LINE_2, 2, MAT_A, "2");
        line(LINE_3, 3, MAT_B, "2");
    }

    private void line(Long id, int lineNo, Long materialId, String qty) {
        jdbc.update("INSERT INTO wo_material_issue_line (id, tenant_id, doc_no, issue_id, line_no, material_id, "
                        + "material_code, issue_qty, returned_qty, scrapped_qty, issued_cost_amount, "
                        + "returned_cost_amount, status, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, ?, ?, ?, 0, 0, 0, 0, 'ISSUED', FALSE)",
                id, ISSUE_DOC_NO, ISSUE, lineNo, materialId, "M124-CMP-" + materialId, new BigDecimal(qty));
    }

    private void cleanup() {
        jdbc.update("DELETE FROM sys_outbox WHERE doc_no = ?", ISSUE_DOC_NO);
        jdbc.update("DELETE FROM wo_material_issue_line WHERE issue_id = ?", ISSUE);
        jdbc.update("DELETE FROM wo_material_issue WHERE id = ?", ISSUE);
        jdbc.update("DELETE FROM wo_order WHERE id = ?", WO);
    }

    private OutboxEvent event(String payload) {
        OutboxEvent event = new OutboxEvent();
        event.setTopic("MATERIAL_ISSUED");
        event.setDocNo(ISSUE_DOC_NO);
        event.setPayload(payload);
        return event;
    }

    /** 默认三行都带 issueLineId（新载荷）；数量与领料行一致 */
    private String payload(String... qtys) {
        return payloadJson(true, qtys);
    }

    /** 行号全 1（真机脏数据形态）：只能靠下标对齐 */
    private String payloadWithSameLineNo(String... qtys) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("issueDocNo", ISSUE_DOC_NO);
        map.put("scene", "SUBCONTRACT");
        map.put("subcontractNo", SUBCONTRACT_NO);
        map.put("workOrderDocNo", "WO-M124-1");
        Long[] ids = {LINE_1, LINE_2, LINE_3};
        Long[] materials = {MAT_A, MAT_A, MAT_B};
        List<Map<String, Object>> lines = new ArrayList<>();
        for (int i = 0; i < qtys.length; i++) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("lineNo", 1);
            line.put("materialId", materials[i]);
            line.put("issueLineId", ids[i]);
            line.put("quantity", qtys[i]);
            lines.add(line);
        }
        map.put("lines", lines);
        try {
            return new ObjectMapper().writeValueAsString(map);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String payloadWithoutLineIds(String... qtys) {
        return payloadJson(false, qtys);
    }

    private String payloadJson(boolean withLineId, String... qtys) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("issueDocNo", ISSUE_DOC_NO);
        map.put("scene", "SUBCONTRACT");
        map.put("subcontractNo", SUBCONTRACT_NO);
        map.put("workOrderDocNo", "WO-M124-1");
        Long[] ids = {LINE_1, LINE_2, LINE_3};
        Long[] materials = {MAT_A, MAT_A, MAT_B};
        List<Map<String, Object>> lines = new ArrayList<>();
        for (int i = 0; i < qtys.length; i++) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("lineNo", i + 1);
            line.put("materialId", materials[i]);
            line.put("materialCode", "M124-CMP-" + materials[i]);
            line.put("quantity", qtys[i]);
            if (withLineId) {
                line.put("issueLineId", ids[i]);
            }
            lines.add(line);
        }
        map.put("lines", lines);
        try {
            return new ObjectMapper().writeValueAsString(map);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private ErpSubcontractIssueResponse.IssueLine erpLine(int lineNo, Long materialId, String qty, String unitCost) {
        ErpSubcontractIssueResponse.IssueLine line = new ErpSubcontractIssueResponse.IssueLine();
        line.setLineNo(lineNo);
        line.setMaterialId(materialId);
        line.setQuantity(new BigDecimal(qty));
        line.setUnitCost(new BigDecimal(unitCost));
        line.setCostAmount(new BigDecimal(qty).multiply(new BigDecimal(unitCost)));
        return line;
    }

    private ErpSubcontractIssueView.Line viewLine(int lineNo, Long materialId, String qty, String unitCost) {
        ErpSubcontractIssueView.Line line = new ErpSubcontractIssueView.Line();
        line.setLineNo(lineNo);
        line.setMaterialId(materialId);
        line.setQuantity(new BigDecimal(qty));
        line.setUnitCost(new BigDecimal(unitCost));
        line.setCostAmount(new BigDecimal(qty).multiply(new BigDecimal(unitCost)));
        return line;
    }

    private ErpSubcontractIssueView issueView(String externalNo, List<ErpSubcontractIssueView.Line> lines) {
        ErpSubcontractIssueView view = new ErpSubcontractIssueView();
        view.setDocNo("SCL202612-901");
        view.setExternalNo(externalNo);
        view.setLines(new ArrayList<>(lines));
        return view;
    }

    private BigDecimal costOf(Long lineId) {
        BigDecimal amount = jdbc.queryForObject(
                "SELECT COALESCE(issued_cost_amount, 0) FROM wo_material_issue_line WHERE id = ?",
                BigDecimal.class, lineId);
        return amount == null ? BigDecimal.ZERO : amount;
    }

    private String remarkOf(Long lineId) {
        return jdbc.queryForObject("SELECT COALESCE(remark, '') FROM wo_material_issue_line WHERE id = ?",
                String.class, lineId);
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

        ErpSubcontractIssueRequest lastIssueRequest;
        List<ErpSubcontractIssueResponse.IssueLine> issueLines = new ArrayList<>();
        List<ErpSubcontractIssueView> issueViews = new ArrayList<>();
        boolean idempotent;

        StubErpClient(ErpIntegrationProperties properties, ObjectMapper objectMapper) {
            super(properties, objectMapper);
        }

        void reset() {
            lastIssueRequest = null;
            issueLines = new ArrayList<>();
            issueViews = new ArrayList<>();
            idempotent = false;
        }

        @Override
        public ErpSubcontractIssueResponse subcontractIssue(String bizNo, ErpSubcontractIssueRequest request) {
            this.lastIssueRequest = request;
            ErpSubcontractIssueResponse response = new ErpSubcontractIssueResponse();
            response.setBizNo(bizNo);
            response.setExternalNo(request.getExternalNo());
            response.setIssueNo("SCL202612-901");
            response.setPostedLines(request.getLines().size());
            response.setLines(new ArrayList<>(issueLines));
            BigDecimal total = BigDecimal.ZERO;
            for (ErpSubcontractIssueResponse.IssueLine line : issueLines) {
                if (line.getCostAmount() != null) {
                    total = total.add(line.getCostAmount());
                }
            }
            response.setTotalCostAmount(total);
            response.setIdempotent(idempotent);
            return response;
        }

        @Override
        public List<ErpCostDto> fetchCosts(List<String> bizNos) {
            // 委外单不走 ERP 的领料成本查询（那条路按 bizNos 查普通领料），这里必须拦掉，
            // 否则回填会先去打真实 HTTP，测试就变成「凭据没配」的失败，而不是这条链路的问题
            return new ArrayList<>();
        }

        @Override
        public List<ErpSubcontractIssueView> fetchSubcontractIssues(String bizNo) {
            return new ArrayList<>(issueViews);
        }
    }
}
