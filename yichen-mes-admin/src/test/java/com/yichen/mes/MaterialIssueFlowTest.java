package com.yichen.mes;

import com.yichen.mes.support.PostgresIntegrationTest;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.plugins.IgnoreStrategy;
import com.baomidou.mybatisplus.core.plugins.InterceptorIgnoreHelper;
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
import com.yichen.mes.execution.dto.MaterialIssueReverseResult;
import com.yichen.mes.execution.entity.MaterialIssue;
import com.yichen.mes.execution.entity.MaterialIssueLine;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.mapper.MaterialIssueLineMapper;
import com.yichen.mes.execution.mapper.MaterialIssueMapper;
import com.yichen.mes.execution.mapper.OutboxEventMapper;
import com.yichen.mes.execution.service.MaterialIssueService;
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

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M7-B 领料发料闭环：草稿 → 发料确认（扣批次 + 谱系 + Outbox）→ ERP 出库由 OutboxDispatchTest 覆盖。
 * 共享 H2 库，用例前清空领料单与 Outbox，保证相互独立。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MaterialIssueFlowTest extends PostgresIntegrationTest {

    private static final Long MATERIAL_A = 8_800_001L;
    private static final Long MATERIAL_B = 8_800_002L;

    @Autowired private MaterialIssueService issueService;
    @Autowired private WorkOrderService orderService;
    @Autowired private BatchService batchService;
    @Autowired private MaterialIssueMapper issueMapper;
    @Autowired private MaterialIssueLineMapper lineMapper;
    @Autowired private OutboxEventMapper outboxMapper;
    @Autowired private RoutingMapper routingMapper;
    @Autowired private OperationMapper operationMapper;
    @Autowired private GenealogyEdgeMapper edgeMapper;
    @Autowired private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().tenantLine(true).build());
        try {
            lineMapper.delete(new LambdaQueryWrapper<>());
            issueMapper.delete(new LambdaQueryWrapper<>());
            outboxMapper.delete(new LambdaQueryWrapper<>());
        } finally {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        }
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("创建草稿：单号 MR+日期+序号，行号递增，状态 DRAFT")
    void createDraft() {
        WorkOrder order = createWorkOrder("100");

        MaterialIssueDetail detail = issueService.create(request(order.getId(),
                line(MATERIAL_A, "10", "8", null),
                line(MATERIAL_B, "5", "5", null)));

        assertTrue(detail.getHeader().getDocNo().matches("^MR\\d{12}$"),
                "单号格式不符: " + detail.getHeader().getDocNo());
        assertEquals("DRAFT", detail.getHeader().getStatus());
        assertEquals(order.getDocNo(), detail.getHeader().getWorkOrderDocNo());
        assertEquals(2, detail.getLines().size());
        assertEquals(1, detail.getLines().get(0).getLineNo());
        assertEquals(2, detail.getLines().get(1).getLineNo());
    }

    @Test
    @DisplayName("发料确认：扣批次写谱系、行回填批次号、写 MATERIAL_ISSUED 事件")
    void issueConsumesBatchAndWritesOutbox() throws Exception {
        WorkOrder order = createWorkOrder("100");
        Batch batch = createBatch(MATERIAL_A, "50");
        MaterialIssueDetail draft = issueService.create(request(order.getId(),
                line(MATERIAL_A, "10", "8", batch.getId())));

        issueService.issue(draft.getHeader().getId());

        Batch reloaded = batchService.getById(batch.getId());
        assertEquals(0, reloaded.getRemainingQty().compareTo(new BigDecimal("42")));
        assertEquals("AVAILABLE", reloaded.getStatus());

        MaterialIssueDetail issued = issueService.detail(draft.getHeader().getId());
        assertEquals("ISSUED", issued.getHeader().getStatus());
        assertNotNull(issued.getHeader().getIssueTime());
        assertEquals(batch.getBatchNo(), issued.getLines().get(0).getBatchNo());
        assertEquals("ISSUED", issued.getLines().get(0).getStatus());

        OutboxEvent event = singleOutbox();
        assertEquals("MATERIAL_ISSUED", event.getTopic());
        assertEquals("NEW", event.getSendStatus());
        assertEquals(issued.getHeader().getDocNo(), event.getDocNo(),
                "事件要带业务单号，M106 对账靠它与 ERP 流水 biz_no 关联");
        JsonNode payload = objectMapper.readTree(event.getPayload());
        assertEquals(issued.getHeader().getDocNo(), payload.path("issueDocNo").asText());
        assertEquals(order.getDocNo(), payload.path("workOrderDocNo").asText());
        assertEquals(1, payload.path("lines").size());
        assertEquals(8, payload.path("lines").get(0).path("quantity").asInt());
        assertEquals(batch.getBatchNo(), payload.path("lines").get(0).path("batchNo").asText());
    }

    @Test
    @DisplayName("重复发料被状态机拒绝，批次不再扣减")
    void doubleIssueRejected() {
        WorkOrder order = createWorkOrder("100");
        Batch batch = createBatch(MATERIAL_A, "50");
        Long issueId = issueService.create(request(order.getId(),
                line(MATERIAL_A, "10", "8", batch.getId()))).getHeader().getId();
        issueService.issue(issueId);

        assertBiz(() -> issueService.issue(issueId), ErrorCode.MATERIAL_ISSUE_STATUS_ERROR);

        assertEquals(0, batchService.getById(batch.getId()).getRemainingQty()
                .compareTo(new BigDecimal("42")), "重复发料不应二次扣减");
    }

    @Test
    @DisplayName("实发超需求：创建即拒绝 30026")
    void overRequiredRejectedOnCreate() {
        WorkOrder order = createWorkOrder("100");

        assertBiz(() -> issueService.create(request(order.getId(),
                line(MATERIAL_A, "5", "8", null))), ErrorCode.MATERIAL_ISSUE_OVER_REQUIRED);
    }

    @Test
    @DisplayName("跨单累计超需求：第二张单发料被拒，且批次不动")
    void cumulativeOverRequiredRejected() {
        WorkOrder order = createWorkOrder("100");
        Batch batch = createBatch(MATERIAL_A, "50");
        Long firstId = issueService.create(request(order.getId(),
                line(MATERIAL_A, "10", "10", batch.getId()))).getHeader().getId();
        issueService.issue(firstId);

        Long secondId = issueService.create(request(order.getId(),
                line(MATERIAL_A, null, "5", batch.getId()))).getHeader().getId();

        assertBiz(() -> issueService.issue(secondId), ErrorCode.MATERIAL_ISSUE_OVER_REQUIRED);
        assertEquals(0, batchService.getById(batch.getId()).getRemainingQty()
                .compareTo(new BigDecimal("40")), "校验失败的整单应回滚，批次不扣减");
        assertEquals("DRAFT", issueService.detail(secondId).getHeader().getStatus());
    }

    @Test
    @DisplayName("批次与物料不匹配：30027 且整单回滚")
    void batchMaterialMismatch() {
        WorkOrder order = createWorkOrder("100");
        Batch batch = createBatch(MATERIAL_B, "50");
        Long issueId = issueService.create(request(order.getId(),
                line(MATERIAL_A, "10", "8", batch.getId()))).getHeader().getId();

        assertBiz(() -> issueService.issue(issueId), ErrorCode.MATERIAL_BATCH_MISMATCH);

        assertEquals("DRAFT", issueService.detail(issueId).getHeader().getStatus());
        assertEquals(0, batchService.getById(batch.getId()).getRemainingQty()
                .compareTo(new BigDecimal("50")));
        assertNull(singleOutboxOrNull(), "回滚后不应留下 Outbox 事件");
    }

    @Test
    @DisplayName("无批次行：只写事件，不碰批次台账")
    void lineWithoutBatch() {
        WorkOrder order = createWorkOrder("100");
        Long issueId = issueService.create(request(order.getId(),
                line(MATERIAL_A, "10", "6", null))).getHeader().getId();

        issueService.issue(issueId);

        assertEquals("ISSUED", issueService.detail(issueId).getHeader().getStatus());
        assertNull(issueService.detail(issueId).getLines().get(0).getBatchNo());
        assertNotNull(singleOutboxOrNull());
    }

    @Test
    @DisplayName("编辑仅限草稿，整单覆盖行；取消后不可发料")
    void updateAndCancel() {
        WorkOrder order = createWorkOrder("100");
        Long issueId = issueService.create(request(order.getId(),
                line(MATERIAL_A, "10", "8", null))).getHeader().getId();

        issueService.update(issueId, request(order.getId(),
                line(MATERIAL_A, "10", "3", null), line(MATERIAL_B, "5", "5", null)));
        MaterialIssueDetail updated = issueService.detail(issueId);
        assertEquals(2, updated.getLines().size());
        assertEquals(0, updated.getLines().get(0).getIssueQty().compareTo(new BigDecimal("3")));

        issueService.cancel(issueId);
        assertEquals("CANCELED", issueService.detail(issueId).getHeader().getStatus());
        assertBiz(() -> issueService.issue(issueId), ErrorCode.MATERIAL_ISSUE_STATUS_ERROR);
    }

    // ---------------------------------------------------------------- 辅助

    @Test
    @DisplayName("红冲（发料已过账）：单据与行 REVERSED、批次回补、写 RETURN 谱系与 MATERIAL_RETURNED 事件")
    void reverseAfterIssuedSyncedWritesOutbox() throws Exception {
        WorkOrder order = createWorkOrder("100");
        Batch batch = createBatch(MATERIAL_A, "50");
        Long issueId = issueService.create(request(order.getId(),
                line(MATERIAL_A, "10", "8", batch.getId()))).getHeader().getId();
        issueService.issue(issueId);
        // M122 判据：只有发料事件 SENT 过（ERP 已记账）才走老口径推反向入库
        markIssuedSent(issueService.detail(issueId).getHeader().getDocNo());
        assertEquals(0, batchService.getById(batch.getId()).getRemainingQty()
                .compareTo(new BigDecimal("42")));

        MaterialIssueReverseResult reverseResult = issueService.reverse(issueId);
        assertTrue(reverseResult.isErpNotified(), "发料已过账，红冲必须通知 ERP");

        MaterialIssueDetail reversed = issueService.detail(issueId);
        assertEquals("REVERSED", reversed.getHeader().getStatus());
        assertNotNull(reversed.getHeader().getReverseTime(), "红冲时间应落库");
        // 红冲人依赖登录态（SecurityUtils），测试线程无认证用户为 null，真机验收覆盖
        assertEquals("REVERSED", reversed.getLines().get(0).getStatus());

        Batch reloaded = batchService.getById(batch.getId());
        assertEquals(0, reloaded.getRemainingQty().compareTo(new BigDecimal("50")), "批次数量应复原");
        assertEquals("AVAILABLE", reloaded.getStatus());

        List<GenealogyEdge> returns = edgeMapper.selectList(new LambdaQueryWrapper<GenealogyEdge>()
                .eq(GenealogyEdge::getEdgeType, "RETURN").eq(GenealogyEdge::getInputBatchId, batch.getId()));
        assertEquals(1, returns.size(), "应有一条 RETURN 谱系边");
        assertEquals(0, returns.get(0).getQty().compareTo(new BigDecimal("8")));

        OutboxEvent event = outboxByTopic("MATERIAL_RETURNED");
        assertEquals("NEW", event.getSendStatus());
        assertEquals(reversed.getHeader().getDocNo(), event.getDocNo(),
                "红冲事件同样要带单号（对账按 doc_no 找回冲行）");
        JsonNode payload = objectMapper.readTree(event.getPayload());
        assertEquals(reversed.getHeader().getDocNo(), payload.path("issueDocNo").asText());
        assertEquals(reversed.getHeader().getDocNo(), payload.path("sourceIssueDocNo").asText(),
                "红冲时被冲的就是本单，成本按本单原出库价回冲");
        assertEquals(1, payload.path("lines").size());
        assertEquals(8, payload.path("lines").get(0).path("quantity").asInt());
        assertEquals(batch.getBatchNo(), payload.path("lines").get(0).path("batchNo").asText());

        // 红冲后不可再发料
        assertBiz(() -> issueService.issue(issueId), ErrorCode.MATERIAL_ISSUE_STATUS_ERROR);
        assertBiz(() -> issueService.reverse(issueId), ErrorCode.MATERIAL_ISSUE_STATUS_ERROR);
        assertEquals(0, batchService.getById(batch.getId()).getRemainingQty()
                .compareTo(new BigDecimal("50")), "重复红冲不应二次回补");
    }

    @Test
    @DisplayName("红冲（发料未过账）：只做本地红冲，不写 MATERIAL_RETURNED（M122）")
    void reverseUnsyncedIssueStaysLocal() {
        WorkOrder order = createWorkOrder("100");
        Batch batch = createBatch(MATERIAL_A, "50");
        Long issueId = issueService.create(request(order.getId(),
                line(MATERIAL_A, "10", "8", batch.getId()))).getHeader().getId();
        issueService.issue(issueId);
        // 事件停在 NEW（ERP 不知道这张单发过料）

        MaterialIssueReverseResult result = issueService.reverse(issueId);

        assertFalse(result.isErpNotified(), "发料未过账时不通知 ERP");
        assertEquals("REVERSED", issueService.detail(issueId).getHeader().getStatus());
        assertNull(outboxByTopicOrNull("MATERIAL_RETURNED"),
                "不推反向入库：否则 ERP 会退回一笔它从没收到过的料");
        assertEquals(0, batchService.getById(batch.getId()).getRemainingQty()
                .compareTo(new BigDecimal("50")), "本地红冲仍要回补批次");
    }

    @Test
    @DisplayName("红冲已发空批次：CONSUMED 回到 AVAILABLE，数量复原可再投料")
    void reverseConsumedBatchBackToAvailable() {
        WorkOrder order = createWorkOrder("100");
        Batch batch = createBatch(MATERIAL_A, "8");
        Long issueId = issueService.create(request(order.getId(),
                line(MATERIAL_A, "10", "8", batch.getId()))).getHeader().getId();
        issueService.issue(issueId);

        Batch consumed = batchService.getById(batch.getId());
        assertEquals("CONSUMED", consumed.getStatus());
        assertEquals(0, consumed.getRemainingQty().compareTo(BigDecimal.ZERO));

        issueService.reverse(issueId);

        Batch restored = batchService.getById(batch.getId());
        assertEquals("AVAILABLE", restored.getStatus(), "发空的批次红冲后必须回到可用态");
        assertEquals(0, restored.getRemainingQty().compareTo(new BigDecimal("8")));
    }

    @Test
    @DisplayName("草稿红冲被拒，批次与单据均不变")
    void reverseDraftRejected() {
        WorkOrder order = createWorkOrder("100");
        Batch batch = createBatch(MATERIAL_A, "50");
        Long issueId = issueService.create(request(order.getId(),
                line(MATERIAL_A, "10", "8", batch.getId()))).getHeader().getId();

        assertBiz(() -> issueService.reverse(issueId), ErrorCode.MATERIAL_ISSUE_STATUS_ERROR);

        assertEquals("DRAFT", issueService.detail(issueId).getHeader().getStatus());
        assertEquals(0, batchService.getById(batch.getId()).getRemainingQty()
                .compareTo(new BigDecimal("50")));
        assertNull(outboxByTopicOrNull("MATERIAL_RETURNED"));
    }

    private BusinessException assertBiz(Runnable action, ErrorCode code) {
        BusinessException ex = assertThrows(BusinessException.class, action::run);
        assertEquals(code.getCode(), ex.getCode(), "错误码不符: " + ex.getCode() + " " + ex.getMessage());
        return ex;
    }

    /** M122：把某张领料单的发料事件置为 SENT，模拟 ERP 已记账（判据只看这一条） */
    private void markIssuedSent(String docNo) {
        InterceptorIgnoreHelper.handle(IgnoreStrategy.builder().tenantLine(true).build());
        try {
            OutboxEvent issued = outboxMapper.selectOne(new LambdaQueryWrapper<OutboxEvent>()
                    .eq(OutboxEvent::getDocNo, docNo).eq(OutboxEvent::getTopic, "MATERIAL_ISSUED"));
            assertNotNull(issued, "找不到 " + docNo + " 的发料事件");
            issued.setSendStatus("SENT");
            outboxMapper.updateById(issued);
        } finally {
            InterceptorIgnoreHelper.clearIgnoreStrategy();
        }
    }

    private WorkOrder createWorkOrder(String planQty) {
        Routing routing = new Routing();
        routing.setCode("RT-MR-" + System.nanoTime());
        routing.setName("领料测试路线");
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
        order.setPlanQty(new BigDecimal(planQty));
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

    private MaterialIssueLineRequest line(Long materialId, String requiredQty, String issueQty, Long batchId) {
        MaterialIssueLineRequest line = new MaterialIssueLineRequest();
        line.setMaterialId(materialId);
        line.setMaterialCode("M" + materialId);
        line.setRequiredQty(requiredQty == null ? null : new BigDecimal(requiredQty));
        line.setIssueQty(new BigDecimal(issueQty));
        line.setBatchId(batchId);
        return line;
    }

    private MaterialIssueCreateRequest request(Long workOrderId, MaterialIssueLineRequest... lines) {
        MaterialIssueCreateRequest request = new MaterialIssueCreateRequest();
        request.setWorkOrderId(workOrderId);
        request.setLines(List.of(lines));
        return request;
    }

    private OutboxEvent singleOutbox() {
        List<OutboxEvent> events = outboxMapper.selectList(new LambdaQueryWrapper<>());
        assertEquals(1, events.size(), "应恰好一条 Outbox 事件");
        return events.get(0);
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

    private OutboxEvent singleOutboxOrNull() {
        List<OutboxEvent> events = outboxMapper.selectList(new LambdaQueryWrapper<>());
        return events.isEmpty() ? null : events.get(0);
    }
}
