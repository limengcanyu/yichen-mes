package com.yichen.mes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MaterialReturnDetail;
import com.yichen.mes.execution.dto.MaterialReturnRequest;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.entity.SubcontractDispatch;
import com.yichen.mes.execution.mapper.SubcontractDispatchMapper;
import com.yichen.mes.execution.service.MaterialReturnService;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.ErpSubcontractReturnRequest;
import com.yichen.mes.openapi.dto.ErpSubcontractReturnResponse;
import com.yichen.mes.openapi.dto.ErpSubcontractStatusDto;
import com.yichen.mes.openapi.dto.StockWriteRequest;
import com.yichen.mes.openapi.dto.StockWriteResponse;
import com.yichen.mes.openapi.outbox.MaterialReturnHandler;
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
 * M121 委外退料：MES 退料单 → ERP 委外退货单（SCT + 回冲 1408）。
 *
 * <p>这里<b>不</b>覆盖「ERP 真的退了货」——那靠真机 18080 验收（ERP 侧已有 10 例自动测试）。
 * 本类锁 MES 侧五条：① 委外领料单的退料事件带 {@code scene}/{@code subcontractNo}/{@code materialCode}，
 * 幂等键是 {@code SCS-RET:退料单号}；② 处理器按 scene 分流到委外退货接口，绝不落到普通反向入库；
 * ③ 跨系统 materialId 不同源时用物料编码换成 ERP 组件 id（M120 教训）；④ 退超 ERP 可退量在 MES 侧就拒，
 * 不把事件投成 DEAD；⑤ 退货成本按 ERP 回执回写到原领料行，幂等命中不重复累加。</p>
 */
class SubcontractReturnTest extends PostgresIntegrationTest {

    private static final Long ROUTING = 884601L;
    private static final Long OPERATION = 884602L;
    private static final Long WO = 884603L;
    /** 组件物料：MES 侧 id 与 ERP 侧 id 刻意不同（真机就是这样，见 M120） */
    private static final Long MES_MATERIAL = 884604L;
    private static final Long ERP_MATERIAL = 884605L;
    private static final Long ISSUE = 884606L;
    private static final Long ISSUE_LINE = 884607L;
    private static final Long DISPATCH = 884608L;
    private static final String SUBCONTRACT_NO = "SC202612-014";
    private static final String ISSUE_DOC_NO = "MR-M121-001";
    private static final String EXTERNAL_NO = "SCD-M121-001";
    private static final String MATERIAL_CODE = "M121-CMP";

    @Autowired private MaterialReturnService returnService;
    @Autowired private MaterialReturnHandler handler;
    @Autowired private SubcontractDispatchMapper dispatchMapper;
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
    }

    @AfterEach
    void tearDown() {
        // 配置 bean 单例：开关必须还原，否则同 JVM 后续类会莫名开始调 ERP
        erpProperties.setEnabled(originalEnabled);
        cleanup();
        TenantContext.clear();
    }

    // ------------------------------------------------------------------ 退料落库

    @Test
    @DisplayName("M1 委外领料单退料：退料单落库、领料行已退累加、事件带 scene/委外单号/物料编码")
    void returnWritesOutboxWithSubcontractScene() {
        seed(SubcontractDispatch.STATUS_SENT);

        MaterialReturnDetail detail = returnService.post(ISSUE, request(ISSUE_LINE, "2"));

        assertTrue(detail.getHeader().getDocNo().startsWith("RT"), detail.getHeader().getDocNo());
        assertEquals(1, detail.getLines().size());
        assertEquals(0, new BigDecimal("2").compareTo(detail.getLines().get(0).getQty()));
        assertEquals(0, new BigDecimal("2").compareTo(qty("SELECT returned_qty FROM wo_material_issue_line "
                + "WHERE id = ?", ISSUE_LINE)), "领料行已退量要回写");
        assertEquals("PARTIAL_RETURNED", str("SELECT status FROM wo_material_issue_line WHERE id = ?", ISSUE_LINE));

        Map<String, Object> payload = payloadOf(detail.getHeader().getDocNo());
        assertEquals("SUBCONTRACT", payload.get("scene"), "委外退料必须带场景，否则会被当成普通反向入库");
        assertEquals(SUBCONTRACT_NO, payload.get("subcontractNo"));
        assertEquals(detail.getHeader().getDocNo(), payload.get("issueDocNo"));
        assertEquals(ISSUE_DOC_NO, payload.get("sourceIssueDocNo"), "成本要按原领料单回冲");
        List<Map<String, Object>> lines = linesOf(payload);
        assertEquals(MATERIAL_CODE, lines.get(0).get("materialCode"), "跨系统只有编码同源，必须带出去");
        // JSON 反序列化到 Map 后数字可能落成 String，按值比
        assertEquals(ISSUE_LINE, Long.valueOf(String.valueOf(lines.get(0).get("issueLineId"))));
    }

    @Test
    @DisplayName("M2 退超已发量：10001 可退 10，本次 11，退料单与事件都不落")
    void overReturnRejectedLocally() {
        seed(SubcontractDispatch.STATUS_SENT);

        BusinessException e = assertThrows(BusinessException.class,
                () -> returnService.post(ISSUE, request(ISSUE_LINE, "11")));

        assertEquals(ErrorCode.MATERIAL_RETURN_EXCEEDED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("可退 10"), e.getMessage());
        assertEquals(0, countReturn());
        assertEquals(0, countOutbox(), "本地拦掉就不该推事件");
    }

    // ------------------------------------------------------------------ 处理器分流

    @Test
    @DisplayName("M3 处理器分流：scene=SUBCONTRACT 走委外退货，幂等键 SCS-RET:退料单号，绝不调普通入库")
    void handlerRoutesToSubcontractReturn() {
        seed(SubcontractDispatch.STATUS_SENT);
        String returnDocNo = returnAndGetDocNo("2");

        String result = handler.handle(event(returnDocNo));

        assertNotNull(stubErpClient.lastReturnRequest, "必须调 ERP 委外退货接口");
        assertNull(stubErpClient.lastInboundRequest, "委外退料不能落成普通反向入库（1408 会永远挂着）");
        assertEquals("SCS-RET:" + returnDocNo, stubErpClient.lastReturnRequest.getIdempotencyKey());
        assertEquals(SUBCONTRACT_NO, stubErpClient.lastSubcontractNo);
        assertEquals(1, stubErpClient.lastReturnRequest.getLines().size());
        assertTrue(stubErpClient.lastReturnRequest.getLines().get(0).getQuantity()
                .compareTo(new BigDecimal("2")) == 0);
        assertTrue(result.contains("SCT202612-900"), result);
    }

    @Test
    @DisplayName("M4 跨系统 id 不同源：领料行是 MES 的 materialId，按物料编码换成 ERP 组件 id 再退")
    void materialIdMappedByCode() {
        seed(SubcontractDispatch.STATUS_SENT);
        String returnDocNo = returnAndGetDocNo("2");

        handler.handle(event(returnDocNo));

        assertEquals(ERP_MATERIAL, stubErpClient.lastReturnRequest.getLines().get(0).getMaterialId(),
                "MES 的 id 绝不能直接当 ERP 的主键传（M120 踩过）");
    }

    @Test
    @DisplayName("M5 退超 ERP 可退量（已收货消耗的部分）：post 同步就拒，退料单与事件都不落")
    void overErpReturnableRejectedInSyncPath() {
        seed(SubcontractDispatch.STATUS_SENT);
        // 发 10、已退 0、按收货比例已消耗 6.4 → 可退 3.6
        stubErpClient.returnableQty = new BigDecimal("3.6");

        BusinessException e = assertThrows(BusinessException.class, () -> returnAndGetDocNo("4"));

        assertEquals(ErrorCode.MATERIAL_RETURN_EXCEEDED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("还可退 3.6"), e.getMessage());
        assertTrue(e.getMessage().contains("已收货消耗"), "要说清为什么不能退：" + e.getMessage());
        assertEquals(0, countOutbox(), "同步拦掉就不该推事件");
        assertNull(stubErpClient.lastReturnRequest, "本地能判出来的超退不必惊动 ERP");
    }

    @Test
    @DisplayName("M5b handler 侧仍留兜底：post 通过后 ERP 侧被消耗，异步执行照样拒且不提交 ERP")
    void overErpReturnableStillGuardInHandler() {
        seed(SubcontractDispatch.STATUS_SENT);
        stubErpClient.returnableQty = new BigDecimal("10");
        String returnDocNo = returnAndGetDocNo("4");
        // 模拟「退料单已落地之后，ERP 那边收货把剩余可退吃掉了」的并发窗口
        stubErpClient.returnableQty = BigDecimal.ZERO;

        ErpCallException e = assertThrows(ErpCallException.class, () -> handler.handle(event(returnDocNo)));

        assertTrue(e.getMessage().contains("可退 0"), e.getMessage());
        assertNull(stubErpClient.lastReturnRequest, "ERP 已判超退就不该再提交退货单");
    }

    @Test
    @DisplayName("M6 台账镜像：退货成功后 wo_subcontract_dispatch.returned_qty 累加，幂等命中不重复加")
    void dispatchMirrorAccumulatesOnce() {
        seed(SubcontractDispatch.STATUS_SENT);
        String first = returnAndGetDocNo("2");
        handler.handle(event(first));
        assertEquals(0, new BigDecimal("2").compareTo(dispatchMirror()));

        stubErpClient.idempotent = true;
        String second = returnAndGetDocNo("3");
        handler.handle(event(second));
        assertEquals(0, new BigDecimal("2").compareTo(dispatchMirror()), "ERP 幂等命中说明没真退，镜像不能再加");
    }

    @Test
    @DisplayName("M7 退货成本回写原领料行：按 ERP 回执金额累加，幂等命中不重复累加")
    void costWrittenBackToIssueLine() {
        seed(SubcontractDispatch.STATUS_SENT);
        String first = returnAndGetDocNo("2");
        handler.handle(event(first));
        assertEquals(0, new BigDecimal("20").compareTo(qty(
                "SELECT returned_cost_amount FROM wo_material_issue_line WHERE id = ?", ISSUE_LINE)),
                "2 × 10 = 20");

        stubErpClient.idempotent = true;
        String second = returnAndGetDocNo("3");
        handler.handle(event(second));
        assertEquals(0, new BigDecimal("20").compareTo(qty(
                "SELECT returned_cost_amount FROM wo_material_issue_line WHERE id = ?", ISSUE_LINE)),
                "幂等命中的回执金额是首次的，再加一次就翻倍");
    }

    @Test
    @DisplayName("M8 ERP 报错：原话带出，台账镜像与成本都不动")
    void erpErrorPropagatesWithoutSideEffects() {
        seed(SubcontractDispatch.STATUS_SENT);
        stubErpClient.returnError = "委外单 SC202612-014 组件已全部消耗，可退 0";
        String returnDocNo = returnAndGetDocNo("2");

        ErpCallException e = assertThrows(ErpCallException.class, () -> handler.handle(event(returnDocNo)));

        assertTrue(e.getMessage().contains("可退 0"), "ERP 原话不能吞：" + e.getMessage());
        assertEquals(0, BigDecimal.ZERO.compareTo(dispatchMirror()));
        assertEquals(0, BigDecimal.ZERO.compareTo(qty(
                "SELECT returned_cost_amount FROM wo_material_issue_line WHERE id = ?", ISSUE_LINE)));
    }

    @Test
    @DisplayName("M9 缺委外单号的委外退料：报清楚原因，不调 ERP")
    void missingSubcontractNoRejected() {
        seed(SubcontractDispatch.STATUS_SENT);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("issueDocNo", "MR-M121-X");
        payload.put("scene", "SUBCONTRACT");
        payload.put("lines", List.of(linePayload(1, MES_MATERIAL, MATERIAL_CODE, "2")));

        ErpCallException e = assertThrows(ErpCallException.class,
                () -> handler.handle(event("MR-M121-X", payload)));

        assertTrue(e.getMessage().contains("缺少 ERP 委外单号"), e.getMessage());
        assertNull(stubErpClient.lastReturnRequest);
        assertNull(stubErpClient.lastInboundRequest);
    }

    @Test
    @DisplayName("M10 普通退料不受影响：scene=NORMAL 仍走 /inventory/inbound 逐行回冲")
    void normalReturnStillUsesInbound() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("issueDocNo", "MR-M121-N");
        payload.put("sourceIssueDocNo", ISSUE_DOC_NO);
        payload.put("scene", "NORMAL");
        payload.put("lines", List.of(linePayload(1, MES_MATERIAL, MATERIAL_CODE, "2")));
        erpProperties.setDefaultIssueWarehouseId(1L);

        handler.handle(event("MR-M121-N", payload));

        assertNotNull(stubErpClient.lastInboundRequest, "普通退料走原链路");
        assertNull(stubErpClient.lastReturnRequest);
        assertEquals("MR:MR-M121-N:1:RET", stubErpClient.lastInboundRequest.getIdempotencyKey());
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

        ErpSubcontractReturnRequest lastReturnRequest;
        StockWriteRequest lastInboundRequest;
        String lastSubcontractNo;
        BigDecimal returnableQty = new BigDecimal("10");
        String returnNo = "SCT202612-900";
        String returnError;
        boolean idempotent;

        StubErpClient(ErpIntegrationProperties properties, ObjectMapper objectMapper) {
            super(properties, objectMapper);
        }

        /** 组件行用 **ERP 的** materialId，与 MES 领料行的 id 刻意不同 */
        @Override
        public List<ErpSubcontractStatusDto> fetchSubcontracts(List<String> externalNos) {
            ErpSubcontractStatusDto dto = new ErpSubcontractStatusDto();
            dto.setBizNo(SUBCONTRACT_NO);
            dto.setExternalNo(externalNos.isEmpty() ? null : externalNos.get(0));
            ErpSubcontractStatusDto.Item item = new ErpSubcontractStatusDto.Item();
            item.setMaterialId(ERP_MATERIAL);
            item.setQuantity(new BigDecimal("10"));
            item.setReceivedQty(BigDecimal.ZERO);
            item.setPendingQty(new BigDecimal("10"));
            ErpSubcontractStatusDto.Component component = new ErpSubcontractStatusDto.Component();
            component.setMaterialId(ERP_MATERIAL);
            component.setMaterialCode(MATERIAL_CODE);
            component.setIssuedQty(new BigDecimal("10"));
            component.setReturnedQty(BigDecimal.ZERO);
            component.setReturnableQty(returnableQty);
            component.setPendingQty(BigDecimal.ZERO);
            item.setComponents(new ArrayList<>(List.of(component)));
            dto.setItems(new ArrayList<>(List.of(item)));
            return List.of(dto);
        }

        @Override
        public ErpSubcontractReturnResponse subcontractReturn(String bizNo, ErpSubcontractReturnRequest request) {
            if (returnError != null) {
                throw new ErpCallException(30002, returnError, false);
            }
            this.lastSubcontractNo = bizNo;
            this.lastReturnRequest = request;
            ErpSubcontractReturnResponse response = new ErpSubcontractReturnResponse();
            response.setBizNo(bizNo);
            response.setExternalNo(EXTERNAL_NO);
            response.setReturnNo(returnNo);
            response.setPostedLines(request.getLines().size());
            List<ErpSubcontractReturnResponse.ReturnLine> lines = new ArrayList<>();
            BigDecimal total = BigDecimal.ZERO;
            int lineNo = 1;
            for (ErpSubcontractReturnRequest.Line line : request.getLines()) {
                ErpSubcontractReturnResponse.ReturnLine back = new ErpSubcontractReturnResponse.ReturnLine();
                back.setLineNo(lineNo++);
                back.setMaterialId(line.getMaterialId());
                back.setQuantity(line.getQuantity());
                // 单价 10：退 2 就是 20，便于断言
                back.setCostAmount(line.getQuantity().multiply(new BigDecimal("10")));
                back.setUnitCost(new BigDecimal("10"));
                lines.add(back);
                total = total.add(back.getCostAmount());
            }
            response.setLines(lines);
            response.setTotalCostAmount(total);
            response.setIdempotent(idempotent);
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
            lastReturnRequest = null;
            lastInboundRequest = null;
            lastSubcontractNo = null;
            returnableQty = new BigDecimal("10");
            returnNo = "SCT202612-900";
            returnError = null;
            idempotent = false;
        }
    }

    // ------------------------------------------------------------------ 夹具

    private MaterialReturnRequest request(Long issueLineId, String qty) {
        MaterialReturnRequest request = new MaterialReturnRequest();
        MaterialReturnRequest.Line line = new MaterialReturnRequest.Line();
        line.setIssueLineId(issueLineId);
        line.setQty(new BigDecimal(qty));
        line.setReason("OVER_ISSUE");
        request.setLines(List.of(line));
        return request;
    }

    private String returnAndGetDocNo(String qty) {
        return returnService.post(ISSUE, request(ISSUE_LINE, qty)).getHeader().getDocNo();
    }

    private Map<String, Object> linePayload(int lineNo, Long materialId, String materialCode, String qty) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("lineNo", lineNo);
        line.put("materialId", materialId);
        line.put("materialCode", materialCode);
        line.put("quantity", qty);
        return line;
    }

    private OutboxEvent event(String docNo) {
        Map<String, Object> payload = payloadOf(docNo);
        return event(docNo, payload);
    }

    private OutboxEvent event(String docNo, Map<String, Object> payload) {
        OutboxEvent event = new OutboxEvent();
        event.setTopic("MATERIAL_RETURNED");
        event.setDocNo(docNo);
        try {
            event.setPayload(new ObjectMapper().writeValueAsString(payload));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return event;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> payloadOf(String returnDocNo) {
        String raw = str("SELECT payload FROM sys_outbox WHERE doc_no = ? ORDER BY id DESC LIMIT 1", returnDocNo);
        assertNotNull(raw, "退料单 " + returnDocNo + " 没有 Outbox 事件");
        try {
            return new ObjectMapper().readValue(raw, Map.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> linesOf(Map<String, Object> payload) {
        return (List<Map<String, Object>>) payload.get("lines");
    }

    private BigDecimal dispatchMirror() {
        return qty("SELECT returned_qty FROM wo_subcontract_dispatch WHERE id = ?", DISPATCH);
    }

    private int countReturn() {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM wo_material_return WHERE issue_id = ?", Integer.class, ISSUE);
        return count == null ? 0 : count;
    }

    private int countOutbox() {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_outbox WHERE doc_no LIKE 'RT%' AND topic = 'MATERIAL_RETURNED'",
                Integer.class);
        return count == null ? 0 : count;
    }

    private BigDecimal qty(String sql, Object... args) {
        BigDecimal value = jdbc.queryForObject(sql, BigDecimal.class, args);
        return value == null ? BigDecimal.ZERO : value;
    }

    private String str(String sql, Object... args) {
        return jdbc.queryForObject(sql, String.class, args);
    }

    /**
     * 造一张「已发」的委外领料单 + 下发台账。
     *
     * <p>领料行刻意存 **MES 的** materialId（页面按 BOM 带出就是这样），让 M8 的编码映射真正被走到。</p>
     */
    private void seed(String dispatchStatus) {
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT-M121', 'RT-M121', '委外退料测试路线', '1.0', ?, 'ACTIVE', 0, FALSE) "
                        + "ON CONFLICT (id) DO NOTHING",
                ROUTING, MES_MATERIAL);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "station_type, std_minutes, status, version, deleted) "
                        + "VALUES (?, 1, 'OP-M121-10', ?, 10, 'OP10', '外协热处理', 'HEAT', 10, 'ENABLED', 0, FALSE) "
                        + "ON CONFLICT (id) DO NOTHING",
                OPERATION, ROUTING);
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, tracking, "
                        + "status, version, deleted) VALUES (?, 1, ?, ?, '委外组件', 'PCS', 'NONE', "
                        + "'ENABLED', 0, FALSE) ON CONFLICT (id) DO NOTHING",
                MES_MATERIAL, ERP_MATERIAL, MATERIAL_CODE);
        jdbc.update("INSERT INTO wo_order (id, tenant_id, doc_no, routing_id, product_material_id, plan_qty, "
                        + "status, version, deleted) VALUES (?, 1, 'WO-M121-1', ?, ?, 10, 'IN_PROGRESS', 0, FALSE)",
                WO, ROUTING, MES_MATERIAL);
        jdbc.update("INSERT INTO wo_material_issue (id, tenant_id, doc_no, work_order_id, work_order_doc_no, "
                        + "issue_time, status, issue_scene, subcontract_no, deleted) "
                        + "VALUES (?, 1, ?, ?, 'WO-M121-1', CURRENT_TIMESTAMP, 'ISSUED', 'SUBCONTRACT', ?, FALSE)",
                ISSUE, ISSUE_DOC_NO, WO, SUBCONTRACT_NO);
        jdbc.update("INSERT INTO wo_material_issue_line (id, tenant_id, doc_no, issue_id, line_no, material_id, "
                        + "material_code, issue_qty, returned_qty, scrapped_qty, issued_cost_amount, "
                        + "returned_cost_amount, status, deleted) "
                        + "VALUES (?, 1, ?, ?, 1, ?, ?, 10, 0, 0, 100, 0, 'ISSUED', FALSE)",
                ISSUE_LINE, ISSUE_DOC_NO, ISSUE, MES_MATERIAL, MATERIAL_CODE);

        SubcontractDispatch dispatch = new SubcontractDispatch();
        dispatch.setId(DISPATCH);
        dispatch.setDocNo(EXTERNAL_NO);
        dispatch.setExternalNo(EXTERNAL_NO);
        dispatch.setWorkOrderId(WO);
        dispatch.setWorkOrderDocNo("WO-M121-1");
        dispatch.setOperationTaskId(900001L);
        dispatch.setOperationSeq(10);
        dispatch.setQty(10L);
        dispatch.setUnitPrice(new BigDecimal("15.8"));
        dispatch.setProcessingAmount(new BigDecimal("158"));
        dispatch.setErpBizNo(SUBCONTRACT_NO);
        dispatch.setStatus(dispatchStatus);
        dispatch.setReturnedQty(BigDecimal.ZERO);
        dispatchMapper.insert(dispatch);
    }

    private void cleanup() {
        jdbc.update("DELETE FROM sys_outbox WHERE topic = 'MATERIAL_RETURNED' AND doc_no LIKE 'MR%'");
        jdbc.update("DELETE FROM wo_material_return_line WHERE doc_no LIKE 'MR%'");
        jdbc.update("DELETE FROM wo_material_return WHERE issue_id = ?", ISSUE);
        jdbc.update("DELETE FROM wo_material_issue_line WHERE issue_id = ?", ISSUE);
        jdbc.update("DELETE FROM wo_material_issue WHERE work_order_id = ?", WO);
        jdbc.update("DELETE FROM wo_subcontract_dispatch WHERE work_order_id = ?", WO);
        jdbc.update("DELETE FROM wo_order WHERE id = ?", WO);
    }
}
