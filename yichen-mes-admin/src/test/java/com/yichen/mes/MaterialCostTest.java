package com.yichen.mes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.execution.dto.MaterialIssueCreateRequest;
import com.yichen.mes.execution.dto.MaterialIssueDetail;
import com.yichen.mes.execution.dto.MaterialIssueLineRequest;
import com.yichen.mes.execution.dto.MaterialReturnDetail;
import com.yichen.mes.execution.dto.MaterialReturnRequest;
import com.yichen.mes.execution.dto.MaterialScrapRequest;
import com.yichen.mes.execution.dto.MaterialVarianceView;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.entity.ScrapReasons;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.MaterialIssueService;
import com.yichen.mes.execution.service.MaterialReturnService;
import com.yichen.mes.execution.service.MaterialScrapService;
import com.yichen.mes.execution.service.MaterialVarianceService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.execution.stock.MaterialStockPort;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.dto.StockWriteRequest;
import com.yichen.mes.openapi.dto.StockWriteResponse;
import com.yichen.mes.openapi.outbox.MaterialIssueHandler;
import com.yichen.mes.openapi.outbox.MaterialReturnHandler;
import com.yichen.mes.support.PostgresIntegrationTest;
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
import org.springframework.test.context.TestPropertySource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M21-B 领料成本落库：ERP 回传金额落到领料行 + 差异视图金额。
 * 口径见 docs/material-cost-design.md。
 *
 * 三个最容易错的地方（对应用例）：
 *   1. 已发成本必须**覆盖写**（重投回放同值，累加会翻倍）；
 *   2. 已退成本必须**累加**（同一原领料行可分次退），但幂等命中不能累加；
 *   3. 有领料没成本要判「未回填」，不能当零成本。
 */
@Import(MaterialCostTest.HandlerStub.class)
@TestPropertySource(properties = "yichen.mes.erp.default-issue-warehouse-id=1")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MaterialCostTest extends PostgresIntegrationTest {

    private static final Long PRODUCT = 8_990_001L;
    private static final Long COMP_A = 8_990_002L;
    private static final Long ROUTING = 8_990_010L;
    private static final Long OPERATION = 8_990_011L;
    private static final Long BATCH_A = 8_990_100L;

    private static final BigDecimal PLAN = new BigDecimal("10");
    private static final BigDecimal DEMAND = new BigDecimal("20");

    @Autowired private BomService bomService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private MaterialIssueService issueService;
    @Autowired private MaterialReturnService returnService;
    @Autowired private MaterialScrapService scrapService;
    @Autowired private MaterialVarianceService varianceService;
    @Autowired private MaterialIssueHandler issueHandler;
    @Autowired private MaterialReturnHandler returnHandler;
    @Autowired private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        HandlerStub.reset();
        HandlerStub.values.clear();
        HandlerStub.values.put(COMP_A, new BigDecimal("1000"));
        jdbc.update("DELETE FROM wo_material_scrap_line");
        jdbc.update("DELETE FROM wo_material_scrap");
        jdbc.update("DELETE FROM wo_material_return_line");
        jdbc.update("DELETE FROM wo_material_return");
        jdbc.update("DELETE FROM wo_material_issue_line");
        jdbc.update("DELETE FROM wo_material_issue");
        jdbc.update("DELETE FROM wo_order");
        jdbc.update("DELETE FROM tr_genealogy_edge WHERE work_order_id IS NOT NULL");
        jdbc.update("DELETE FROM tr_batch WHERE material_id = ?", COMP_A);
        jdbc.update("DELETE FROM base_bom_line");
        jdbc.update("DELETE FROM base_bom");
        jdbc.update("DELETE FROM base_operation WHERE id = ?", OPERATION);
        jdbc.update("DELETE FROM base_routing WHERE id = ?", ROUTING);
        jdbc.update("DELETE FROM md_material WHERE erp_material_id IN (?,?)", PRODUCT, COMP_A);
        insertMaterial(PRODUCT, "P-900", "减速箱总成", "台");
        insertMaterial(COMP_A, "C-901", "齿轮", "件");
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT202612170201', 'RT-900', '总装', '1.0', ?, 'ACTIVE', 0, FALSE)",
                ROUTING, PRODUCT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "version, deleted) VALUES (?, 1, 'OP202612170201', ?, 10, 'OP10', '装配', 0, FALSE)",
                OPERATION, ROUTING);
        insertBatch();
    }

    @AfterEach
    void tearDown() {
        HandlerStub.values.clear();
        TenantContext.clear();
    }

    @Test
    @DisplayName("出库成功回写已发成本：金额与 ERP 响应一致，落在领料行")
    void issuedCostLandsOnLine() {
        Long issueId = issuedOrder(DEMAND);
        MaterialIssueDetail detail = issueService.detail(issueId);
        String docNo = detail.getHeader().getDocNo();
        Long lineId = detail.getLines().get(0).getId();

        stubOutbound("100", "5", false);
        issueHandler.handle(event(issueDocNoPayload(docNo, 1, lineId)));

        assertEquals(0, issuedCostOf(lineId).compareTo(new BigDecimal("100")),
                "已发成本必须等于 ERP 出库 costAmount");
    }

    @Test
    @DisplayName("重投不翻倍：幂等命中回放同金额，覆盖写后仍是 100")
    void issuedReplayDoesNotDouble() {
        Long issueId = issuedOrder(DEMAND);
        MaterialIssueDetail detail = issueService.detail(issueId);
        Long lineId = detail.getLines().get(0).getId();
        String payload = issueDocNoPayload(detail.getHeader().getDocNo(), 1, lineId);

        stubOutbound("100", "5", false);
        issueHandler.handle(event(payload));
        // 第二次：ERP 命中幂等，回放首次金额
        stubOutbound("100", "5", true);
        issueHandler.handle(event(payload));

        assertEquals(0, issuedCostOf(lineId).compareTo(new BigDecimal("100")), "重投两次金额仍应是 100");
    }

    @Test
    @DisplayName("退料累加：两次退料成本相加，幂等命中的那次不再加")
    void returnCostAccumulates() {
        Long issueId = issuedOrder(DEMAND);
        MaterialIssueDetail issue = issueService.detail(issueId);
        Long lineId = issue.getLines().get(0).getId();

        stubOutbound("100", "5", false);
        issueHandler.handle(event(issueDocNoPayload(issue.getHeader().getDocNo(), 1, lineId)));

        // 第一次退 3 件 → 15
        MaterialReturnDetail first = returnService.post(issueId, returnRequest(returnLine(lineId, "3")));
        stubInbound("15", "5", false);
        returnHandler.handle(event(returnPayload(first, lineId)));
        // 第二次退 2 件 → 10，累加到 25
        MaterialReturnDetail second = returnService.post(issueId, returnRequest(returnLine(lineId, "2")));
        stubInbound("10", "5", false);
        returnHandler.handle(event(returnPayload(second, lineId)));

        assertEquals(0, returnedCostOf(lineId).compareTo(new BigDecimal("25")), "退料成本必须累加 15 + 10");

        // 重投第二次退料：ERP 幂等命中，不得再加 10
        stubInbound("10", "5", true);
        returnHandler.handle(event(returnPayload(second, lineId)));
        assertEquals(0, returnedCostOf(lineId).compareTo(new BigDecimal("25")), "幂等命中不得重复累加");
    }

    @Test
    @DisplayName("差异视图带金额：净耗成本、单位成本、差异金额与报废损失（估算）")
    void varianceCarriesCost() {
        WorkOrder order = createOrder();
        Long issueId = issueManual(order.getId(), DEMAND);
        Long lineId = issueService.detail(issueId).getLines().get(0).getId();

        stubOutbound("100", "5", false);
        issueHandler.handle(event(issueDocNoPayload(issueService.detail(issueId).getHeader().getDocNo(), 1, lineId)));

        MaterialReturnDetail ret = returnService.post(issueId, returnRequest(returnLine(lineId, "2")));
        stubInbound("10", "5", false);
        returnHandler.handle(event(returnPayload(ret, lineId)));
        scrapService.post(issueId, request(scrapLine(lineId, "2", ScrapReasons.MATERIAL_DEFECT)));

        MaterialVarianceView view = varianceService.byWorkOrder(order.getId());
        MaterialVarianceView.Line row = view.getLines().get(0);
        assertTrue(view.isCosted(), "已回填成本时 costed 必须为 true");
        assertEquals(0, row.getIssuedCostAmount().compareTo(new BigDecimal("100")));
        assertEquals(0, row.getReturnedCostAmount().compareTo(new BigDecimal("10")));
        assertEquals(0, row.getNetCostAmount().compareTo(new BigDecimal("90")), "净耗成本 = 已发 − 已退");
        assertEquals(0, row.getUnitCost().compareTo(new BigDecimal("5")), "单位成本 = 100 / 20");
        // 净耗 18，需求 20 → 差异 -2 → 金额 -10
        assertEquals(0, row.getVariance().compareTo(new BigDecimal("-2")));
        assertEquals(0, row.getVarianceCostAmount().compareTo(new BigDecimal("-10")));
        // 报废 2 × 5 = 10（估算，报废不推 ERP）
        assertEquals(0, row.getScrappedCostAmount().compareTo(new BigDecimal("10")));

        assertEquals(0, view.getTotalIssuedCost().compareTo(new BigDecimal("100")));
        assertEquals(0, view.getTotalReturnedCost().compareTo(new BigDecimal("10")));
        assertEquals(0, view.getTotalNetCost().compareTo(new BigDecimal("90")));
        assertEquals(0, view.getTotalVarianceCost().compareTo(new BigDecimal("-10")));
        assertEquals(0, view.getTotalScrappedCost().compareTo(new BigDecimal("10")));
    }

    @Test
    @DisplayName("未回填不算零成本：有领料没金额时 costed=false，单位成本为 null")
    void costedFalseWhenNotBackfilled() {
        WorkOrder order = createOrder();
        issueManual(order.getId(), DEMAND);

        MaterialVarianceView view = varianceService.byWorkOrder(order.getId());
        assertFalse(view.isCosted(), "历史单未回填成本时必须标记出来");
        MaterialVarianceView.Line row = view.getLines().get(0);
        assertNull(row.getUnitCost(), "没有成本不能给 0 单价");
        assertNull(row.getVarianceCostAmount());
        assertEquals(0, row.getIssuedQty().compareTo(DEMAND), "数量口径不受成本影响");
    }

    // ---------------------------------------------------------------- 辅助

    private BigDecimal issuedCostOf(Long lineId) {
        BigDecimal v = jdbc.queryForObject(
                "SELECT issued_cost_amount FROM wo_material_issue_line WHERE id = ?", BigDecimal.class, lineId);
        return v == null ? BigDecimal.ZERO : v;
    }

    private BigDecimal returnedCostOf(Long lineId) {
        BigDecimal v = jdbc.queryForObject(
                "SELECT returned_cost_amount FROM wo_material_issue_line WHERE id = ?", BigDecimal.class, lineId);
        return v == null ? BigDecimal.ZERO : v;
    }

    private void stubOutbound(String costAmount, String unitCost, boolean idempotent) {
        HandlerStub.outbound = response("MO-TEST", costAmount, unitCost, idempotent);
    }

    private void stubInbound(String costAmount, String unitCost, boolean idempotent) {
        HandlerStub.inbound = response("MI-TEST", costAmount, unitCost, idempotent);
    }

    private static StockWriteResponse response(String bizNo, String costAmount, String unitCost, boolean idempotent) {
        StockWriteResponse response = new StockWriteResponse();
        response.setBizNo(bizNo);
        response.setCostAmount(new BigDecimal(costAmount));
        response.setUnitCost(new BigDecimal(unitCost));
        response.setIdempotent(idempotent);
        return response;
    }

    private OutboxEvent event(String payload) {
        OutboxEvent event = new OutboxEvent();
        event.setTopic("MATERIAL_ISSUED");
        event.setPayload(payload);
        return event;
    }

    private String issueDocNoPayload(String docNo, int lineNo, Long issueLineId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("issueDocNo", docNo);
        payload.put("workOrderDocNo", "WO-TEST");
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("lineNo", lineNo);
        line.put("materialId", COMP_A);
        line.put("quantity", DEMAND);
        line.put("batchNo", "C-901-BATCH");
        line.put("issueLineId", issueLineId);
        payload.put("lines", List.of(line));
        return toJson(payload);
    }

    private String returnPayload(MaterialReturnDetail detail, Long issueLineId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("issueDocNo", detail.getHeader().getDocNo());
        payload.put("sourceIssueDocNo", detail.getHeader().getIssueDocNo());
        payload.put("workOrderDocNo", detail.getHeader().getWorkOrderDocNo());
        List<Map<String, Object>> lines = new ArrayList<>();
        for (var line : detail.getLines()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("lineNo", line.getLineNo());
            item.put("materialId", line.getMaterialId());
            item.put("quantity", line.getQty());
            item.put("batchNo", line.getBatchNo());
            item.put("issueLineId", issueLineId);
            lines.add(item);
        }
        payload.put("lines", lines);
        return toJson(payload);
    }

    private String toJson(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private WorkOrder createOrder() {
        publishBom();
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(PRODUCT);
        order.setRoutingId(ROUTING);
        order.setPlanQty(PLAN);
        WorkOrder created = workOrderService.create(order);
        workOrderService.schedule(created.getId());
        workOrderService.release(created.getId());
        return created;
    }

    private Long issuedOrder(BigDecimal qty) {
        return issueManual(createOrder().getId(), qty);
    }

    private Long issueManual(Long workOrderId, BigDecimal qty) {
        MaterialIssueCreateRequest request = new MaterialIssueCreateRequest();
        request.setWorkOrderId(workOrderId);
        MaterialIssueLineRequest line = new MaterialIssueLineRequest();
        line.setMaterialId(COMP_A);
        line.setMaterialCode("C-901");
        line.setIssueQty(qty);
        line.setBatchId(BATCH_A);
        request.setLines(List.of(line));
        MaterialIssueDetail created = issueService.create(request);
        issueService.issue(created.getHeader().getId());
        return created.getHeader().getId();
    }

    private MaterialReturnRequest returnRequest(MaterialReturnRequest.Line... lines) {
        MaterialReturnRequest request = new MaterialReturnRequest();
        request.setRemark("M21-B 成本测试");
        request.setLines(List.of(lines));
        return request;
    }

    private MaterialReturnRequest.Line returnLine(Long issueLineId, String qty) {
        MaterialReturnRequest.Line line = new MaterialReturnRequest.Line();
        line.setIssueLineId(issueLineId);
        line.setQty(new BigDecimal(qty));
        return line;
    }

    private MaterialScrapRequest request(MaterialScrapRequest.Line... lines) {
        MaterialScrapRequest request = new MaterialScrapRequest();
        request.setRemark("M21-B 成本测试");
        request.setLines(List.of(lines));
        return request;
    }

    private MaterialScrapRequest.Line scrapLine(Long issueLineId, String qty, String reason) {
        MaterialScrapRequest.Line line = new MaterialScrapRequest.Line();
        line.setIssueLineId(issueLineId);
        line.setQty(new BigDecimal(qty));
        line.setReason(reason);
        return line;
    }

    private void publishBom() {
        BomCreateRequest req = new BomCreateRequest();
        req.setCode("BOM-P900");
        req.setBomVersion("1.0");
        req.setProductMaterialId(PRODUCT);
        req.setBaseQty(BigDecimal.ONE);
        BomLineRequest a = new BomLineRequest();
        a.setComponentMaterialId(COMP_A);
        a.setQtyPer(new BigDecimal("2"));
        a.setLossRate(BigDecimal.ZERO);
        a.setIsKey(true);
        a.setBackflush(false);
        req.setItems(List.of(a));
        Long id = bomService.create(req).getHeader().getId();
        bomService.publish(id);
    }

    private void insertBatch() {
        jdbc.update("INSERT INTO tr_batch (id, tenant_id, batch_no, material_id, material_code, batch_type, "
                        + "qty, remaining_qty, status, version, deleted) "
                        + "VALUES (?, 1, 'C-901-BATCH', ?, 'C-901', 'INCOMING', ?, ?, 'AVAILABLE', 0, FALSE)",
                BATCH_A, COMP_A, new BigDecimal("1000"), new BigDecimal("1000"));
    }

    private void insertMaterial(Long erpMaterialId, String code, String name, String unit) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "version, deleted) VALUES (?, 1, ?, ?, ?, ?, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name, unit);
    }

    /**
     * 用真实客户端的子类替身，而不是 Mockito：本机是 Java 25，
     * Byte Buddy 1.14（Boot 3.2.5 自带）只支持到 22，mock 直接抛
     * 「Java 25 (69) is not supported」。
     */
    @TestConfiguration
    static class HandlerStub {

        static final Map<Long, BigDecimal> values = new HashMap<>();

        static volatile StockWriteResponse outbound;
        static volatile StockWriteResponse inbound;

        static void reset() {
            outbound = null;
            inbound = null;
        }

        @Bean
        @Primary
        ErpOpenApiClient stubErpClient(com.yichen.mes.openapi.config.ErpIntegrationProperties properties,
                                      ObjectMapper objectMapper) {
            return new ErpOpenApiClient(properties, objectMapper) {
                @Override
                public StockWriteResponse outbound(StockWriteRequest request) {
                    if (outbound == null) {
                        throw new IllegalStateException("测试未设置出库响应");
                    }
                    return outbound;
                }

                @Override
                public StockWriteResponse inbound(StockWriteRequest request) {
                    if (inbound == null) {
                        throw new IllegalStateException("测试未设置入库响应");
                    }
                    return inbound;
                }
            };
        }

        @Bean
        @Primary
        MaterialStockPort stubStockPort() {
            return values::get;
        }
    }
}
