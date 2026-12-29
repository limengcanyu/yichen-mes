package com.yichen.mes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.entity.SubcontractDispatch;
import com.yichen.mes.execution.mapper.SubcontractDispatchMapper;
import com.yichen.mes.execution.mapper.SubcontractReceiptMapper;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpSubcontractReceiptRequest;
import com.yichen.mes.openapi.dto.ErpSubcontractReceiptResponse;
import com.yichen.mes.openapi.dto.ErpSubcontractStatusDto;
import com.yichen.mes.openapi.dto.StockWriteRequest;
import com.yichen.mes.openapi.dto.StockWriteResponse;
import com.yichen.mes.openapi.dto.SubcontractReceiptCreateRequest;
import com.yichen.mes.openapi.dto.SubcontractReceiptView;
import com.yichen.mes.openapi.outbox.WorkOrderCompletedHandler;
import com.yichen.mes.openapi.service.SubcontractReceiptService;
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
 * M120 委外收货：MES 侧台账 + 完工入库扣减。
 *
 * <p>这里<b>不</b>覆盖「ERP 真的收货成功」——那要靠真机 18080 验收（ERP 已有 10 例自动测试）。
 * 本类锁的是 MES 侧三条：① 只允许末工序委外收货；② 幂等键 = {@code SUBCON_RCPT:{dispatchId}:{seqNo}}，
 * 撞唯一索引回既有行而不是报错也不新增；③ 完工入库数量 = {@code producedQty − 委外已收}，相等时跳过入库。</p>
 */
class SubcontractReceiptTest extends PostgresIntegrationTest {

    private static final Long ROUTING = 884401L;
    private static final Long OP_10 = 884402L;
    private static final Long OP_20 = 884403L;
    private static final Long WO = 884404L;
    private static final Long MATERIAL = 884405L;
    private static final Long TASK_LAST = 884406L;
    private static final Long TASK_MIDDLE = 884407L;

    @Autowired private SubcontractReceiptService receiptService;
    @Autowired private SubcontractDispatchMapper dispatchMapper;
    @Autowired private SubcontractReceiptMapper receiptMapper;
    @Autowired private WorkOrderCompletedHandler completedHandler;
    @Autowired private ErpIntegrationProperties erpProperties;
    @Autowired private StubErpClient stubErpClient;

    private boolean originalEnabled;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        originalEnabled = erpProperties.isEnabled();
        cleanup();
        stubErpClient.reset();
        erpProperties.setEnabled(true);
        erpProperties.setDefaultWarehouseId(1L);
    }

    @AfterEach
    void tearDown() {
        // 配置 bean 单例：开关必须还原，否则同 JVM 后续类会莫名开始调 ERP
        erpProperties.setEnabled(originalEnabled);
        cleanup();
        TenantContext.clear();
    }

    // ------------------------------------------------------------------ 收货

    @Test
    @DisplayName("M1 末工序委外收货成功：台账 1 行、SCR 单号、金额取 ERP 回执、下发状态不变")
    void receiptWritesLedger() {
        seedWorkOrder();
        seedTask(TASK_LAST, 10);
        Long dispatchId = seedDispatch(TASK_LAST, 10, SubcontractDispatch.STATUS_SENT, "SC202612-901");
        stubErpClient.receiptNo = "SCR202612-001";
        stubErpClient.pending = new BigDecimal("10");

        SubcontractReceiptView view = receiptService.receipt(request(dispatchId, new BigDecimal("4")));

        assertEquals("SCR202612-001", view.getErpReceiptNo());
        assertTrue(view.getDocNo().startsWith("SRD"), view.getDocNo());
        assertEquals(1, view.getSeqNo());
        assertEquals(0, new BigDecimal("4").compareTo(view.getQuantity()));
        assertEquals(0, new BigDecimal("40").compareTo(view.getComponentCostAmount()), "回执金额原样落库，不重算");
        assertEquals(0, new BigDecimal("50").compareTo(view.getProcessingAmount()));
        assertEquals(0, new BigDecimal("90").compareTo(view.getTotalAmount()));
        assertEquals("POSTED", view.getStatus());
        assertEquals(1, countReceipt());
        assertEquals(SubcontractDispatch.STATUS_SENT,
                dispatchMapper.selectById(dispatchId).getStatus(), "收货不改下发台账状态");
    }

    @Test
    @DisplayName("M2 非末工序委外收货：10001 中间工序请在 ERP 处理，不调 ERP")
    void middleOperationRejected() {
        seedWorkOrder();
        seedTask(TASK_MIDDLE, 10);
        seedTask(TASK_LAST, 20);
        Long dispatchId = seedDispatch(TASK_MIDDLE, 10, SubcontractDispatch.STATUS_SENT, "SC202612-902");

        BusinessException e = assertThrows(BusinessException.class,
                () -> receiptService.receipt(request(dispatchId, BigDecimal.ONE)));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("中间工序"), e.getMessage());
        assertNull(stubErpClient.lastReceiptRequest, "中间工序不该调 ERP");
        assertEquals(0, countReceipt());
    }

    @Test
    @DisplayName("M3 超收：10001 超出待收量，台账 0 行、不调 ERP")
    void overReceiptRejected() {
        seedWorkOrder();
        seedTask(TASK_LAST, 10);
        Long dispatchId = seedDispatch(TASK_LAST, 10, SubcontractDispatch.STATUS_SENT, "SC202612-903");
        stubErpClient.pending = new BigDecimal("6");

        BusinessException e = assertThrows(BusinessException.class,
                () -> receiptService.receipt(request(dispatchId, new BigDecimal("7"))));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("还可收 6"), e.getMessage());
        assertNull(stubErpClient.lastReceiptRequest);
        assertEquals(0, countReceipt());
    }

    @Test
    @DisplayName("M4 ERP 报错：原样带出 ERP 的话，台账 0 行")
    void erpErrorPropagates() {
        seedWorkOrder();
        seedTask(TASK_LAST, 10);
        Long dispatchId = seedDispatch(TASK_LAST, 10, SubcontractDispatch.STATUS_SENT, "SC202612-904");
        stubErpClient.pending = new BigDecimal("10");
        stubErpClient.receiptError = "单据状态为 SUBMITTED，不允许收货";

        BusinessException e = assertThrows(BusinessException.class,
                () -> receiptService.receipt(request(dispatchId, new BigDecimal("4"))));
        assertEquals(ErrorCode.ERP_UNAVAILABLE.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("单据状态为 SUBMITTED"), "ERP 原话不能吞：" + e.getMessage());
        assertEquals(0, countReceipt(), "ERP 失败不落台账");
    }

    @Test
    @DisplayName("M5 幂等键按 dispatchId + 递增 seqNo 生成：SUBCON_RCPT:{id}:1 然后 :2")
    void idempotencyKeyUsesSeqNo() {
        seedWorkOrder();
        seedTask(TASK_LAST, 10);
        Long dispatchId = seedDispatch(TASK_LAST, 10, SubcontractDispatch.STATUS_SENT, "SC202612-905");
        stubErpClient.pending = new BigDecimal("10");

        receiptService.receipt(request(dispatchId, new BigDecimal("4")));
        String firstKey = stubErpClient.lastReceiptRequest.getIdempotencyKey();
        stubErpClient.receiptNo = "SCR202612-005B";
        SubcontractReceiptView second = receiptService.receipt(request(dispatchId, new BigDecimal("3")));

        assertEquals("SUBCON_RCPT:" + dispatchId + ":1", firstKey);
        assertEquals("SUBCON_RCPT:" + dispatchId + ":2", stubErpClient.lastReceiptRequest.getIdempotencyKey());
        assertEquals(2, second.getSeqNo());
        assertEquals(2, countReceipt());
    }

    @Test
    @DisplayName("M6 ERP 回同一张单（连点/重试）：撞唯一索引回既有行，不报错也不新增")
    void duplicateReceiptNoReturnsExisting() {
        seedWorkOrder();
        seedTask(TASK_LAST, 10);
        Long dispatchId = seedDispatch(TASK_LAST, 10, SubcontractDispatch.STATUS_SENT, "SC202612-906");
        stubErpClient.pending = new BigDecimal("10");
        stubErpClient.receiptNo = "SCR202612-006";

        SubcontractReceiptView first = receiptService.receipt(request(dispatchId, new BigDecimal("4")));
        // 第二次 ERP 仍回同一张单（真机重试场景：ERP 幂等命中），台账不能插第二行
        SubcontractReceiptView again = receiptService.receipt(request(dispatchId, new BigDecimal("4")));

        assertEquals(first.getDocNo(), again.getDocNo(), "回既有台账行，不新增");
        assertEquals(1, countReceipt());
    }

    @Test
    @DisplayName("M7 委外已收数量汇总：完工 payload 的 subcontractReceivedQty = 台账合计")
    void receivedQtySumsLedger() {
        seedWorkOrder();
        seedTask(TASK_LAST, 10);
        Long dispatchId = seedDispatch(TASK_LAST, 10, SubcontractDispatch.STATUS_SENT, "SC202612-907");
        stubErpClient.pending = new BigDecimal("10");

        receiptService.receipt(request(dispatchId, new BigDecimal("4")));
        stubErpClient.receiptNo = "SCR202612-007B";
        receiptService.receipt(request(dispatchId, new BigDecimal("3")));

        assertEquals(0, new BigDecimal("7").compareTo(receiptService.receivedQtyOf(WO)), "4 + 3");
    }

    @Test
    @DisplayName("M8 整单委外（已收 = 产出）：完工 handler 跳过入库，不调 ERP inbound")
    void handlerSkipsWhenFullyReceived() {
        seedWorkOrder();
        String result = completedHandler.handle(event(payload("10", "10")));

        assertTrue(result.contains("已全部由委外收货入库"), result);
        assertNull(stubErpClient.lastInboundRequest, "整单委外不能再入一次库（同一批成品双入账）");
    }

    @Test
    @DisplayName("M9 部分委外与无委外：入库数量 = producedQty − 已收；无此字段时退回原逻辑")
    void handlerDeductsPartialAndKeepsLegacy() {
        seedWorkOrder();
        completedHandler.handle(event(payload("10", "4")));
        assertEquals(0, new BigDecimal("6").compareTo(stubErpClient.lastInboundRequest.getQuantity()),
                "部分委外只入自制那部分 10 − 4");

        stubErpClient.lastInboundRequest = null;
        completedHandler.handle(event(payload("10", null)));
        assertEquals(0, new BigDecimal("10").compareTo(stubErpClient.lastInboundRequest.getQuantity()),
                "无委外工序的工单入库数量与老逻辑一致");
    }

    @Test
    @DisplayName("M10 整单委外 + 未配置入库仓库：仍应跳过，不能被「缺仓库」拦成 DEAD")
    void fullyReceivedSkipsEvenWithoutWarehouse() {
        seedWorkOrder();
        erpProperties.setDefaultWarehouseId(null);
        try {
            String result = completedHandler.handle(event(payload("10", "10")));
            assertTrue(result.contains("已全部由委外收货入库"), result);
            assertNull(stubErpClient.lastInboundRequest, "缺仓库配置也不该往回入一笔");
        } finally {
            erpProperties.setDefaultWarehouseId(1L);
        }
    }

    // ------------------------------------------------------------------ 测试替身

    @TestConfiguration
    static class StubConfig {

        @Bean
        @Primary
        StubErpClient stubErpClient(ErpIntegrationProperties properties, ObjectMapper objectMapper) {
            return new StubErpClient(properties, objectMapper);
        }
    }

    static class StubErpClient extends ErpOpenApiClient {

        ErpSubcontractReceiptRequest lastReceiptRequest;
        StockWriteRequest lastInboundRequest;
        BigDecimal pending = new BigDecimal("10");
        String receiptNo = "SCR202612-900";
        String receiptError;

        StubErpClient(ErpIntegrationProperties properties, ObjectMapper objectMapper) {
            super(properties, objectMapper);
        }

        @Override
        public List<ErpSubcontractStatusDto> fetchSubcontracts(List<String> externalNos) {
            ErpSubcontractStatusDto dto = new ErpSubcontractStatusDto();
            dto.setExternalNo(externalNos.isEmpty() ? null : externalNos.get(0));
            ErpSubcontractStatusDto.Item item = new ErpSubcontractStatusDto.Item();
            item.setMaterialId(MATERIAL);
            item.setQuantity(new BigDecimal("10"));
            item.setReceivedQty(new BigDecimal("10").subtract(pending));
            item.setPendingQty(pending);
            dto.setItems(new ArrayList<>(List.of(item)));
            return List.of(dto);
        }

        @Override
        public ErpSubcontractReceiptResponse subcontractReceipt(String bizNo, ErpSubcontractReceiptRequest request) {
            if (receiptError != null) {
                throw new ErpCallException(30002, receiptError, false);
            }
            this.lastReceiptRequest = request;
            ErpSubcontractReceiptResponse response = new ErpSubcontractReceiptResponse();
            response.setBizNo(bizNo);
            BigDecimal qty = request.getLines().get(0).getQuantity();
            response.setReceiptNo(receiptNo);
            response.setPostedLines(1);
            response.setComponentCostAmount(qty.multiply(new BigDecimal("10")));
            response.setProcessingAmount(qty.multiply(new BigDecimal("12.5")));
            response.setTotalAmount(qty.multiply(new BigDecimal("22.5")));
            response.setIdempotent(false);
            return response;
        }

        @Override
        public StockWriteResponse inbound(StockWriteRequest request) {
            this.lastInboundRequest = request;
            StockWriteResponse response = new StockWriteResponse();
            response.setBizNo("IN202612-900");
            return response;
        }

        void reset() {
            lastReceiptRequest = null;
            lastInboundRequest = null;
            pending = new BigDecimal("10");
            receiptNo = "SCR202612-900";
            receiptError = null;
        }
    }

    // ------------------------------------------------------------------ 夹具

    private SubcontractReceiptCreateRequest request(Long dispatchId, BigDecimal quantity) {
        SubcontractReceiptCreateRequest request = new SubcontractReceiptCreateRequest();
        request.setDispatchId(dispatchId);
        request.setQuantity(quantity);
        return request;
    }

    /** 完工事件：payload 直接手写 JSON，避免依赖 WorkOrderServiceImpl 的组包细节 */
    private OutboxEvent event(String payload) {
        OutboxEvent event = new OutboxEvent();
        event.setTopic("WO_COMPLETED");
        event.setDocNo("WO-M120-1");
        event.setPayload(payload);
        return event;
    }

    private String payload(String producedQty, String subcontractReceivedQty) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("orderId", WO);
        map.put("docNo", "WO-M120-1");
        map.put("productMaterialId", MATERIAL);
        map.put("productBatchNo", "B-M120");
        map.put("producedQty", producedQty);
        map.put("scrapQty", 0);
        map.put("qualityStatus", "PASS");
        if (subcontractReceivedQty != null) {
            map.put("subcontractReceivedQty", subcontractReceivedQty);
        }
        try {
            return new ObjectMapper().writeValueAsString(map);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void seedWorkOrder() {
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT-M120', 'RT-M120', '委外收货测试路线', '1.0', ?, 'ACTIVE', 0, FALSE) "
                        + "ON CONFLICT (id) DO NOTHING",
                ROUTING, MATERIAL);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "station_type, std_minutes, status, version, deleted) "
                        + "VALUES (?, 1, 'OP-M120-10', ?, 10, 'OP10', '委外热处理', 'HEAT', 10, 'ENABLED', 0, FALSE) "
                        + "ON CONFLICT (id) DO NOTHING",
                OP_10, ROUTING);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "station_type, std_minutes, status, version, deleted) "
                        + "VALUES (?, 1, 'OP-M120-20', ?, 20, 'OP20', '包装', 'PACK', 5, 'ENABLED', 0, FALSE) "
                        + "ON CONFLICT (id) DO NOTHING",
                OP_20, ROUTING);
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, tracking, "
                        + "status, version, deleted) VALUES (?, 1, ?, 'M120-FG', '委外收货成品', 'PCS', 'NONE', "
                        + "'ENABLED', 0, FALSE) ON CONFLICT (id) DO NOTHING",
                MATERIAL, MATERIAL);
        jdbc.update("INSERT INTO wo_order (id, tenant_id, doc_no, routing_id, product_material_id, plan_qty, "
                        + "status, version, deleted) VALUES (?, 1, 'WO-M120-1', ?, ?, 10, 'IN_PROGRESS', 0, FALSE)",
                WO, ROUTING, MATERIAL);
    }

    private void seedTask(Long taskId, int seq) {
        Long operationId = seq == 10 ? OP_10 : OP_20;
        jdbc.update("INSERT INTO wo_operation_task (id, tenant_id, work_order_id, operation_id, seq, plan_qty, "
                        + "status, is_outsourced, subcontract_supplier_id, subcontract_supplier_name, "
                        + "subcontract_price, subcontract_lead_days, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, 10, 'PENDING', TRUE, 900001, '委外测试供应商', 12.5, 3, 0, FALSE)",
                taskId, WO, operationId, seq);
    }

    private Long seedDispatch(Long taskId, int seq, String status, String erpBizNo) {
        SubcontractDispatch dispatch = new SubcontractDispatch();
        dispatch.setDocNo("SCD-M120-" + taskId);
        dispatch.setExternalNo("SCD-M120-" + taskId);
        dispatch.setWorkOrderId(WO);
        dispatch.setWorkOrderDocNo("WO-M120-1");
        dispatch.setOperationTaskId(taskId);
        dispatch.setOperationSeq(seq);
        dispatch.setQty(10L);
        dispatch.setUnitPrice(new BigDecimal("12.5"));
        dispatch.setProcessingAmount(new BigDecimal("125"));
        dispatch.setErpBizNo(erpBizNo);
        dispatch.setStatus(status);
        dispatchMapper.insert(dispatch);
        return dispatch.getId();
    }

    private int countReceipt() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM wo_subcontract_receipt WHERE work_order_id = ?",
                Integer.class, WO);
        return count == null ? 0 : count;
    }

    private void cleanup() {
        jdbc.update("DELETE FROM wo_subcontract_receipt WHERE work_order_id = ?", WO);
        jdbc.update("DELETE FROM wo_subcontract_dispatch WHERE work_order_id = ?", WO);
        jdbc.update("DELETE FROM wo_operation_task WHERE work_order_id = ?", WO);
        jdbc.update("DELETE FROM wo_order WHERE id = ?", WO);
        // sys_outbox 由 handler 造（无副作用，但同库共享，按单号清）
        jdbc.update("DELETE FROM sys_outbox WHERE doc_no = 'WO-M120-1'");
    }
}
