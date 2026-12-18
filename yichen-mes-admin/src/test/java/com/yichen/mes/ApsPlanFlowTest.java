package com.yichen.mes;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.execution.dto.ApsItemView;
import com.yichen.mes.execution.dto.ApsPlanRequest;
import com.yichen.mes.execution.dto.ApsPlanView;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.entity.SchedulePlan;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.ApsScheduleService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M23-APS1 排程方案闭环：预览落库 → 应用回写 → 旧方案取代 → 下达带出计划时间。
 * <p>夹具：一张工单两道工序（各 60 分钟），两台同类型工位，一个周一至周五 08:00-16:00 的默认日历。
 * 锚点固定 2026-12-21（周一）08:00，不用 now，避免跑在周末时断言漂移。
 */
class ApsPlanFlowTest extends PostgresIntegrationTest {

    private static final Long MAT = 9_930_001L;
    private static final Long RT = 9_930_010L;
    private static final Long OP10 = 9_930_011L;
    private static final Long OP20 = 9_930_012L;
    private static final Long ST_A = 9_930_021L;
    private static final Long ST_B = 9_930_022L;
    private static final Long CAL = 9_930_030L;

    private static final LocalDateTime ANCHOR = LocalDateTime.of(2026, 12, 21, 8, 0);
    private static final LocalDateTime DUE = LocalDateTime.of(2026, 12, 31, 17, 0);

    @Autowired private ApsScheduleService apsService;
    @Autowired private WorkOrderService workOrderService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                + "version, deleted) VALUES (?, 1, ?, 'APS-P', '排程产品', '台', 0, FALSE)", MAT, MAT);
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT-APS', 'RT-APS', '排程路线', '1.0', ?, 'ACTIVE', 0, FALSE)",
                RT, MAT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "station_type, std_minutes, status, version, deleted) "
                        + "VALUES (?, 1, 'OP-APS-10', ?, 10, 'OP10', '车削', 'CNC', 10, 'ENABLED', 0, FALSE)",
                OP10, RT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "station_type, std_minutes, status, version, deleted) "
                        + "VALUES (?, 1, 'OP-APS-20', ?, 20, 'OP20', '铣削', 'CNC', 10, 'ENABLED', 0, FALSE)",
                OP20, RT);
        jdbc.update("INSERT INTO base_station (id, tenant_id, doc_no, line_id, code, name, station_type, "
                        + "status, version, deleted) VALUES (?, 1, 'ST-APS-A', 1, 'ST-APS-A', '数控A', 'CNC', "
                        + "'IDLE', 0, FALSE)", ST_A);
        jdbc.update("INSERT INTO base_station (id, tenant_id, doc_no, line_id, code, name, station_type, "
                        + "status, version, deleted) VALUES (?, 1, 'ST-APS-B', 1, 'ST-APS-B', '数控B', 'CNC', "
                        + "'IDLE', 0, FALSE)", ST_B);
        jdbc.update("INSERT INTO base_calendar (id, tenant_id, doc_no, code, name, work_days, day_start, "
                        + "day_minutes, is_default, status, version, deleted) "
                        + "VALUES (?, 1, 'CAL-APS', 'CAL-APS', '标准白班', '1111100', '08:00', 480, TRUE, "
                        + "'ENABLED', 0, FALSE)", CAL);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("预览：落 PREVIEW 方案 + 两道工序排到时间，但不改工单计划日期")
    void previewWritesPreviewPlanOnly() {
        WorkOrder order = createOrder(6);
        ApsPlanView view = preview(order.getId());

        assertEquals("PREVIEW", view.getPlanStatus());
        assertTrue(view.getDocNo().startsWith("SC"));
        assertEquals(2, view.getItems().size());
        view.getItems().forEach(i -> {
            assertEquals("SCHEDULED", i.getItemStatus());
            assertNotNull(i.getPlanStartTime());
            assertNotNull(i.getStationId());
        });
        // 第一道 6 件 × 10 分钟 = 60 分钟，08:00 起
        assertEquals(ANCHOR, item(view, 10).getPlanStartTime());
        assertEquals(ANCHOR.plusMinutes(60), item(view, 10).getPlanEndTime());
        // 工序串行：第二道不早于第一道结束
        assertFalse(item(view, 20).getPlanStartTime().isBefore(item(view, 10).getPlanEndTime()));

        WorkOrder reload = workOrderService.getById(order.getId());
        assertNull(reload.getPlanStartTime(), "预览不能改工单计划日期");
        assertNull(reload.getPlanEndTime());
        assertEquals(DUE, reload.getDueTime(), "交期不能被排程改写");
    }

    @Test
    @DisplayName("应用：方案转 APPLIED，工单计划日期回写为首工序开始 → 末工序结束")
    void applyWritesBackOrderPlan() {
        WorkOrder order = createOrder(5);
        ApsPlanView preview = preview(order.getId());
        ApsPlanView applied = apsService.apply(preview.getPlanId());

        assertEquals("APPLIED", applied.getPlanStatus());
        WorkOrder reload = workOrderService.getById(order.getId());
        assertEquals(ANCHOR, reload.getPlanStartTime());
        assertEquals(item(preview, 20).getPlanEndTime(), reload.getPlanEndTime());
        assertEquals(DUE, reload.getDueTime(), "应用方案不能覆盖交期");
        assertEquals(DUE, applied.getOrders().get(0).getDueTime(), "方案里的交期是快照，不能被回写后的计划完工顶替");
        assertTrue(applied.getOrders().get(0).getDelayMinutes() != null, "有交期就要算达成情况");
    }

    @Test
    @DisplayName("应用：同一方案不能应用两次（30041）")
    void applyTwiceRejected() {
        WorkOrder order = createOrder(5);
        ApsPlanView preview = preview(order.getId());
        apsService.apply(preview.getPlanId());

        BusinessException e = assertThrows(BusinessException.class,
                () -> apsService.apply(preview.getPlanId()));
        assertEquals(30041, e.getCode());
    }

    @Test
    @DisplayName("重排：新方案应用后，涉及同一工单的旧方案置 SUPERSEDED")
    void replanSupersedesOld() {
        WorkOrder order = createOrder(5);
        ApsPlanView first = preview(order.getId());
        apsService.apply(first.getPlanId());

        ApsPlanView second = preview(order.getId());
        apsService.apply(second.getPlanId());

        SchedulePlan old = apsService.page(1, 20).getRecords().stream()
                .filter(p -> p.getId().equals(first.getPlanId())).findFirst().orElseThrow();
        assertEquals("SUPERSEDED", old.getPlanStatus());
        assertEquals("APPLIED", apsService.detail(second.getPlanId()).getPlanStatus());
    }

    @Test
    @DisplayName("接管其余工单：只重排其中一张单，旧方案里另一张单的占用不会丢")
    void applyKeepsOtherOrdersSchedule() {
        WorkOrder mine = createOrder(5);
        WorkOrder other = createOrder(5);
        ApsPlanRequest both = new ApsPlanRequest();
        both.setWorkOrderIds(List.of(mine.getId(), other.getId()));
        both.setAnchorTime(ANCHOR);
        ApsPlanView group = apsService.preview(both);
        apsService.apply(group.getPlanId());
        ApsItemView otherBefore = group.getItems().stream()
                .filter(i -> other.getId().equals(i.getWorkOrderId()) && i.getSeq() == 10)
                .findFirst().orElseThrow();

        // 只重排 mine：旧方案整体退休，但 other 的计划必须被新方案继承
        ApsPlanView solo = preview(mine.getId());
        apsService.apply(solo.getPlanId());

        ApsPlanView applied = apsService.detail(solo.getPlanId());
        ApsItemView otherAfter = applied.getItems().stream()
                .filter(i -> other.getId().equals(i.getWorkOrderId()) && i.getSeq() == 10)
                .findFirst().orElseThrow();
        assertEquals(otherBefore.getPlanStartTime(), otherAfter.getPlanStartTime(),
                "没被重排的工单，时间原样沿用");
        assertEquals(otherBefore.getPlanEndTime(), otherAfter.getPlanEndTime());
        assertEquals("SCHEDULED", otherAfter.getItemStatus());
        assertTrue(otherAfter.getMessage() != null && otherAfter.getMessage().contains("沿用"),
                "接口要能解释这条明细从哪来");
        assertEquals(4, applied.getItems().size(), "本次 2 道 + 继承 2 道");
        assertEquals(2, applied.getOrderCount(), "方案头的工单数要跟着继承走，不然列表写着 1 张单");
        applied.getItems().stream()
                .filter(i -> i.getMessage() != null && i.getMessage().startsWith("沿用"))
                .forEach(i -> assertTrue(i.getMessage().split("的计划：", -1).length - 1 <= 1,
                        "反复重排不能把「沿用 … 的计划：」叠成一串：" + i.getMessage()));
    }

    @Test
    @DisplayName("接管只拷一次：连续两次只重排 mine，继承的明细不翻倍")
    void carryOverDoesNotDuplicate() {
        WorkOrder mine = createOrder(5);
        WorkOrder other = createOrder(5);
        ApsPlanRequest both = new ApsPlanRequest();
        both.setWorkOrderIds(List.of(mine.getId(), other.getId()));
        both.setAnchorTime(ANCHOR);
        apsService.apply(apsService.preview(both).getPlanId());

        apsService.apply(preview(mine.getId()).getPlanId());
        ApsPlanView third = preview(mine.getId());
        apsService.apply(third.getPlanId());

        ApsPlanView applied = apsService.detail(third.getPlanId());
        long otherItems = applied.getItems().stream()
                .filter(i -> other.getId().equals(i.getWorkOrderId())).count();
        assertEquals(2, otherItems, "继承过来的还是 2 道，不能每应用一次就多一份");
        assertEquals(4, applied.getItems().size());
    }

    @Test
    @DisplayName("重排：已应用方案的占用区间不会挤自己，同一批工单重排结果不变")
    void replanExcludesItself() {
        WorkOrder order = createOrder(5);
        ApsPlanView first = preview(order.getId());
        apsService.apply(first.getPlanId());
        ApsPlanView again = preview(order.getId());

        assertEquals(item(first, 10).getPlanStartTime(), item(again, 10).getPlanStartTime());
        assertEquals(item(first, 10).getPlanEndTime(), item(again, 10).getPlanEndTime());
    }

    @Test
    @DisplayName("主数据缺口：工序类型与工位类型不匹配时兜底到全部可用工位并留痕")
    void fallsBackWhenStationTypeMissing() {
        // 真实工厂里工位常不填类型：只按类型匹配会让整单排不出来
        jdbc.update("UPDATE base_station SET station_type = NULL WHERE id IN (?, ?)", ST_A, ST_B);
        WorkOrder order = createOrder(6);
        ApsPlanView view = preview(order.getId());

        assertEquals(2, view.getItems().size());
        view.getItems().forEach(i -> {
            assertEquals("SCHEDULED", i.getItemStatus());
            assertNotNull(i.getStationId());
            assertTrue(i.getMessage() != null && i.getMessage().contains("兜底"), "兜底要留痕");
        });
    }

    @Test
    @DisplayName("下达：任务带出方案里的计划时间与工位")
    void releaseCarriesPlan() {
        WorkOrder order = createOrder(5);
        ApsPlanView preview = preview(order.getId());
        apsService.apply(preview.getPlanId());

        workOrderService.schedule(order.getId());
        List<OperationTask> tasks = workOrderService.release(order.getId(), true);

        OperationTask op10 = tasks.stream().filter(t -> t.getSeq() == 10).findFirst().orElseThrow();
        assertEquals(item(preview, 10).getPlanStartTime(), op10.getPlanStartTime());
        assertEquals(item(preview, 10).getPlanEndTime(), op10.getPlanEndTime());
        assertEquals(item(preview, 10).getStationId(), op10.getStationId());
    }

    @Test
    @DisplayName("下达后没有方案时照旧下达成任务，不因排程缺失失败")
    void releaseWithoutPlan() {
        WorkOrder order = createOrder(5);
        workOrderService.schedule(order.getId());
        List<OperationTask> tasks = workOrderService.release(order.getId(), true);
        assertEquals(2, tasks.size());
        assertNull(tasks.get(0).getPlanStartTime());
    }

    @Test
    @DisplayName("已下达工单进排程被标 SKIPPED 并说明原因，不覆盖在制计划")
    void releasedOrderSkipped() {
        WorkOrder order = createOrder(5);
        workOrderService.schedule(order.getId());
        workOrderService.release(order.getId(), true);

        ApsPlanView view = preview(order.getId());
        assertEquals(2, view.getItems().size());
        view.getItems().forEach(i -> {
            assertEquals("SKIPPED", i.getItemStatus());
            assertNull(i.getPlanStartTime());
        });
        assertTrue(view.getItems().get(0).getMessage().contains("RELEASED"));
        assertNull(workOrderService.getById(order.getId()).getActualStartTime());
    }

    @Test
    @DisplayName("交期：建单只填了计划完工时分，固化成 due_time（计划完工会被排程改写）")
    void createFixesDueTimeFromPlanEnd() {
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(MAT);
        order.setRoutingId(RT);
        order.setPlanQty(BigDecimal.valueOf(3));
        order.setPlanEndTime(LocalDateTime.of(2026, 12, 25, 17, 0));
        WorkOrder saved = workOrderService.create(order);

        assertEquals(LocalDateTime.of(2026, 12, 25, 17, 0),
                workOrderService.getById(saved.getId()).getDueTime());
    }

    @Test
    @DisplayName("交期快照：应用后用同一批工单重排，交期与延期结论都不变")
    void dueSnapshotSurvivesReapply() {
        WorkOrder order = createOrder(5);
        ApsPlanView first = preview(order.getId());
        apsService.apply(first.getPlanId());
        ApsPlanView again = preview(order.getId());

        assertEquals(DUE, item(again, 10).getDueTime(), "工序行的交期取自快照");
        assertEquals(DUE, again.getOrders().get(0).getDueTime());
        assertNotNull(again.getOrders().get(0).getDelayMinutes());
    }

    @Test
    @DisplayName("无交期：不给延期结论，重排也不把自己的计划完工当交期")
    void orderWithoutDueHasNoDelay() {
        WorkOrder order = createOrder(5, null);
        ApsPlanView first = preview(order.getId());
        assertNull(first.getOrders().get(0).getDueTime());
        assertNull(first.getOrders().get(0).getDelayMinutes());
        assertNull(item(first, 10).getDueTime());

        apsService.apply(first.getPlanId());
        assertNotNull(workOrderService.getById(order.getId()).getPlanEndTime(), "应用要回写计划完工");

        ApsPlanView again = preview(order.getId());
        assertNull(again.getOrders().get(0).getDueTime(), "计划完工不能反过来当交期");
        assertNull(again.getOrders().get(0).getDelayMinutes());
    }

    @Test
    @DisplayName("排程列表：按创建时间倒序分页")
    void pageReturnsPlans() {
        WorkOrder order = createOrder(3);
        preview(order.getId());
        IPage<SchedulePlan> page = apsService.page(1, 10);
        assertEquals(1, page.getTotal());
        assertEquals("PREVIEW", page.getRecords().get(0).getPlanStatus());
    }

    // ---------------------------------------------------------------- 夹具

    private WorkOrder createOrder(int qty) {
        return createOrder(qty, DUE);
    }

    private WorkOrder createOrder(int qty, LocalDateTime due) {
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(MAT);
        order.setRoutingId(RT);
        order.setPlanQty(BigDecimal.valueOf(qty));
        order.setPriority(5);
        order.setDueTime(due);
        return workOrderService.create(order);
    }

    private ApsPlanView preview(Long workOrderId) {
        ApsPlanRequest request = new ApsPlanRequest();
        request.setWorkOrderIds(List.of(workOrderId));
        request.setAnchorTime(ANCHOR);
        return apsService.preview(request);
    }

    private ApsItemView item(ApsPlanView view, int seq) {
        return view.getItems().stream().filter(i -> i.getSeq() == seq).findFirst().orElseThrow();
    }
}
