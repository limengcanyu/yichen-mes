package com.yichen.mes;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.mes.base.entity.Operation;
import com.yichen.mes.base.entity.Routing;
import com.yichen.mes.base.mapper.OperationMapper;
import com.yichen.mes.base.mapper.RoutingMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.ReportRequest;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.OperationTaskService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.trace.dto.BatchCreateRequest;
import com.yichen.mes.trace.dto.ConsumeRequest;
import com.yichen.mes.trace.entity.Batch;
import com.yichen.mes.trace.entity.GenealogyEdge;
import com.yichen.mes.trace.mapper.BatchMapper;
import com.yichen.mes.trace.mapper.GenealogyEdgeMapper;
import com.yichen.mes.trace.service.BatchService;
import com.yichen.mes.trace.service.TraceService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** M3 集成测试：批次状态机、数量不变量、谱系 DAG、正反向追溯、工单完工联动 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TraceFlowTest {

    @Autowired private BatchService batchService;
    @Autowired private TraceService traceService;
    @Autowired private BatchMapper batchMapper;
    @Autowired private GenealogyEdgeMapper edgeMapper;
    @Autowired private WorkOrderService orderService;
    @Autowired private OperationTaskService taskService;
    @Autowired private RoutingMapper routingMapper;
    @Autowired private OperationMapper operationMapper;

    @BeforeEach void setUp() { TenantContext.setTenantId(1L); }
    @AfterEach void tearDown() { TenantContext.clear(); }

    private BatchCreateRequest req(String code, String qty, String type) {
        BatchCreateRequest r = new BatchCreateRequest();
        r.setMaterialCode(code);
        r.setBatchType(type);
        r.setQty(new BigDecimal(qty));
        return r;
    }

    private BusinessException assertBiz(Runnable action, ErrorCode code) {
        BusinessException ex = assertThrows(BusinessException.class, action::run);
        assertEquals(code.getCode(), ex.getCode(), "错误码不符: " + ex.getCode() + " " + ex.getMessage());
        return ex;
    }

    @Test
    @Order(1)
    void batchStateMachineAndQtyInvariant() {
        Batch b = batchService.create(req("RM-TEST", "100", "INCOMING"));
        assertTrue(b.getBatchNo().startsWith("RM-TEST-"), "批次号规则：物料编码-yyyyMMdd-序号");
        assertEquals("AVAILABLE", b.getStatus());
        assertEquals(0, new BigDecimal("100").compareTo(b.getRemainingQty()));

        // AVAILABLE → LOCKED
        batchService.lock(b.getId());
        assertEquals("LOCKED", batchService.getById(b.getId()).getStatus());

        // 消耗 60
        ConsumeRequest consume = new ConsumeRequest();
        consume.setBatchId(b.getId());
        consume.setQty(new BigDecimal("60"));
        GenealogyEdge edge = batchService.consume(consume);
        assertEquals("CONSUME", edge.getEdgeType());
        assertEquals("LOCKED", batchService.getById(b.getId()).getStatus(), "部分消耗后仍 LOCKED");
        assertEquals(0, new BigDecimal("40").compareTo(batchService.getById(b.getId()).getRemainingQty()));

        // 超量消耗被拒
        ConsumeRequest over = new ConsumeRequest();
        over.setBatchId(b.getId());
        over.setQty(new BigDecimal("50"));
        assertBiz(() -> batchService.consume(over), ErrorCode.BATCH_QTY_ERROR);

        // 消耗剩余 40 → CONSUMED
        consume.setQty(new BigDecimal("40"));
        batchService.consume(consume);
        assertEquals("CONSUMED", batchService.getById(b.getId()).getStatus());
        assertEquals(0, new BigDecimal("0").compareTo(batchService.getById(b.getId()).getRemainingQty()));

        // 终态不可再消耗
        assertBiz(() -> batchService.consume(consume), ErrorCode.BATCH_STATUS_ERROR);

        // 非法迁移：CONSUMED → LOCKED
        assertBiz(() -> batchService.lock(b.getId()), ErrorCode.ILLEGAL_TRANSITION);

        // 过期路径
        Batch e = batchService.create(req("EXP-TEST", "10", "INCOMING"));
        batchService.expire(e.getId());
        assertEquals("EXPIRED", batchService.getById(e.getId()).getStatus());
        assertBiz(() -> batchService.lock(e.getId()), ErrorCode.ILLEGAL_TRANSITION);
    }

    @Test
    @Order(2)
    void forwardBackwardTraceAndGraph() {
        // 三层谱系：原料A → 中间B → 成品C
        Batch a = batchService.create(req("RM-A", "100", "INCOMING"));
        Batch b = batchService.create(req("WIP-B", "80", "PRODUCTION"));
        Batch c = batchService.produce("FG-C", new BigDecimal("70"), 999L, List.of(b.getId()));

        // 手工补两条边：A→B、B→C 已由 produce 建（B 是投入，C 是产出）
        GenealogyEdge ab = new GenealogyEdge();
        ab.setInputBatchId(a.getId());
        ab.setOutputBatchId(b.getId());
        ab.setQty(new BigDecimal("100"));
        ab.setEdgeType("TRANSFER");
        ab.setOccurredAt(java.time.LocalDateTime.now());
        edgeMapper.insert(ab);

        // 正向：A → B → C（2 跳）
        List<Map<String, Object>> fwd = traceService.forward(a.getId());
        assertEquals(2, fwd.size(), "A 的下游应找到 B 和 C");
        assertTrue(fwd.stream().anyMatch(m -> m.get("batchId").equals(b.getId())));
        assertTrue(fwd.stream().anyMatch(m -> m.get("batchId").equals(c.getId())));

        // 反向：C → B → A（2 跳）
        List<Map<String, Object>> bwd = traceService.backward(c.getId());
        assertEquals(2, bwd.size(), "C 的上游应找到 B 和 A");

        // 谱系图：nodes=3, edges=2
        Map<String, Object> graph = traceService.graph(c.getId());
        assertEquals(3, ((List<?>) graph.get("nodes")).size());
        assertEquals(2, ((List<?>) graph.get("edges")).size());

        // 追溯不存在的批次 → 404
        assertBiz(() -> traceService.forward(999999L), ErrorCode.BATCH_NOT_FOUND);
    }

    @Test
    @Order(3)
    void workOrderCompletionGeneratesProductBatchAndGenealogy() {
        // 准备：路线 + 1 道工序 + 工单
        Routing r = new Routing();
        r.setCode("RT-M3-" + System.nanoTime());
        r.setName("M3联动路线");
        r.setRouteVersion("1.0");
        r.setStatus("ACTIVE");
        routingMapper.insert(r);
        Operation op = new Operation();
        op.setRoutingId(r.getId());
        op.setSeq(10);
        op.setCode("OP-M3-10");
        op.setName("加工");
        operationMapper.insert(op);

        WorkOrder order = new WorkOrder();
        order.setRoutingId(r.getId());
        order.setPlanQty(new BigDecimal("50"));
        WorkOrder created = orderService.create(order);
        Long oid = created.getId();
        orderService.schedule(oid);
        List<OperationTask> tasks = orderService.release(oid);
        Long tid = tasks.get(0).getId();

        // 投料：创建来料批次并消耗 50（写 CONSUME 边，output 为空）
        Batch raw = batchService.create(req("RM-M3-" + System.nanoTime(), "50", "INCOMING"));
        ConsumeRequest consume = new ConsumeRequest();
        consume.setBatchId(raw.getId());
        consume.setQty(new BigDecimal("50"));
        consume.setWorkOrderId(oid);
        consume.setOperationTaskId(tid);
        batchService.consume(consume);

        // 执行工序
        taskService.dispatch(tid, null, null, null);
        taskService.start(tid);
        ReportRequest rep = new ReportRequest();
        rep.setQualifiedQty(new BigDecimal("50"));
        taskService.report(tid, rep);
        taskService.completeTask(tid);

        // 工单完工 → 监听器创建成品批次 + 闭合谱系
        orderService.complete(oid);

        // 验证成品批次
        List<Batch> products = batchMapper.selectList(Wrappers.<Batch>lambdaQuery()
                .eq(Batch::getWorkOrderId, oid).eq(Batch::getBatchType, "PRODUCT"));
        assertEquals(1, products.size(), "工单完工应生成 1 个成品批次");
        assertEquals(0, new BigDecimal("50").compareTo(products.get(0).getQty()));

        // 验证谱系边闭合：来料批次 → 成品批次
        List<Map<String, Object>> fwd = traceService.forward(raw.getId());
        assertTrue(fwd.stream().anyMatch(m -> m.get("batchId").equals(products.get(0).getId())),
                "来料批次正向追溯应能找到成品批次");

        List<Map<String, Object>> bwd = traceService.backward(products.get(0).getId());
        assertTrue(bwd.stream().anyMatch(m -> m.get("batchId").equals(raw.getId())),
                "成品批次反向追溯应能找到来料批次");
    }
}
