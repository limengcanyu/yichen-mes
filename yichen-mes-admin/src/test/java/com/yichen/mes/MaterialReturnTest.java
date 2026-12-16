package com.yichen.mes;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.mes.base.entity.Operation;
import com.yichen.mes.base.entity.Routing;
import com.yichen.mes.base.mapper.OperationMapper;
import com.yichen.mes.base.mapper.RoutingMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.MaterialIssueCreateRequest;
import com.yichen.mes.execution.dto.MaterialIssueDetail;
import com.yichen.mes.execution.dto.MaterialIssueLineRequest;
import com.yichen.mes.execution.dto.MaterialReturnDetail;
import com.yichen.mes.execution.dto.MaterialReturnRequest;
import com.yichen.mes.execution.entity.MaterialIssueLine;
import com.yichen.mes.execution.entity.MaterialReturn;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.MaterialIssueLineMapper;
import com.yichen.mes.execution.mapper.MaterialIssueMapper;
import com.yichen.mes.execution.mapper.MaterialReturnLineMapper;
import com.yichen.mes.execution.mapper.MaterialReturnMapper;
import com.yichen.mes.execution.mapper.OutboxEventMapper;
import com.yichen.mes.execution.service.MaterialIssueService;
import com.yichen.mes.execution.service.MaterialReturnService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.trace.dto.BatchCreateRequest;
import com.yichen.mes.trace.entity.Batch;
import com.yichen.mes.trace.entity.GenealogyEdge;
import com.yichen.mes.trace.mapper.GenealogyEdgeMapper;
import com.yichen.mes.trace.service.BatchService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M7-D 补全：部分退料（按行退）。与整单红冲互斥，退料回补原批次并推 ERP 入库。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MaterialReturnTest {

    private static final Long MATERIAL_A = 8_810_001L;
    private static final Long MATERIAL_B = 8_810_002L;

    @Autowired private MaterialIssueService issueService;
    @Autowired private MaterialReturnService returnService;
    @Autowired private WorkOrderService orderService;
    @Autowired private BatchService batchService;
    @Autowired private MaterialIssueMapper issueMapper;
    @Autowired private MaterialIssueLineMapper issueLineMapper;
    @Autowired private MaterialReturnMapper returnMapper;
    @Autowired private MaterialReturnLineMapper returnLineMapper;
    @Autowired private OutboxEventMapper outboxMapper;
    @Autowired private RoutingMapper routingMapper;
    @Autowired private OperationMapper operationMapper;
    @Autowired private GenealogyEdgeMapper edgeMapper;
    @Autowired private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        returnLineMapper.delete(new LambdaQueryWrapper<>());
        returnMapper.delete(new LambdaQueryWrapper<>());
        issueLineMapper.delete(new LambdaQueryWrapper<>());
        issueMapper.delete(new LambdaQueryWrapper<>());
        outboxMapper.delete(new LambdaQueryWrapper<>());
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("部分退：退 3/8，行记 PARTIAL_RETURNED，批次回补，Outbox 用退料单号")
    void partialReturnRestoresBatch() throws Exception {
        Long issueId = issuedWithBatch(MATERIAL_A, "8", "50");
        Long lineId = issueService.detail(issueId).getLines().get(0).getId();
        Long batchId = issueService.detail(issueId).getLines().get(0).getBatchId();
        assertEquals(0, batchService.getById(batchId).getRemainingQty().compareTo(new BigDecimal("42")));

        MaterialReturnDetail detail = returnService.post(issueId, request(issueLine(lineId, "3")));

        assertTrue(detail.getHeader().getDocNo().matches("^RT\\d{12}$"),
                "单号格式不符: " + detail.getHeader().getDocNo());
        assertEquals("RETURNED", detail.getHeader().getStatus());
        assertEquals(1, detail.getLines().size());
        assertEquals(0, detail.getLines().get(0).getQty().compareTo(new BigDecimal("3")));

        MaterialIssueLine line = issueLineMapper.selectById(lineId);
        assertEquals(0, line.getReturnedQty().compareTo(new BigDecimal("3")));
        assertEquals("PARTIAL_RETURNED", line.getStatus());
        assertEquals("ISSUED", issueService.detail(issueId).getHeader().getStatus(), "单头不因部分退变红冲");

        Batch batch = batchService.getById(batchId);
        assertEquals(0, batch.getRemainingQty().compareTo(new BigDecimal("45")));
        assertEquals("AVAILABLE", batch.getStatus());

        List<GenealogyEdge> edges = edgeMapper.selectList(new LambdaQueryWrapper<GenealogyEdge>()
                .eq(GenealogyEdge::getEdgeType, "RETURN").eq(GenealogyEdge::getInputBatchId, batchId));
        assertEquals(1, edges.size(), "应有一条 RETURN 谱系边");
        assertEquals(0, edges.get(0).getQty().compareTo(new BigDecimal("3")));

        OutboxEvent event = outboxByTopic("MATERIAL_RETURNED");
        JsonNode payload = objectMapper.readTree(event.getPayload());
        assertEquals(detail.getHeader().getDocNo(), payload.path("issueDocNo").asText(),
                "ERP 幂等键要按退料单号走，避免和整单红冲撞键");
        assertEquals(detail.getHeader().getIssueDocNo(), payload.path("sourceIssueDocNo").asText(),
                "成本回冲要带被退领料单号，ERP 才能按原发料价入账");
        assertEquals(3, payload.path("lines").get(0).path("quantity").asInt());
        assertEquals(batch.getBatchNo(), payload.path("lines").get(0).path("batchNo").asText());
    }

    @Test
    @DisplayName("超退被拒 30034，批次与退料计数都不变")
    void overReturnRejected() {
        Long issueId = issuedWithBatch(MATERIAL_A, "8", "50");
        Long lineId = issueService.detail(issueId).getLines().get(0).getId();
        Long batchId = issueService.detail(issueId).getLines().get(0).getBatchId();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> returnService.post(issueId, request(issueLine(lineId, "9"))));
        assertEquals(ErrorCode.MATERIAL_RETURN_EXCEEDED.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("可退 8"), ex.getMessage());

        assertEquals(0, returnMapper.selectCount(new LambdaQueryWrapper<>()));
        assertEquals(0, batchService.getById(batchId).getRemainingQty().compareTo(new BigDecimal("42")));
        MaterialIssueLine line = issueLineMapper.selectById(lineId);
        assertTrue(line.getReturnedQty() == null || line.getReturnedQty().compareTo(BigDecimal.ZERO) == 0);
        assertNull(outboxByTopicOrNull("MATERIAL_RETURNED"));
    }

    @Test
    @DisplayName("退满后行 RETURNED，再退 1 被拒")
    void fullReturnThenReject() {
        Long issueId = issuedWithBatch(MATERIAL_A, "8", "50");
        Long lineId = issueService.detail(issueId).getLines().get(0).getId();

        returnService.post(issueId, request(issueLine(lineId, "8")));
        MaterialIssueLine line = issueLineMapper.selectById(lineId);
        assertEquals("RETURNED", line.getStatus());
        assertEquals(0, line.getReturnedQty().compareTo(new BigDecimal("8")));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> returnService.post(issueId, request(issueLine(lineId, "1"))));
        assertEquals(ErrorCode.MATERIAL_RETURN_EXCEEDED.getCode(), ex.getCode());
        assertEquals(1, returnMapper.selectCount(new LambdaQueryWrapper<>()));
    }

    @Test
    @DisplayName("拿别单的行退料被拒，不落任何数据")
    void foreignLineRejected() {
        Long issueA = issuedWithBatch(MATERIAL_A, "8", "50");
        Long issueB = issuedWithBatch(MATERIAL_B, "5", "20");
        Long lineOfB = issueService.detail(issueB).getLines().get(0).getId();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> returnService.post(issueA, request(issueLine(lineOfB, "1"))));
        assertEquals(ErrorCode.MATERIAL_RETURN_EXCEEDED.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("不属于领料单"), ex.getMessage());
        assertEquals(0, returnMapper.selectCount(new LambdaQueryWrapper<>()));
        assertEquals(0, returnLineMapper.selectCount(new LambdaQueryWrapper<>()));
    }

    @Test
    @DisplayName("已有退料时整单红冲被拒 30035，库存不二次回补")
    void reverseRejectedAfterReturn() {
        Long issueId = issuedWithBatch(MATERIAL_A, "8", "50");
        MaterialIssueDetail issued = issueService.detail(issueId);
        Long lineId = issued.getLines().get(0).getId();
        Long batchId = issued.getLines().get(0).getBatchId();
        returnService.post(issueId, request(issueLine(lineId, "3")));
        assertEquals(0, batchService.getById(batchId).getRemainingQty().compareTo(new BigDecimal("45")));

        BusinessException ex = assertThrows(BusinessException.class, () -> issueService.reverse(issueId));
        assertEquals(ErrorCode.MATERIAL_RETURN_CONFLICT.getCode(), ex.getCode());
        assertEquals("ISSUED", issueService.detail(issueId).getHeader().getStatus());
        assertEquals(0, batchService.getById(batchId).getRemainingQty().compareTo(new BigDecimal("45")),
                "红冲被拒后批次不应该再被回补");
    }

    // ---------------------------------------------------------------- 辅助

    private Long issuedWithBatch(Long materialId, String issueQty, String batchQty) {
        WorkOrder order = createWorkOrder();
        Batch batch = createBatch(materialId, batchQty);
        MaterialIssueLineRequest line = new MaterialIssueLineRequest();
        line.setMaterialId(materialId);
        line.setMaterialCode("M" + materialId);
        line.setIssueQty(new BigDecimal(issueQty));
        line.setBatchId(batch.getId());
        MaterialIssueCreateRequest request = new MaterialIssueCreateRequest();
        request.setWorkOrderId(order.getId());
        request.setLines(List.of(line));
        Long issueId = issueService.create(request).getHeader().getId();
        issueService.issue(issueId);
        return issueId;
    }

    private MaterialReturnRequest request(MaterialReturnRequest.Line... lines) {
        MaterialReturnRequest request = new MaterialReturnRequest();
        request.setRemark("测试退料");
        request.setLines(List.of(lines));
        return request;
    }

    private MaterialReturnRequest.Line issueLine(Long issueLineId, String qty) {
        MaterialReturnRequest.Line line = new MaterialReturnRequest.Line();
        line.setIssueLineId(issueLineId);
        line.setQty(new BigDecimal(qty));
        return line;
    }

    private WorkOrder createWorkOrder() {
        Routing routing = new Routing();
        routing.setCode("RT-RET-" + System.nanoTime());
        routing.setName("退料测试路线");
        routing.setRouteVersion("1.0");
        routing.setStatus("ACTIVE");
        routingMapper.insert(routing);
        Operation op = new Operation();
        op.setRoutingId(routing.getId());
        op.setSeq(10);
        op.setCode("OP10");
        op.setName("工序10");
        op.setIsKeyOperation(false);
        op.setInspectionRequired(false);
        operationMapper.insert(op);

        WorkOrder order = new WorkOrder();
        order.setRoutingId(routing.getId());
        order.setPlanQty(new BigDecimal("100"));
        order.setProductMaterialId(MATERIAL_A);
        return orderService.create(order);
    }

    private Batch createBatch(Long materialId, String qty) {
        BatchCreateRequest request = new BatchCreateRequest();
        request.setMaterialId(materialId);
        request.setMaterialCode("M" + materialId + "-" + System.nanoTime());
        request.setBatchType("INCOMING");
        request.setQty(new BigDecimal(qty));
        return batchService.create(request);
    }

    private OutboxEvent outboxByTopic(String topic) {
        OutboxEvent event = outboxByTopicOrNull(topic);
        assertNotNull(event, "应存在主题 " + topic + " 的 Outbox 事件");
        return event;
    }

    private OutboxEvent outboxByTopicOrNull(String topic) {
        List<OutboxEvent> events = outboxMapper.selectList(new LambdaQueryWrapper<OutboxEvent>()
                .eq(OutboxEvent::getTopic, topic));
        assertTrue(events.size() <= 1, "主题 " + topic + " 应至多一条事件");
        return events.isEmpty() ? null : events.get(0);
    }
}
