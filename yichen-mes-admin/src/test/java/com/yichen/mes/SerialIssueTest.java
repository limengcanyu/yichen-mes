package com.yichen.mes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomLineRequest;
import com.yichen.mes.base.entity.Material;
import com.yichen.mes.base.mapper.MaterialMapper;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.execution.dto.MaterialIssueCreateRequest;
import com.yichen.mes.execution.dto.MaterialIssueDetail;
import com.yichen.mes.execution.dto.MaterialIssueLineRequest;
import com.yichen.mes.execution.dto.MaterialReturnRequest;
import com.yichen.mes.execution.dto.MaterialScrapRequest;
import com.yichen.mes.execution.dto.ShortageCheck;
import com.yichen.mes.execution.dto.ShortageLine;
import com.yichen.mes.execution.entity.MaterialIssueLine;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.MaterialIssueService;
import com.yichen.mes.execution.service.MaterialReturnService;
import com.yichen.mes.execution.service.MaterialScrapService;
import com.yichen.mes.execution.service.ShortageCheckService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.execution.stock.MaterialStockPort;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.config.ErpIntegrationProperties;
import com.yichen.mes.openapi.dto.MaterialIssuedPayload;
import com.yichen.mes.openapi.dto.MaterialReturnedPayload;
import com.yichen.mes.openapi.dto.StockWriteRequest;
import com.yichen.mes.openapi.dto.StockWriteResponse;
import com.yichen.mes.openapi.outbox.MaterialIssueHandler;
import com.yichen.mes.openapi.outbox.MaterialReturnHandler;
import com.yichen.mes.support.PostgresIntegrationTest;
import com.yichen.mes.trace.dto.SerialTraceView;
import com.yichen.mes.trace.dto.WorkOrderSerialTrace;
import com.yichen.mes.trace.service.SerialTraceService;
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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M67 领料按序列号指定（docs/serial-issue-design.md）。
 *
 * <p>四组口径：
 * ① 发料：SERIAL 物料必须给号、数量由号数决定、不占本地批次账；
 * ② 退料/报废：只能对「已领且未退未废」的号操作；
 * ③ 倒冲与齐套：SERIAL 物料明确拒绝倒冲、缺料检查改提示「见 ERP」；
 * ④ 追溯：只答「同工单关联」，成品号与料号两头都能查。
 */
@Import(SerialIssueTest.ErpStub.class)
@TestPropertySource(properties = "yichen.mes.erp.default-issue-warehouse-id=9001")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SerialIssueTest extends PostgresIntegrationTest {

    private static final Long PRODUCT = 8_980_001L;
    private static final Long ROUTING = 8_980_010L;
    private static final Long OPERATION = 8_980_011L;
    private static final Long SERIAL_COMP = 8_980_002L;
    private static final Long LOT_COMP = 8_980_003L;

    @Autowired private MaterialIssueService issueService;
    @Autowired private MaterialReturnService returnService;
    @Autowired private MaterialScrapService scrapService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private ShortageCheckService shortageCheckService;
    @Autowired private SerialTraceService serialTraceService;
    @Autowired private BomService bomService;
    @Autowired private MaterialMapper materialMapper;
    @Autowired private MaterialIssueHandler issueHandler;
    @Autowired private MaterialReturnHandler returnHandler;
    @Autowired private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        ErpStub.reset();
        jdbc.update("DELETE FROM tr_genealogy_edge");
        jdbc.update("DELETE FROM tr_batch");
        jdbc.update("DELETE FROM sys_outbox");
        jdbc.update("DELETE FROM wo_material_scrap_line");
        jdbc.update("DELETE FROM wo_material_scrap");
        jdbc.update("DELETE FROM wo_material_return_line");
        jdbc.update("DELETE FROM wo_material_return");
        jdbc.update("DELETE FROM wo_material_issue_line");
        jdbc.update("DELETE FROM wo_material_issue");
        jdbc.update("DELETE FROM wo_order_serial");
        jdbc.update("DELETE FROM wo_work_report");
        jdbc.update("DELETE FROM wo_operation_task");
        jdbc.update("DELETE FROM wo_order");
        jdbc.update("DELETE FROM base_bom_line");
        jdbc.update("DELETE FROM base_bom");
        jdbc.update("DELETE FROM md_material WHERE erp_material_id IN (?,?,?)", PRODUCT, SERIAL_COMP, LOT_COMP);
        jdbc.update("DELETE FROM base_operation WHERE id = ?", OPERATION);
        jdbc.update("DELETE FROM base_routing WHERE id = ?", ROUTING);

        insertMaterial(PRODUCT, "P-900", "序列号整机", "台", "SERIAL");
        insertMaterial(SERIAL_COMP, "S-900", "序列号电机", "件", "SERIAL");
        insertMaterial(LOT_COMP, "L-900", "普通机壳", "件", "NONE");
        // 普通物料的本地批次余额：证明「批次物料仍走本地账」
        jdbc.update("INSERT INTO tr_batch (id, tenant_id, batch_no, material_id, material_code, batch_type, "
                        + "qty, remaining_qty, status, version, deleted) "
                        + "VALUES (8980100, 1, 'L-900-20261224-001', ?, 'L-900', 'INCOMING', 100, 100, "
                        + "'AVAILABLE', 0, FALSE)",
                LOT_COMP);
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT202612240901', 'RT-900', '总装', '1.0', ?, 'ACTIVE', 0, FALSE)",
                ROUTING, PRODUCT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "version, deleted) VALUES (?, 1, 'OP202612240901', ?, 10, 'OP10', '装配', 0, FALSE)",
                OPERATION, ROUTING);
    }

    @AfterEach
    void tearDown() {
        ErpStub.reset();
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- ① 发料

    @Test
    @DisplayName("SERIAL 物料发料不填号 → 30043，文案点名物料与「必须逐件指定序列号」")
    void issueWithoutSerialNosRejected() {
        WorkOrder order = draftWorkOrder(BigDecimal.TEN);

        var ex = assertThrows(BusinessException.class, () -> issueService.create(
                request(order.getId(), line(SERIAL_COMP, "S-900", "2", null))));
        assertEquals(30043, ex.getCode());
        assertTrue(ex.getMessage().contains("S-900"), ex.getMessage());
    }

    @Test
    @DisplayName("号数 ≠ 数量 → 30044，文案同时给出号数与数量（不做「以谁为准」的猜测）")
    void serialCountMismatchRejected() {
        WorkOrder order = draftWorkOrder(BigDecimal.TEN);

        var ex = assertThrows(BusinessException.class, () -> issueService.create(
                request(order.getId(), line(SERIAL_COMP, "S-900", "3", "SN-A,SN-B"))));
        assertEquals(30044, ex.getCode());
        assertTrue(ex.getMessage().contains("2") && ex.getMessage().contains("3"), ex.getMessage());
    }

    @Test
    @DisplayName("号重复 → 30045，不被静默去重成「只填了 1 个」")
    void duplicatedSerialRejected() {
        WorkOrder order = draftWorkOrder(BigDecimal.TEN);

        var ex = assertThrows(BusinessException.class, () -> issueService.create(
                request(order.getId(), line(SERIAL_COMP, "S-900", "2", "SN-A,SN-A"))));
        assertEquals(30045, ex.getCode());
        assertTrue(ex.getMessage().contains("SN-A"), ex.getMessage());
    }

    @Test
    @DisplayName("超长号（65 字符）→ 30046，文案截断显示")
    void overlongSerialRejected() {
        WorkOrder order = draftWorkOrder(BigDecimal.TEN);
        String longSn = "SN" + "9".repeat(64);

        var ex = assertThrows(BusinessException.class, () -> issueService.create(
                request(order.getId(), line(SERIAL_COMP, "S-900", "1", longSn))));
        assertEquals(30046, ex.getCode());
        assertTrue(ex.getMessage().contains("64"), ex.getMessage());
    }

    @Test
    @DisplayName("正常发 2 个号：数量按号数落 2、行里存号、本地批次账不动、载荷带号")
    void issueWithSerialNos() {
        WorkOrder order = draftWorkOrder(BigDecimal.TEN);
        MaterialIssueDetail detail = issueService.create(
                request(order.getId(), line(SERIAL_COMP, "S-900", null, "SN-A;SN-B")));
        issueService.issue(detail.getHeader().getId());

        MaterialIssueLine line = linesOf(detail.getHeader().getId()).get(0);
        assertEquals("SN-A,SN-B", line.getSerialNos());
        assertEquals(0, new BigDecimal("2").compareTo(line.getIssueQty()), "数量必须由号数覆写");
        assertNull(line.getBatchId(), "序列号物料不许带本地批次");
        assertEquals(0, batchCount(SERIAL_COMP), "序列号物料不进本地批次账（设计 D3）");

        MaterialIssuedPayload payload = lastPayload("MATERIAL_ISSUED", MaterialIssuedPayload.class);
        assertEquals("SN-A,SN-B", payload.getLines().get(0).getSerialNos());
    }

    @Test
    @DisplayName("批次物料发料：载荷必须带 batchNo（既有缺陷的回归锁）")
    void lotMaterialCarriesBatchNo() {
        WorkOrder order = draftWorkOrder(BigDecimal.TEN);
        Long batchId = 8980100L;
        MaterialIssueLineRequest req = line(LOT_COMP, "L-900", "3", null);
        req.setBatchId(batchId);
        MaterialIssueDetail detail = issueService.create(request(order.getId(), req));
        issueService.issue(detail.getHeader().getId());

        MaterialIssuedPayload payload = lastPayload("MATERIAL_ISSUED", MaterialIssuedPayload.class);
        assertNotNull(payload.getLines().get(0).getBatchNo(), "批次物料不带 batchNo，ERP 会按 FIFO 自挑");
        assertNull(payload.getLines().get(0).getSerialNos());
    }

    @Test
    @DisplayName("handler 推 ERP：serialNos 与 batchNo 都进 StockWriteRequest（不是只进 remark）")
    void handlerPassesSerialNosAndBatchNo() {
        WorkOrder order = draftWorkOrder(BigDecimal.TEN);
        Long batchId = 8980100L;
        MaterialIssueLineRequest lot = line(LOT_COMP, "L-900", "1", null);
        lot.setBatchId(batchId);
        MaterialIssueDetail detail = issueService.create(request(order.getId(),
                line(SERIAL_COMP, "S-900", "1", "SN-X"), lot));
        issueService.issue(detail.getHeader().getId());

        String raw = jdbc.queryForObject(
                "SELECT payload FROM sys_outbox WHERE topic = 'MATERIAL_ISSUED' ORDER BY id DESC LIMIT 1", String.class);
        issueHandler.handle(outboxOf("MATERIAL_ISSUED", raw));

        assertEquals(2, ErpStub.requests.size());
        StockWriteRequest serial = ErpStub.requests.get(0);
        assertEquals("SN-X", serial.getSerialNos());
        StockWriteRequest lot2 = ErpStub.requests.get(1);
        assertNotNull(lot2.getBatchNo(), "批次物料必须把 batchNo 传给 ERP");
    }

    // ---------------------------------------------------------------- ② 退料 / 报废

    @Test
    @DisplayName("按号退料：退料行带号、载荷带号、ERP 幂等键仍是 MR:单号:行号:RET")
    void returnBySerial() {
        MaterialIssueDetail issued = issuedSerialOrder(2, "SN-A,SN-B");

        MaterialReturnRequest req = new MaterialReturnRequest();
        MaterialReturnRequest.Line line = new MaterialReturnRequest.Line();
        line.setIssueLineId(linesOf(issued.getHeader().getId()).get(0).getId());
        line.setQty(new BigDecimal("1"));
        line.setSerialNos("SN-A");
        req.setLines(List.of(line));
        returnService.post(issued.getHeader().getId(), req);

        String serialNos = jdbc.queryForObject(
                "SELECT serial_nos FROM wo_material_return_line ORDER BY id DESC LIMIT 1", String.class);
        assertEquals("SN-A", serialNos);
        MaterialReturnedPayload payload = lastPayload("MATERIAL_RETURNED", MaterialReturnedPayload.class);
        assertEquals("SN-A", payload.getLines().get(0).getSerialNos());
        assertTrue(payload.getLines().get(0).getLineNo() != null, "退料载荷必须带行号（参与幂等键）");

        // 详情行要随行下发 tracking 与「还能退哪些号」——退料弹窗的勾选项全靠它（坑 58）
        MaterialIssueLine after = linesOf(issued.getHeader().getId()).get(0);
        MaterialIssueDetail view = issueService.detail(issued.getHeader().getId());
        MaterialIssueLine detailLine = view.getLines().get(0);
        assertEquals("SERIAL", detailLine.getTracking());
        assertEquals(List.of("SN-B"), detailLine.getReturnableSerialNos(), "已退的 SN-A 不能再出现在可退池");
        assertEquals(0, new BigDecimal("1").compareTo(after.getReturnedQty()));
    }

    @Test
    @DisplayName("退一个没领过的号 → 30046（凭空造一件库存回 ERP 是最坏的结果）")
    void returnUnknownSerialRejected() {
        MaterialIssueDetail issued = issuedSerialOrder(2, "SN-A,SN-B");

        MaterialReturnRequest req = new MaterialReturnRequest();
        MaterialReturnRequest.Line line = new MaterialReturnRequest.Line();
        line.setIssueLineId(linesOf(issued.getHeader().getId()).get(0).getId());
        line.setQty(BigDecimal.ONE);
        line.setSerialNos("SN-Z");
        req.setLines(List.of(line));

        var ex = assertThrows(BusinessException.class,
                () -> returnService.post(issued.getHeader().getId(), req));
        assertEquals(30046, ex.getCode());
        assertTrue(ex.getMessage().contains("SN-Z"), ex.getMessage());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM wo_material_return_line", Integer.class));
    }

    @Test
    @DisplayName("退过的号不能再退 → 30046（已退的号已回 ERP，再退等于重复入库）")
    void returnAlreadyReturnedSerialRejected() {
        MaterialIssueDetail issued = issuedSerialOrder(2, "SN-A,SN-B");
        Long issueLineId = linesOf(issued.getHeader().getId()).get(0).getId();

        MaterialReturnRequest first = new MaterialReturnRequest();
        MaterialReturnRequest.Line l1 = new MaterialReturnRequest.Line();
        l1.setIssueLineId(issueLineId);
        l1.setQty(BigDecimal.ONE);
        l1.setSerialNos("SN-A");
        first.setLines(List.of(l1));
        returnService.post(issued.getHeader().getId(), first);

        MaterialReturnRequest second = new MaterialReturnRequest();
        MaterialReturnRequest.Line l2 = new MaterialReturnRequest.Line();
        l2.setIssueLineId(issueLineId);
        l2.setQty(BigDecimal.ONE);
        l2.setSerialNos("SN-A");
        second.setLines(List.of(l2));

        var ex = assertThrows(BusinessException.class,
                () -> returnService.post(issued.getHeader().getId(), second));
        assertEquals(30046, ex.getCode());
    }

    @Test
    @DisplayName("序列号报废：行带号、本地批次账不动（料已在发料时扣过）")
    void scrapBySerial() {
        MaterialIssueDetail issued = issuedSerialOrder(2, "SN-A,SN-B");

        MaterialScrapRequest req = new MaterialScrapRequest();
        MaterialScrapRequest.Line line = new MaterialScrapRequest.Line();
        line.setIssueLineId(linesOf(issued.getHeader().getId()).get(0).getId());
        line.setQty(BigDecimal.ONE);
        line.setSerialNos("SN-B");
        line.setReason("MATERIAL_DEFECT");
        req.setLines(List.of(line));
        scrapService.post(issued.getHeader().getId(), req);

        assertEquals("SN-B", jdbc.queryForObject(
                "SELECT serial_nos FROM wo_material_scrap_line ORDER BY id DESC LIMIT 1", String.class));
        assertEquals(0, batchCount(SERIAL_COMP), "报废不能凭空多出本地批次行");
        assertEquals(0, new BigDecimal("1").compareTo(linesOf(issued.getHeader().getId()).get(0).getScrappedQty()));
    }

    @Test
    @DisplayName("同一张报废单里一号报两次 → 30045（跨行也算重复）")
    void scrapSameSerialTwiceRejected() {
        MaterialIssueDetail issued = issuedSerialOrder(2, "SN-A,SN-B");
        Long issueLineId = linesOf(issued.getHeader().getId()).get(0).getId();

        MaterialScrapRequest req = new MaterialScrapRequest();
        MaterialScrapRequest.Line l1 = new MaterialScrapRequest.Line();
        l1.setIssueLineId(issueLineId);
        l1.setQty(BigDecimal.ONE);
        l1.setSerialNos("SN-A");
        MaterialScrapRequest.Line l2 = new MaterialScrapRequest.Line();
        l2.setIssueLineId(issueLineId);
        l2.setQty(BigDecimal.ONE);
        l2.setSerialNos("SN-A");
        req.setLines(List.of(l1, l2));

        var ex = assertThrows(BusinessException.class,
                () -> scrapService.post(issued.getHeader().getId(), req));
        assertEquals(30045, ex.getCode());
    }

    // ---------------------------------------------------------------- ③ 倒冲 / 齐套

    @Test
    @DisplayName("SERIAL 物料倒冲 → 30047，文案指向「手工发料并选号」")
    void backflushSerialRejected() {
        WorkOrder order = draftWorkOrder(BigDecimal.TEN);
        MaterialIssueCreateRequest req = request(order.getId(), line(SERIAL_COMP, "S-900", "1", null));

        var ex = assertThrows(BusinessException.class, () -> issueService.issueBackflush(req));
        assertEquals(30047, ex.getCode());
        assertTrue(ex.getMessage().contains("选号"), ex.getMessage());
    }

    @Test
    @DisplayName("齐套检查：SERIAL 物料 serialManaged=true、不判缺料、提示见 ERP")
    void shortageMarksSerialManaged() {
        WorkOrder order = draftWorkOrder(BigDecimal.TEN);
        publishBom();

        ShortageCheck check = shortageCheckService.check(order.getId());
        ShortageLine serialLine = check.getLines().stream()
                .filter(l -> SERIAL_COMP.equals(l.getMaterialId()))
                .findFirst().orElseThrow();

        assertTrue(Boolean.TRUE.equals(serialLine.getSerialManaged()));
        assertNull(serialLine.getShortage(), "MES 没有序列号库存，不能给出件级缺口");
        assertNotNull(serialLine.getHint());
        assertTrue(serialLine.getHint().contains("ERP"), serialLine.getHint());
        assertTrue(Boolean.TRUE.equals(check.getReady()), "序列号物料不参与「是否齐套」判定（卡片式提示，不拦线）");
    }

    // ---------------------------------------------------------------- ④ 追溯

    @Test
    @DisplayName("追溯按工单：领用料号 + 报工成品号 + 缺口都算得出来")
    void traceByWorkOrder() {
        MaterialIssueDetail issued = issuedSerialOrder(2, "SN-A,SN-B");
        String docNo = issued.getHeader().getWorkOrderDocNo();
        jdbc.update("UPDATE wo_order SET produced_qty = 2 WHERE doc_no = ?", docNo);
        reportSerial(docNo, PRODUCT, "P-900", "P-SN-1");
        reportSerial(docNo, PRODUCT, "P-900", "P-SN-2");

        WorkOrderSerialTrace trace = serialTraceService.byWorkOrder(docNo);

        assertEquals(2, trace.getSerialCount());
        assertEquals(0, BigDecimal.ZERO.compareTo(trace.getSerialGap()), "2 件 2 号，无缺口");
        assertEquals(1, trace.getIssueSerials().size(), "只有一行领料明细带号");
        assertEquals(List.of("SN-A", "SN-B"), trace.getIssueSerials().get(0).getSerialNos());
        assertEquals("P-900", trace.getProductMaterialCode());
        assertNotNull(trace.getErpTraceHint());
    }

    @Test
    @DisplayName("追溯按号：成品号能查到同工单的兄弟号与用料号；料号能查到被哪张单领走")
    void traceBySerialBothEnds() {
        MaterialIssueDetail issued = issuedSerialOrder(2, "SN-A,SN-B");
        String docNo = issued.getHeader().getWorkOrderDocNo();
        jdbc.update("UPDATE wo_order SET produced_qty = 2 WHERE doc_no = ?", docNo);
        reportSerial(docNo, PRODUCT, "P-900", "P-SN-1");
        reportSerial(docNo, PRODUCT, "P-900", "P-SN-2");

        SerialTraceView product = serialTraceService.bySerial("P-SN-1");
        assertEquals(docNo, product.getProducedByWorkOrderNo());
        assertEquals(List.of("P-SN-2"), product.getSiblingSerials());
        assertEquals(List.of("SN-A", "SN-B"), product.getPeerComponentSerials());

        SerialTraceView component = serialTraceService.bySerial("SN-A");
        assertEquals(issued.getHeader().getDocNo(), component.getIssuedByDocNo());
        assertNull(component.getProducedByWorkOrderNo(), "料号不是 MES 的产出，不该有报工记录");
    }

    @Test
    @DisplayName("追溯按不存在的号 → 10004，文案提示去 ERP 查件级链路")
    void traceUnknownSerialRejected() {
        var ex = assertThrows(BusinessException.class, () -> serialTraceService.bySerial("NOT-EXIST"));
        assertEquals(10004, ex.getCode());
        assertTrue(ex.getMessage().contains("ERP"), ex.getMessage());
    }

    // ---------------------------------------------------------------- 辅助

    private WorkOrder draftWorkOrder(BigDecimal planQty) {
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(PRODUCT);
        order.setRoutingId(ROUTING);
        order.setPlanQty(planQty);
        return workOrderService.create(order);
    }

    /** 发一张 SERIAL 物料的领料单并确认发料（不回滚，供退料/报废用） */
    private MaterialIssueDetail issuedSerialOrder(int qty, String serialNos) {
        WorkOrder order = draftWorkOrder(BigDecimal.TEN);
        MaterialIssueDetail detail = issueService.create(request(order.getId(),
                line(SERIAL_COMP, "S-900", String.valueOf(qty), serialNos)));
        issueService.issue(detail.getHeader().getId());
        return detail;
    }

    private MaterialIssueCreateRequest request(Long workOrderId, MaterialIssueLineRequest... lines) {
        MaterialIssueCreateRequest req = new MaterialIssueCreateRequest();
        req.setWorkOrderId(workOrderId);
        req.setLines(new ArrayList<>(List.of(lines)));
        return req;
    }

    private MaterialIssueLineRequest line(Long materialId, String code, String qty, String serialNos) {
        MaterialIssueLineRequest line = new MaterialIssueLineRequest();
        line.setMaterialId(materialId);
        line.setMaterialCode(code);
        line.setIssueQty(qty == null ? null : new BigDecimal(qty));
        line.setSerialNos(serialNos);
        return line;
    }

    private List<MaterialIssueLine> linesOf(Long issueId) {
        return jdbc.query("SELECT * FROM wo_material_issue_line WHERE issue_id = ? ORDER BY line_no",
                (rs, i) -> {
                    MaterialIssueLine l = new MaterialIssueLine();
                    l.setId(rs.getLong("id"));
                    l.setIssueId(rs.getLong("issue_id"));
                    l.setLineNo(rs.getInt("line_no"));
                    l.setMaterialId(rs.getLong("material_id"));
                    l.setMaterialCode(rs.getString("material_code"));
                    BigDecimal qty = rs.getBigDecimal("issue_qty");
                    l.setIssueQty(qty);
                    l.setReturnedQty(rs.getBigDecimal("returned_qty"));
                    l.setScrappedQty(rs.getBigDecimal("scrapped_qty"));
                    l.setSerialNos(rs.getString("serial_nos"));
                    long batch = rs.getLong("batch_id");
                    l.setBatchId(rs.wasNull() ? null : batch);
                    return l;
                }, issueId);
    }

    private int batchCount(Long materialId) {
        return jdbc.queryForObject("SELECT count(*) FROM tr_batch WHERE material_id = ?", Integer.class, materialId);
    }

    private <T> T lastPayload(String topic, Class<T> type) {
        String raw = jdbc.queryForObject(
                "SELECT payload FROM sys_outbox WHERE topic = ? ORDER BY id DESC LIMIT 1", String.class, topic);
        try {
            return objectMapper.readValue(raw, type);
        } catch (Exception e) {
            throw new IllegalStateException("载荷解析失败", e);
        }
    }

    private com.yichen.mes.execution.entity.OutboxEvent outboxOf(String topic, String payload) {
        com.yichen.mes.execution.entity.OutboxEvent event = new com.yichen.mes.execution.entity.OutboxEvent();
        event.setTopic(topic);
        event.setPayload(payload);
        return event;
    }

    private static int serialSeq = 0;

    private void reportSerial(String workOrderNo, Long erpMaterialId, String materialCode, String serialNo) {
        Long orderId = jdbc.queryForObject("SELECT id FROM wo_order WHERE doc_no = ?", Long.class, workOrderNo);
        jdbc.update("INSERT INTO wo_order_serial (id, tenant_id, work_order_id, work_order_no, material_id, "
                        + "material_code, serial_no, reported_at, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP, 0, FALSE)",
                8_981_000L + (++serialSeq), orderId, workOrderNo, erpMaterialId, materialCode, serialNo);
    }

    private void publishBom() {
        BomCreateRequest req = new BomCreateRequest();
        req.setCode("BOM-P900");
        req.setBomVersion("1.0");
        req.setProductMaterialId(PRODUCT);
        req.setBaseQty(BigDecimal.ONE);
        BomLineRequest serial = new BomLineRequest();
        serial.setComponentMaterialId(SERIAL_COMP);
        serial.setQtyPer(BigDecimal.ONE);
        serial.setLossRate(BigDecimal.ZERO);
        serial.setBackflush(false);
        BomLineRequest lot = new BomLineRequest();
        lot.setComponentMaterialId(LOT_COMP);
        lot.setQtyPer(BigDecimal.ONE);
        lot.setLossRate(BigDecimal.ZERO);
        lot.setBackflush(false);
        req.setItems(List.of(serial, lot));
        Long id = bomService.create(req).getHeader().getId();
        bomService.publish(id);
    }

    private void insertMaterial(Long erpMaterialId, String code, String name, String unit, String tracking) {
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                        + "tracking, version, deleted) VALUES (?, 1, ?, ?, ?, ?, ?, 0, FALSE)",
                erpMaterialId + 1, erpMaterialId, code, name, unit, tracking);
    }

    @TestConfiguration
    static class ErpStub {

        static final List<StockWriteRequest> requests = new ArrayList<>();
        static final Map<Long, BigDecimal> stock = new HashMap<>();

        static void reset() {
            requests.clear();
            stock.clear();
        }

        @Bean
        @Primary
        ErpOpenApiClient stubErpClient(ErpIntegrationProperties properties, ObjectMapper objectMapper) {
            return new ErpOpenApiClient(properties, objectMapper) {
                @Override
                public StockWriteResponse outbound(StockWriteRequest request) {
                    requests.add(request);
                    return response(request);
                }

                @Override
                public StockWriteResponse inbound(StockWriteRequest request) {
                    requests.add(request);
                    return response(request);
                }

                private StockWriteResponse response(StockWriteRequest request) {
                    StockWriteResponse r = new StockWriteResponse();
                    r.setBizNo("STUB-" + requests.size());
                    r.setMaterialId(request.getMaterialId());
                    r.setQuantity(request.getQuantity());
                    r.setCostAmount(BigDecimal.ZERO);
                    r.setUnitCost(BigDecimal.ZERO);
                    r.setIdempotent(false);
                    return r;
                }
            };
        }

        @Bean
        @Primary
        MaterialStockPort stubStockPort() {
            return stock::get;
        }
    }
}
