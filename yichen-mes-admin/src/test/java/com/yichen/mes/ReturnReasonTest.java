package com.yichen.mes;

import com.yichen.mes.support.PostgresIntegrationTest;
import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MaterialIssueCreateRequest;
import com.yichen.mes.execution.dto.MaterialIssueDetail;
import com.yichen.mes.execution.dto.MaterialIssueLineRequest;
import com.yichen.mes.execution.dto.MaterialReturnDetail;
import com.yichen.mes.execution.dto.MaterialReturnRequest;
import com.yichen.mes.execution.dto.MaterialVarianceView;
import com.yichen.mes.execution.entity.ReturnReasons;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.MaterialIssueService;
import com.yichen.mes.execution.service.MaterialReturnService;
import com.yichen.mes.execution.service.MaterialVarianceService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.execution.stock.MaterialStockPort;
import com.yichen.mes.framework.config.TenantContext;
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
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M19 退料原因分类：原因落行、缺省 OTHER、非法码被拒、差异视图按原因拆分。
 * 口径见 docs/material-return-reason-design.md。
 */
@Import(ReturnReasonTest.StockStub.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReturnReasonTest extends PostgresIntegrationTest {

    private static final Long PRODUCT = 8_960_001L;
    private static final Long COMP_A = 8_960_002L;
    private static final Long ROUTING = 8_960_010L;
    private static final Long OPERATION = 8_960_011L;
    private static final Long BATCH_A = 8_960_100L;

    /** 计划 10 × 单耗 2 = 总需求 20 */
    private static final BigDecimal PLAN = new BigDecimal("10");
    private static final BigDecimal DEMAND = new BigDecimal("20");

    @Autowired private BomService bomService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private MaterialIssueService issueService;
    @Autowired private MaterialReturnService returnService;
    @Autowired private MaterialVarianceService varianceService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        StockStub.values.clear();
        StockStub.values.put(COMP_A, new BigDecimal("1000"));
        jdbc.update("DELETE FROM wo_material_return_line");
        jdbc.update("DELETE FROM wo_material_return");
        jdbc.update("DELETE FROM wo_material_issue_line");
        jdbc.update("DELETE FROM wo_material_issue");
        jdbc.update("DELETE FROM wo_order");
        jdbc.update("DELETE FROM tr_batch WHERE material_id = ?", COMP_A);
        jdbc.update("DELETE FROM base_bom_line");
        jdbc.update("DELETE FROM base_bom");
        jdbc.update("DELETE FROM base_operation WHERE id = ?", OPERATION);
        jdbc.update("DELETE FROM base_routing WHERE id = ?", ROUTING);
        jdbc.update("DELETE FROM md_material WHERE erp_material_id IN (?,?)", PRODUCT, COMP_A);
        insertMaterial(PRODUCT, "P-700", "减速箱总成", "台");
        insertMaterial(COMP_A, "C-701", "齿轮", "件");
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT202612170001', 'RT-700', '总装', '1.0', ?, 'ACTIVE', 0, FALSE)",
                ROUTING, PRODUCT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "version, deleted) VALUES (?, 1, 'OP202612170001', ?, 10, 'OP10', '装配', 0, FALSE)",
                OPERATION, ROUTING);
        insertBatch(BATCH_A, "C-701-20261217-001", COMP_A, "C-701", new BigDecimal("200"));
    }

    @AfterEach
    void tearDown() {
        StockStub.values.clear();
        TenantContext.clear();
    }

    @Test
    @DisplayName("带原因退料：行落 MATERIAL_DEFECT，详情回中文「料废」")
    void reasonPersistedOnLine() {
        Long issueId = issuedOrder();
        Long lineId = issueService.detail(issueId).getLines().get(0).getId();

        MaterialReturnDetail detail = returnService.post(issueId,
                request(line(lineId, "2", ReturnReasons.MATERIAL_DEFECT)));

        assertEquals(ReturnReasons.MATERIAL_DEFECT, detail.getLines().get(0).getReturnReason());
        assertEquals("料废", detail.getLines().get(0).getReturnReasonLabel(), "中文名由 ReturnReasons 统一映射");
        String stored = jdbc.queryForObject(
                "SELECT return_reason FROM wo_material_return_line WHERE return_id = ?",
                String.class, detail.getHeader().getId());
        assertEquals(ReturnReasons.MATERIAL_DEFECT, stored);
    }

    @Test
    @DisplayName("不传原因：缺省 OTHER，中文「其他」")
    void reasonDefaultsToOther() {
        Long issueId = issuedOrder();
        Long lineId = issueService.detail(issueId).getLines().get(0).getId();

        MaterialReturnDetail detail = returnService.post(issueId,
                request(line(lineId, "2", null)));

        assertEquals(ReturnReasons.OTHER, detail.getLines().get(0).getReturnReason());
        assertEquals("其他", detail.getLines().get(0).getReturnReasonLabel());
    }

    @Test
    @DisplayName("非法原因被拒 10001，且不落退料单、可退量不变")
    void invalidReasonRejected() {
        Long issueId = issuedOrder();
        Long lineId = issueService.detail(issueId).getLines().get(0).getId();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> returnService.post(issueId, request(line(lineId, "2", "BAD_CODE"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("不在可选范围"), ex.getMessage());
        assertTrue(ex.getMessage().contains(ReturnReasons.MATERIAL_DEFECT), ex.getMessage());

        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM wo_material_return", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM wo_material_return_line", Integer.class));
        // DDL 里 returned_qty 默认 0，发料后是 0.0000 而不是 null；被拒的退料必须没动过这个数
        BigDecimal returnedQty = jdbc.queryForObject(
                "SELECT returned_qty FROM wo_material_issue_line WHERE id = ?", BigDecimal.class, lineId);
        if (returnedQty != null) {
            assertEquals(0, returnedQty.compareTo(BigDecimal.ZERO));
        }
    }

    @Test
    @DisplayName("差异视图按原因拆分：料废 2 + 超领退回 1，行级与整单级都分组，净耗 17")
    void varianceSplitsByReason() {
        WorkOrder order = createOrder();
        Long issueId = issueManual(order.getId(), DEMAND);
        Long lineId = issueService.detail(issueId).getLines().get(0).getId();

        // 同一领料行的可退量校验共用快照，同一请求里两行会互相看不见，所以分两次退
        returnService.post(issueId, request(line(lineId, "2", ReturnReasons.MATERIAL_DEFECT)));
        returnService.post(issueId, request(line(lineId, "1", ReturnReasons.OVER_ISSUE)));

        MaterialVarianceView view = varianceService.byWorkOrder(order.getId());
        MaterialVarianceView.Line row = view.getLines().get(0);
        assertEquals(0, row.getIssuedQty().compareTo(DEMAND));
        assertEquals(0, row.getReturnedQty().compareTo(new BigDecimal("3")));
        assertEquals(0, row.getNetQty().compareTo(new BigDecimal("17")));
        assertEquals(0, row.getVariance().compareTo(new BigDecimal("-3")));
        assertEquals("UNDER", row.getVerdict());

        assertEquals(2, row.getReturnedByReason().size());
        // 顺序固定：料废在超领退回之前（损失先于余量）
        assertEquals(ReturnReasons.MATERIAL_DEFECT, row.getReturnedByReason().get(0).getReason());
        assertEquals("料废", row.getReturnedByReason().get(0).getReasonLabel());
        assertEquals(0, row.getReturnedByReason().get(0).getQty().compareTo(new BigDecimal("2")));
        assertEquals(ReturnReasons.OVER_ISSUE, row.getReturnedByReason().get(1).getReason());
        assertEquals(0, row.getReturnedByReason().get(1).getQty().compareTo(new BigDecimal("1")));

        assertEquals(2, view.getReturnedByReason().size(), "整单级汇总与行级一致");
        assertEquals(0, view.getReturnedByReason().get(0).getQty().compareTo(new BigDecimal("2")));
        assertEquals(0, view.getReturnedByReason().get(1).getQty().compareTo(new BigDecimal("1")));
    }

    // ---------------------------------------------------------------- 辅助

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

    /** 建单 + 发料，返回领料单 id */
    private Long issuedOrder() {
        return issueManual(createOrder().getId(), DEMAND);
    }

    private Long issueManual(Long workOrderId, BigDecimal qty) {
        MaterialIssueCreateRequest request = new MaterialIssueCreateRequest();
        request.setWorkOrderId(workOrderId);
        MaterialIssueLineRequest line = new MaterialIssueLineRequest();
        line.setMaterialId(COMP_A);
        line.setMaterialCode("C-701");
        line.setIssueQty(qty);
        line.setBatchId(BATCH_A);
        request.setLines(List.of(line));
        MaterialIssueDetail created = issueService.create(request);
        issueService.issue(created.getHeader().getId());
        return created.getHeader().getId();
    }

    private MaterialReturnRequest request(MaterialReturnRequest.Line... lines) {
        MaterialReturnRequest request = new MaterialReturnRequest();
        request.setRemark("M19 退料原因测试");
        request.setLines(List.of(lines));
        return request;
    }

    private MaterialReturnRequest.Line line(Long issueLineId, String qty, String reason) {
        MaterialReturnRequest.Line line = new MaterialReturnRequest.Line();
        line.setIssueLineId(issueLineId);
        line.setQty(new BigDecimal(qty));
        line.setReason(reason);
        return line;
    }

    private void publishBom() {
        BomCreateRequest req = new BomCreateRequest();
        req.setCode("BOM-P700");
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
