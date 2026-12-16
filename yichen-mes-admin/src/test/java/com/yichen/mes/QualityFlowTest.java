package com.yichen.mes;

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
import com.yichen.mes.quality.dto.ItemRequest;
import com.yichen.mes.quality.dto.JudgeRequest;
import com.yichen.mes.quality.dto.NcrCreateRequest;
import com.yichen.mes.quality.entity.InspectionOrder;
import com.yichen.mes.quality.entity.InspectionPlan;
import com.yichen.mes.quality.entity.Ncr;
import com.yichen.mes.quality.service.InspectionService;
import com.yichen.mes.quality.service.NcrService;
import com.yichen.mes.quality.service.impl.InspectionPlanService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** M4 集成测试：检验流转、判定规则、必检守卫、NCR 返工闭环 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class QualityFlowTest {

    @Autowired private InspectionService inspectionService;
    @Autowired private InspectionPlanService planService;
    @Autowired private NcrService ncrService;
    @Autowired private WorkOrderService orderService;
    @Autowired private OperationTaskService taskService;
    @Autowired private RoutingMapper routingMapper;
    @Autowired private OperationMapper operationMapper;

    @BeforeEach void setUp() { TenantContext.setTenantId(1L); }
    @AfterEach void tearDown() { TenantContext.clear(); }

    private BusinessException assertBiz(Runnable action, ErrorCode code) {
        BusinessException ex = assertThrows(BusinessException.class, action::run);
        assertEquals(code.getCode(), ex.getCode(), "错误码不符: " + ex.getCode() + " " + ex.getMessage());
        return ex;
    }

    private Long createPlan(String type) {
        InspectionPlan plan = new InspectionPlan();
        plan.setCode("PLAN-M4-" + System.nanoTime());
        plan.setName("M4检验计划");
        plan.setInspectionType(type);
        return planService.create(plan).getId();
    }

    private ItemRequest item(String name, String judgement) {
        ItemRequest i = new ItemRequest();
        i.setItemName(name);
        i.setMeasuredValue("10.0");
        i.setSpec("9.5~10.5");
        i.setJudgement(judgement);
        return i;
    }

    @Test
    @DisplayName("检验单继承计划类型：成品结论才能按 FINAL 区分终检与过程检验")
    void inspectionInheritsTypeFromPlan() {
        Long planId = createPlan("FINAL");
        InspectionOrder io = inspectionService.create(planId, null, null, null,
                new BigDecimal("2"), "9011");
        assertEquals("FINAL", io.getInspectionType());
    }

    @Test
    @Order(1)
    void inspectionFlowJudgeAndNcrAutoCreate() {
        Long planId = createPlan("FIRST");
        InspectionOrder io = inspectionService.create(planId, 100L, 200L, "BATCH-M4-1",
                new BigDecimal("5"), "9001"); // inspectorId=9001
        assertEquals("CREATED", io.getStatus());
        assertTrue(io.getDocNo().startsWith("QI"));

        inspectionService.start(io.getId());
        assertEquals("IN_PROGRESS", inspectionService.getById(io.getId()).getStatus());

        // 有 NG 项必须判 FAIL（不能判 PASS）
        inspectionService.recordItems(io.getId(), List.of(item("尺寸", "NG")));
        JudgeRequest badJudge = new JudgeRequest();
        badJudge.setResult("PASS");
        assertBiz(() -> inspectionService.judge(io.getId(), badJudge), ErrorCode.INSPECTION_JUDGE_ERROR);

        // 判定 FAIL
        JudgeRequest judge = new JudgeRequest();
        judge.setResult("FAIL");
        inspectionService.judge(io.getId(), judge);
        assertEquals("COMPLETED", inspectionService.getById(io.getId()).getStatus());
        assertEquals("FAIL", inspectionService.getById(io.getId()).getResult());

        // 审核人不可与检验人相同（inspectorId=9001）
        assertBiz(() -> inspectionService.confirm(io.getId(), 9001L), ErrorCode.INSPECTION_REVIEW_ERROR);

        // 确认 FAIL → 自动生成 NCR
        inspectionService.confirm(io.getId(), 9002L);
        assertEquals("CONFIRMED", inspectionService.getById(io.getId()).getStatus());
        var ncrs = ncrService.list(com.baomidou.mybatisplus.core.toolkit.Wrappers.<Ncr>lambdaQuery()
                .eq(Ncr::getInspectionOrderId, io.getId()));
        assertEquals(1, ncrs.size(), "FAIL 应自动生成 NCR");
        assertEquals("OPEN", ncrs.get(0).getStatus());

        // 已确认不可修改（非法迁移）
        assertBiz(() -> inspectionService.judge(io.getId(), judge), ErrorCode.ILLEGAL_TRANSITION);
    }

    @Test
    @Order(2)
    void concessionRequiresApproverAndReason() {
        Long planId = createPlan("PATROL");
        InspectionOrder io = inspectionService.create(planId, null, null, null,
                new BigDecimal("3"), "9003");
        inspectionService.start(io.getId());
        inspectionService.recordItems(io.getId(), List.of(item("外观", "OK")));

        JudgeRequest concession = new JudgeRequest();
        concession.setResult("CONCESSION");
        assertBiz(() -> inspectionService.judge(io.getId(), concession), ErrorCode.INSPECTION_CONCESSION_ERROR);

        concession.setConcessionApproverId(9004L);
        concession.setConcessionReason("客户书面同意");
        inspectionService.judge(io.getId(), concession);
        assertEquals("CONCESSION", inspectionService.getById(io.getId()).getResult());
    }

    /** 建一条 inspectionRequired=true 的工序 + 工单，走到待完工状态，返回工序任务 ID */
    private Long prepareInspectedTask() {
        Routing r = new Routing();
        r.setCode("RT-M4-" + System.nanoTime());
        r.setName("M4必检路线");
        r.setRouteVersion("1.0");
        r.setStatus("ACTIVE");
        routingMapper.insert(r);
        Operation op = new Operation();
        op.setRoutingId(r.getId());
        op.setSeq(10);
        op.setCode("OP-M4-10");
        op.setName("关键工序");
        op.setInspectionRequired(true);
        op.setIsKeyOperation(true);
        operationMapper.insert(op);

        WorkOrder order = new WorkOrder();
        order.setRoutingId(r.getId());
        order.setPlanQty(new BigDecimal("20"));
        Long oid = orderService.create(order).getId();
        orderService.schedule(oid);
        List<OperationTask> tasks = orderService.release(oid);
        Long tid = tasks.get(0).getId();
        taskService.dispatch(tid, null, null, null);
        taskService.start(tid);
        ReportRequest rep = new ReportRequest();
        rep.setQualifiedQty(new BigDecimal("20"));
        taskService.report(tid, rep);
        return tid;
    }

    @Test
    @Order(3)
    void inspectionRequiredBlocksTaskCompletion() {
        Long tid = prepareInspectedTask();
        // 必检工序无检验单 → 完工被拒
        assertBiz(() -> taskService.completeTask(tid), ErrorCode.INSPECTION_REQUIRED);

        // 创建检验单并执行到 PASS + CONFIRMED
        Long planId = createPlan("FINAL");
        InspectionOrder io = inspectionService.create(planId, null, tid, null, new BigDecimal("5"), "9010");
        inspectionService.start(io.getId());
        inspectionService.recordItems(io.getId(), List.of(item("尺寸", "OK")));
        inspectionService.judge(io.getId(), new JudgeRequest());
        assertEquals("PASS", inspectionService.getById(io.getId()).getResult());
        inspectionService.confirm(io.getId(), 9011L);

        // 检验通过后可完工
        assertDoesNotThrow(() -> taskService.completeTask(tid));
        assertEquals("COMPLETED", taskService.getById(tid).getStatus());
    }

    @Test
    @Order(4)
    void ncrReworkClosedLoop() {
        // 建一条 inspectionRequired=false 的普通工序工单（供返工任务复制）
        Routing r = new Routing();
        r.setCode("RT-M4-NCR-" + System.nanoTime());
        r.setName("M4返工路线");
        r.setRouteVersion("1.0");
        r.setStatus("ACTIVE");
        routingMapper.insert(r);
        Operation op = new Operation();
        op.setRoutingId(r.getId());
        op.setSeq(10);
        op.setCode("OP-M4-NCR");
        op.setName("普通工序");
        op.setInspectionRequired(false);
        operationMapper.insert(op);

        WorkOrder order = new WorkOrder();
        order.setRoutingId(r.getId());
        order.setPlanQty(new BigDecimal("10"));
        Long oid = orderService.create(order).getId();
        orderService.schedule(oid);
        List<OperationTask> tasks = orderService.release(oid);
        Long tid = tasks.get(0).getId();

        // 检验 FAIL → NCR
        Long planId = createPlan("FIRST");
        InspectionOrder io = inspectionService.create(planId, oid, tid, null, new BigDecimal("2"), "9020");
        inspectionService.start(io.getId());
        inspectionService.recordItems(io.getId(), List.of(item("缺陷", "NG")));
        JudgeRequest judge = new JudgeRequest();
        judge.setResult("FAIL");
        inspectionService.judge(io.getId(), judge);
        inspectionService.confirm(io.getId(), 9021L);

        Ncr ncr = ncrService.list(com.baomidou.mybatisplus.core.toolkit.Wrappers.<Ncr>lambdaQuery()
                .eq(Ncr::getInspectionOrderId, io.getId())).get(0);

        // NCR 流转：OPEN → REVIEWING → PROCESSING(REWORK)
        ncrService.review(ncr.getId());
        // REWORK 关闭前必须有复检 PASS
        ncrService.process(ncr.getId(), "REWORK", "9030");
        assertBiz(() -> ncrService.close(ncr.getId(), "返工完成"),
                ErrorCode.NCR_REWORK_REINSPECT_REQUIRED);

        // 发起复检 → PASS + CONFIRMED → 关联到 NCR
        InspectionOrder reinspect = inspectionService.reinspect(io.getId());
        inspectionService.start(reinspect.getId());
        inspectionService.recordItems(reinspect.getId(), List.of(item("复检尺寸", "OK")));
        inspectionService.judge(reinspect.getId(), new JudgeRequest());
        assertEquals("PASS", inspectionService.getById(reinspect.getId()).getResult());
        inspectionService.confirm(reinspect.getId(), 9031L);
        ncrService.linkReinspection(ncr.getId(), reinspect.getId());

        // 现在可关闭，并生成返工任务
        ncrService.close(ncr.getId(), "返工复检合格");
        Ncr closed = ncrService.get(ncr.getId());
        assertEquals("CLOSED", closed.getStatus());
        assertNotNull(closed.getReworkTaskId(), "REWORK 关闭应生成返工工序任务");
        OperationTask rework = taskService.getById(closed.getReworkTaskId());
        assertNotNull(rework);
        assertEquals("PENDING", rework.getStatus());
        assertTrue(rework.getSeq() > 10, "返工任务序号应大于原工序");
    }
}
