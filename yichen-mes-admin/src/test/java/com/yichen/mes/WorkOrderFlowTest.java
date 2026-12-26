package com.yichen.mes;

import com.yichen.mes.support.PostgresIntegrationTest;
import com.yichen.mes.base.entity.Operation;
import com.yichen.mes.base.entity.Routing;
import com.yichen.mes.base.mapper.OperationMapper;
import com.yichen.mes.base.mapper.RoutingMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.ReportRequest;
import com.yichen.mes.execution.entity.ExceptionEvent;
import com.yichen.mes.execution.entity.OperationTask;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.mes.execution.entity.OutboxEvent;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.entity.WorkReport;
import com.yichen.mes.execution.mapper.OutboxEventMapper;
import com.yichen.mes.execution.service.ExceptionEventService;
import com.yichen.mes.execution.service.OperationTaskService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.framework.config.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M2 集成测试：工单执行闭环全流程 + 状态机与数量守卫负例。
 * 主流程：创建→排程→下达→派工→开工→报工→工序完工（数量级联）→工单完工→Outbox→关闭。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WorkOrderFlowTest extends PostgresIntegrationTest {

    @Autowired private WorkOrderService orderService;
    @Autowired private OperationTaskService taskService;
    @Autowired private ExceptionEventService exceptionService;
    @Autowired private RoutingMapper routingMapper;
    @Autowired private OperationMapper operationMapper;
    @Autowired private OutboxEventMapper outboxMapper;

    @BeforeEach
    void setUpTenant() {
        TenantContext.setTenantId(1L);
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    /** 建一条 ACTIVE 工艺路线，seq 由参数给定（10, 20, 30…） */
    private Long createRouting(int... seqs) {
        Routing r = new Routing();
        r.setCode("RT-M2-" + System.nanoTime());
        r.setName("M2测试路线");
        r.setRouteVersion("1.0");
        r.setStatus("ACTIVE");
        routingMapper.insert(r);
        for (int seq : seqs) {
            Operation op = new Operation();
            op.setRoutingId(r.getId());
            op.setSeq(seq);
            op.setCode("OP" + seq);
            op.setName("工序" + seq);
            op.setIsKeyOperation(false);
            op.setInspectionRequired(false);
            operationMapper.insert(op);
        }
        return r.getId();
    }

    private BusinessException assertBiz(Runnable action, ErrorCode code) {
        BusinessException ex = assertThrows(BusinessException.class, action::run);
        assertEquals(code.getCode(), ex.getCode(),
                "错误码不符: " + ex.getCode() + " " + ex.getMessage());
        return ex;
    }

    private ReportRequest report(String qualified, String scrap, String clientRef) {
        ReportRequest req = new ReportRequest();
        req.setQualifiedQty(new BigDecimal(qualified));
        req.setScrapQty(scrap == null ? null : new BigDecimal(scrap));
        req.setClientRef(clientRef);
        return req;
    }

    private OperationTask task(List<OperationTask> tasks, int index) {
        return tasks.get(index);
    }

    @Test
    @Order(1)
    void fullExecutionLoop() {
        Long routingId = createRouting(10, 20, 30);

        WorkOrder order = new WorkOrder();
        order.setRoutingId(routingId);
        order.setPlanQty(new BigDecimal("100"));
        order.setProductBatchNo("LOT-M2-001");
        order.setSourceOrderNo("MO-TEST-001");
        WorkOrder created = orderService.create(order);
        assertEquals("CREATED", created.getStatus());
        assertTrue(created.getDocNo().startsWith("WO"), "工单号规则 WOyyyyMMddNNNN");

        Long id = created.getId();

        // 负例：CREATED 不能直接完工
        assertBiz(() -> orderService.complete(id), ErrorCode.ILLEGAL_TRANSITION);

        orderService.schedule(id);
        assertEquals("SCHEDULED", orderService.getById(id).getStatus());

        List<OperationTask> tasks = orderService.release(id);
        assertEquals(3, tasks.size());
        assertEquals("PENDING", tasks.get(0).getStatus());
        assertEquals(0, new BigDecimal("100").compareTo(tasks.get(0).getPlanQty()));

        Long t1 = task(tasks, 0).getId();
        Long t2 = task(tasks, 1).getId();
        Long t3 = task(tasks, 2).getId();

        // 负例：前序未完成不可派工 T2
        assertBiz(() -> taskService.dispatch(t2, null, null, null), ErrorCode.OPERATION_SEQ_ERROR);
        // 负例：PENDING 不可直接开工
        assertBiz(() -> taskService.start(t1), ErrorCode.ILLEGAL_TRANSITION);

        taskService.dispatch(t1, null, null, null);
        taskService.start(t1);
        assertEquals("IN_PROGRESS", orderService.getById(id).getStatus(),
                "首工序开工联动工单 IN_PROGRESS");

        // 负例：超量报工
        assertBiz(() -> taskService.report(t1, report("101", null, null)), ErrorCode.QTY_OVERFLOW);
        // 负例：数量全 0
        assertBiz(() -> taskService.report(t1, report("0", "0", null)), ErrorCode.PARAM_ERROR);

        // 报工 60/40，clientRef 幂等
        WorkReport r1 = taskService.report(t1, report("60", "40", "ref-1"));
        WorkReport r1dup = taskService.report(t1, report("60", "40", "ref-1"));
        assertEquals(r1.getId(), r1dup.getId(), "同 clientRef 重复提交返回原报工单");

        taskService.completeTask(t1);
        // 数量级联：T2 计划数 = T1 合格数 60
        assertEquals(0, new BigDecimal("60").compareTo(
                orderService.tasks(id).stream().filter(t -> t.getId().equals(t2)).findFirst()
                        .orElseThrow().getPlanQty()), "工序报废后下一道计划数级联递减");

        // 负例：T1 完工但 T2 未完成时不可完工工单
        assertBiz(() -> orderService.complete(id), ErrorCode.ORDER_INCOMPLETE);

        taskService.dispatch(t2, null, null, null);
        taskService.start(t2);
        taskService.report(t2, report("58", null, null));
        // 负例：未报满不可完工（58 + 0 < 60）
        assertBiz(() -> taskService.completeTask(t2), ErrorCode.TASK_INCOMPLETE);
        taskService.report(t2, report("0", "2", null));
        taskService.completeTask(t2);
        // T3 计划数 = 58
        assertEquals(0, new BigDecimal("58").compareTo(
                orderService.tasks(id).stream().filter(t -> t.getId().equals(t3)).findFirst()
                        .orElseThrow().getPlanQty()));

        taskService.dispatch(t3, null, null, null);
        taskService.start(t3);
        taskService.report(t3, report("58", null, null));
        taskService.completeTask(t3);

        // 工单汇总：producedQty=58（末工序），scrapQty=42（所有工序报废）
        WorkOrder done = orderService.getById(id);
        assertEquals(0, new BigDecimal("58").compareTo(done.getProducedQty()));
        assertEquals(0, new BigDecimal("42").compareTo(done.getScrapQty()));

        orderService.complete(id);
        assertEquals("COMPLETED", orderService.getById(id).getStatus());

        // Outbox 事件：要带工单号，M106 对账靠它与 ERP 完工入库流水关联
        List<OutboxEvent> completed = outboxMapper.selectList(new LambdaQueryWrapper<OutboxEvent>()
                .eq(OutboxEvent::getTopic, "WO_COMPLETED"));
        assertFalse(completed.isEmpty(), "完工应写 Outbox 事件");
        assertEquals(done.getDocNo(), completed.get(0).getDocNo());

        orderService.close(id);
        assertEquals("CLOSED", orderService.getById(id).getStatus());

        // 负例：终态 CLOSED 不可再迁移
        assertBiz(() -> orderService.schedule(id), ErrorCode.ILLEGAL_TRANSITION);
    }

    @Test
    @Order(2)
    void holdResumeCycle() {
        Long routingId = createRouting(10);
        WorkOrder order = new WorkOrder();
        order.setRoutingId(routingId);
        order.setPlanQty(new BigDecimal("50"));
        Long id = orderService.create(order).getId();

        orderService.schedule(id);
        List<OperationTask> tasks = orderService.release(id);
        taskService.dispatch(tasks.get(0).getId(), null, null, null);
        taskService.start(tasks.get(0).getId());

        // 负例：无异常事件不可挂起
        assertBiz(() -> orderService.hold(id, null), ErrorCode.EXCEPTION_REQUIRED);

        ExceptionEvent ex = new ExceptionEvent();
        ex.setWorkOrderId(id);
        ex.setType("EQUIPMENT_DOWN");
        ex.setDescription("车床主轴异响");
        Long exId = exceptionService.open(ex).getId();

        orderService.hold(id, exId);
        assertEquals("ON_HOLD", orderService.getById(id).getStatus());

        // 负例：异常未关闭不可恢复
        assertBiz(() -> orderService.resume(id, exId), ErrorCode.EXCEPTION_NOT_CLOSED);

        // M32 起 OPEN 允许直接关闭（误报不必先点「处理中」，见 docs/andon-call-design.md D6），
        // 这里仍走正常的认领 → 关闭链路
        exceptionService.process(exId);
        exceptionService.close(exId, "更换主轴轴承");
        orderService.resume(id, exId);
        assertEquals("IN_PROGRESS", orderService.getById(id).getStatus());
    }

    @Test
    @Order(3)
    void releaseRejectsEmptyRouting() {
        // 无工序的路线（允许创建工单，下达时拦截）
        Routing r = new Routing();
        r.setCode("RT-M2-EMPTY-" + System.nanoTime());
        r.setName("空路线");
        r.setRouteVersion("1.0");
        r.setStatus("ACTIVE");
        routingMapper.insert(r);

        WorkOrder order = new WorkOrder();
        order.setRoutingId(r.getId());
        order.setPlanQty(new BigDecimal("10"));
        Long id = orderService.create(order).getId();
        orderService.schedule(id);
        assertBiz(() -> orderService.release(id), ErrorCode.ROUTING_UNUSABLE);
    }
}
