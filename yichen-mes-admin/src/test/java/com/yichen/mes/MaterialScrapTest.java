package com.yichen.mes;

import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MaterialIssueCreateRequest;
import com.yichen.mes.execution.dto.MaterialIssueDetail;
import com.yichen.mes.execution.dto.MaterialIssueLineRequest;
import com.yichen.mes.execution.dto.MaterialReturnRequest;
import com.yichen.mes.execution.dto.MaterialScrapDetail;
import com.yichen.mes.execution.dto.MaterialScrapRequest;
import com.yichen.mes.execution.dto.MaterialVarianceView;
import com.yichen.mes.execution.entity.ScrapReasons;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.MaterialIssueService;
import com.yichen.mes.execution.service.MaterialReturnService;
import com.yichen.mes.execution.service.MaterialScrapService;
import com.yichen.mes.execution.service.MaterialVarianceService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.execution.stock.MaterialStockPort;
import com.yichen.mes.framework.config.TenantContext;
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

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M20 生产报废：只记账不动库存、原因分类、与退料共用可处理池、冲销、差异视图。
 * 口径见 docs/material-scrap-design.md。
 */
@Import(MaterialScrapTest.StockStub.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MaterialScrapTest extends PostgresIntegrationTest {

    private static final Long PRODUCT = 8_970_001L;
    private static final Long COMP_A = 8_970_002L;
    private static final Long ROUTING = 8_970_010L;
    private static final Long OPERATION = 8_970_011L;
    private static final Long BATCH_A = 8_970_100L;

    /** 计划 10 × 单耗 2 = 总需求 20 */
    private static final BigDecimal PLAN = new BigDecimal("10");
    private static final BigDecimal DEMAND = new BigDecimal("20");

    @Autowired private BomService bomService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private MaterialIssueService issueService;
    @Autowired private MaterialReturnService returnService;
    @Autowired private MaterialScrapService scrapService;
    @Autowired private MaterialVarianceService varianceService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        StockStub.values.clear();
        StockStub.values.put(COMP_A, new BigDecimal("1000"));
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
        insertMaterial(PRODUCT, "P-800", "减速箱总成", "台");
        insertMaterial(COMP_A, "C-801", "齿轮", "件");
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT202612170101', 'RT-800', '总装', '1.0', ?, 'ACTIVE', 0, FALSE)",
                ROUTING, PRODUCT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "version, deleted) VALUES (?, 1, 'OP202612170101', ?, 10, 'OP10', '装配', 0, FALSE)",
                OPERATION, ROUTING);
        insertBatch(BATCH_A, "C-801-20261217-001", COMP_A, "C-801", new BigDecimal("200"));
    }

    @AfterEach
    void tearDown() {
        StockStub.values.clear();
        TenantContext.clear();
    }

    @Test
    @DisplayName("报废不动库存：批次余量与状态不变，只写 SCRAP 谱系边与已报废数量")
    void scrapLeavesBatchAndStockUntouched() {
        Long issueId = issuedOrder(DEMAND);
        Long lineId = issueService.detail(issueId).getLines().get(0).getId();
        BigDecimal batchQtyBefore = batchRemaining();
        BigDecimal stockBefore = StockStub.values.get(COMP_A);

        MaterialScrapDetail detail = scrapService.post(issueId, request(scrapLine(lineId, "3", ScrapReasons.MATERIAL_DEFECT)));

        assertEquals("SCRAPPED", detail.getHeader().getStatus());
        assertTrue(detail.getHeader().getDocNo().startsWith("SC"), detail.getHeader().getDocNo());
        assertEquals(0, detail.getLines().get(0).getQty().compareTo(new BigDecimal("3")));
        assertEquals("来料不良", detail.getLines().get(0).getScrapReasonLabel());

        // 料在发料时已经扣过批次，报废再扣就是双扣
        assertEquals(0, batchRemaining().compareTo(batchQtyBefore), "报废不得改批次余量");
        assertEquals("AVAILABLE", jdbc.queryForObject(
                "SELECT status FROM tr_batch WHERE id = ?", String.class, BATCH_A), "报废不得改批次状态");
        assertEquals(0, StockStub.values.get(COMP_A).compareTo(stockBefore), "报废不推 ERP、不动库存端口");

        Integer edges = jdbc.queryForObject(
                "SELECT count(*) FROM tr_genealogy_edge WHERE input_batch_id = ? AND edge_type = 'SCRAP'",
                Integer.class, BATCH_A);
        assertEquals(1, edges, "报废只写一条 SCRAP 谱系边");
        assertEquals(0, jdbc.queryForObject(
                "SELECT qty FROM tr_genealogy_edge WHERE input_batch_id = ? AND edge_type = 'SCRAP'",
                BigDecimal.class, BATCH_A).compareTo(new BigDecimal("3")));

        assertEquals(0, scrappedQtyOf(lineId).compareTo(new BigDecimal("3")));
        assertEquals(0, issueService.detail(issueId).getLines().get(0).getScrappedQty()
                .compareTo(new BigDecimal("3")), "领料行详情要回已报废数量");
        // 净耗口径不变：报废不减净投料
        assertEquals(0, issueService.detail(issueId).getLines().get(0).getIssueQty().compareTo(DEMAND));
    }

    @Test
    @DisplayName("原因：不传按 OTHER，非法码 10001 且不落单、不动已报废数量")
    void reasonsDefaultAndReject() {
        Long issueId = issuedOrder(DEMAND);
        Long lineId = issueService.detail(issueId).getLines().get(0).getId();

        MaterialScrapDetail detail = scrapService.post(issueId, request(scrapLine(lineId, "1", null)));
        assertEquals(ScrapReasons.OTHER, detail.getLines().get(0).getScrapReason());
        assertEquals("其他", detail.getLines().get(0).getScrapReasonLabel());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> scrapService.post(issueId, request(scrapLine(lineId, "1", "BAD_CODE"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("不在可选范围"), ex.getMessage());
        assertTrue(ex.getMessage().contains(ScrapReasons.MATERIAL_DEFECT), ex.getMessage());

        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM wo_material_scrap", Integer.class),
                "非法原因不得落报废单");
        assertEquals(0, scrappedQtyOf(lineId).compareTo(BigDecimal.ONE), "被拒的报废不得动已报废数量");
    }

    @Test
    @DisplayName("超量报废 30040：可报废 20，报 21 被拒且不落单")
    void scrapExceedsAvailable() {
        Long issueId = issuedOrder(DEMAND);
        Long lineId = issueService.detail(issueId).getLines().get(0).getId();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> scrapService.post(issueId, request(scrapLine(lineId, "21", ScrapReasons.OTHER))));
        assertEquals(ErrorCode.MATERIAL_SCRAP_EXCEEDED.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("可报废 20"), ex.getMessage());

        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM wo_material_scrap", Integer.class));
        assertEquals(0, scrappedQtyOf(lineId).compareTo(BigDecimal.ZERO));
    }

    @Test
    @DisplayName("报废与退料共用可处理池：报废 2 后可退 18，退 19 报 30034 超退")
    void scrapSharesPoolWithReturn() {
        Long issueId = issuedOrder(DEMAND);
        Long lineId = issueService.detail(issueId).getLines().get(0).getId();

        scrapService.post(issueId, request(scrapLine(lineId, "2", ScrapReasons.PROCESS_DEFECT)));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> returnService.post(issueId, returnRequest(returnLine(lineId, "19", null))));
        assertEquals(ErrorCode.MATERIAL_RETURN_EXCEEDED.getCode(), ex.getCode());

        returnService.post(issueId, returnRequest(returnLine(lineId, "18", null)));
        assertEquals(0, scrappedQtyOf(lineId).compareTo(new BigDecimal("2")));
    }

    @Test
    @DisplayName("冲销：置 REVERSED、写 SCRAP_REVERSE 边、已报废数量减回，可再报废")
    void scrapReverseRestores() {
        Long issueId = issuedOrder(DEMAND);
        Long lineId = issueService.detail(issueId).getLines().get(0).getId();
        Long scrapId = scrapService.post(issueId, request(scrapLine(lineId, "4", ScrapReasons.TEST_CONSUME)))
                .getHeader().getId();

        MaterialScrapDetail reversed = scrapService.reverse(scrapId);

        assertEquals("REVERSED", reversed.getHeader().getStatus());
        assertEquals(0, scrappedQtyOf(lineId).compareTo(BigDecimal.ZERO), "冲销要把已报废数量减回");
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM tr_genealogy_edge WHERE input_batch_id = ? AND edge_type = 'SCRAP_REVERSE'",
                Integer.class, BATCH_A), "冲销写反向边，不删除原边");
        assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM tr_genealogy_edge WHERE input_batch_id = ? AND edge_type = 'SCRAP'",
                Integer.class, BATCH_A), "原 SCRAP 边保留，追溯不丢历史");

        // 冲销后额度回来：可以再报 4
        MaterialScrapDetail again = scrapService.post(issueId, request(scrapLine(lineId, "4", ScrapReasons.OTHER)));
        assertEquals(0, again.getLines().get(0).getQty().compareTo(new BigDecimal("4")));

        // 重复冲销被显式拒绝：States.assertTransition 对 from==to 幂等放行，二次冲销会二次减回额度
        BusinessException ex = assertThrows(BusinessException.class, () -> scrapService.reverse(scrapId));
        assertEquals(ErrorCode.ILLEGAL_TRANSITION.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("不能重复冲销"), ex.getMessage());
        assertEquals(0, scrappedQtyOf(lineId).compareTo(new BigDecimal("4")), "重复冲销不得动额度");
    }

    @Test
    @DisplayName("差异视图显示报废：行级与整单级按原因拆分，净耗仍为已发 − 已退")
    void varianceShowsScrappedByReason() {
        WorkOrder order = createOrder();
        Long issueId = issueManual(order.getId(), DEMAND);
        Long lineId = issueService.detail(issueId).getLines().get(0).getId();

        scrapService.post(issueId, request(scrapLine(lineId, "2", ScrapReasons.MATERIAL_DEFECT)));
        scrapService.post(issueId, request(scrapLine(lineId, "1", ScrapReasons.OTHER)));
        returnService.post(issueId, returnRequest(returnLine(lineId, "3", null)));

        MaterialVarianceView view = varianceService.byWorkOrder(order.getId());
        MaterialVarianceView.Line row = view.getLines().get(0);
        assertEquals(0, row.getIssuedQty().compareTo(DEMAND));
        assertEquals(0, row.getReturnedQty().compareTo(new BigDecimal("3")));
        assertEquals(0, row.getScrappedQty().compareTo(new BigDecimal("3")));
        // 净耗 = 已发 − 已退，报废不算「少耗」
        assertEquals(0, row.getNetQty().compareTo(new BigDecimal("17")));
        assertEquals(0, row.getVariance().compareTo(new BigDecimal("-3")));

        assertEquals(2, row.getScrappedByReason().size());
        assertEquals(ScrapReasons.MATERIAL_DEFECT, row.getScrappedByReason().get(0).getReason());
        assertEquals(0, row.getScrappedByReason().get(0).getQty().compareTo(new BigDecimal("2")));
        assertEquals(ScrapReasons.OTHER, row.getScrappedByReason().get(1).getReason());
        assertEquals(0, row.getScrappedByReason().get(1).getQty().compareTo(BigDecimal.ONE));

        assertEquals(2, view.getScrappedByReason().size(), "整单级汇总与行级一致");
        assertEquals(0, view.getScrappedByReason().get(0).getQty().compareTo(new BigDecimal("2")));
    }

    // ---------------------------------------------------------------- 辅助

    private BigDecimal batchRemaining() {
        return jdbc.queryForObject("SELECT remaining_qty FROM tr_batch WHERE id = ?", BigDecimal.class, BATCH_A);
    }

    private BigDecimal scrappedQtyOf(Long issueLineId) {
        BigDecimal qty = jdbc.queryForObject(
                "SELECT scrapped_qty FROM wo_material_issue_line WHERE id = ?", BigDecimal.class, issueLineId);
        return qty == null ? BigDecimal.ZERO : qty;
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
        line.setMaterialCode("C-801");
        line.setIssueQty(qty);
        line.setBatchId(BATCH_A);
        request.setLines(List.of(line));
        MaterialIssueDetail created = issueService.create(request);
        issueService.issue(created.getHeader().getId());
        return created.getHeader().getId();
    }

    private MaterialScrapRequest request(MaterialScrapRequest.Line... lines) {
        MaterialScrapRequest request = new MaterialScrapRequest();
        request.setRemark("M20 报废测试");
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

    private MaterialReturnRequest returnRequest(MaterialReturnRequest.Line... lines) {
        MaterialReturnRequest request = new MaterialReturnRequest();
        request.setRemark("M20 报废共用池测试");
        request.setLines(List.of(lines));
        return request;
    }

    private MaterialReturnRequest.Line returnLine(Long issueLineId, String qty, String reason) {
        MaterialReturnRequest.Line line = new MaterialReturnRequest.Line();
        line.setIssueLineId(issueLineId);
        line.setQty(new BigDecimal(qty));
        line.setReason(reason);
        return line;
    }

    private void publishBom() {
        BomCreateRequest req = new BomCreateRequest();
        req.setCode("BOM-P800");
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

    private void insertBatch(Long id, String batchNo, Long materialId, String materialCode, BigDecimal qty) {
        jdbc.update("INSERT INTO tr_batch (id, tenant_id, batch_no, material_id, material_code, batch_type, "
                        + "qty, remaining_qty, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, 'INCOMING', ?, ?, 'AVAILABLE', 0, FALSE)",
                id, batchNo, materialId, materialCode, qty, qty);
    }

    private void insertMaterial(Long erpMaterialId, String code, String name, String unit) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "version, deleted) VALUES (?, 1, ?, ?, ?, ?, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name, unit);
    }

    @TestConfiguration
    static class StockStub {

        static final Map<Long, BigDecimal> values = new HashMap<>();

        @Bean
        @Primary
        MaterialStockPort stubStockPort() {
            return values::get;
        }
    }
}
