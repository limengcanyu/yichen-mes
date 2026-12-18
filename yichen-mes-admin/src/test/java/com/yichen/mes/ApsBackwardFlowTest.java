package com.yichen.mes;

import com.yichen.mes.execution.dto.ApsItemView;
import com.yichen.mes.execution.dto.ApsOrderView;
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
 * M23-APS2 倒排与交期可行性闭环：倒排落库 → 三态判定 → 应用回写 → 下达带出计划时间。
 * <p>夹具：一张工单两道工序（各 10 分钟/件），一台 CNC 工位（另一台类型不同，不参与竞争），
 * 默认日历周一至周五 08:00-16:00。锚点固定 2026-12-21（周一）08:00。
 */
class ApsBackwardFlowTest extends PostgresIntegrationTest {

    private static final Long MAT = 9_940_001L;
    private static final Long RT = 9_940_010L;
    private static final Long OP10 = 9_940_011L;
    private static final Long OP20 = 9_940_012L;
    private static final Long ST_CNC = 9_940_021L;
    private static final Long CAL = 9_940_030L;

    private static final LocalDateTime ANCHOR = LocalDateTime.of(2026, 12, 21, 8, 0);
    /** 周一中午：6 件 × 10 分钟 × 2 道 = 120 分钟，倒排恰好占 10:00-12:00 */
    private static final LocalDateTime DUE_NOON = LocalDateTime.of(2026, 12, 21, 12, 0);

    @Autowired private ApsScheduleService apsService;
    @Autowired private WorkOrderService workOrderService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                + "version, deleted) VALUES (?, 1, ?, 'APS2-P', '倒排产品', '台', 0, FALSE)", MAT, MAT);
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT-APS2', 'RT-APS2', '倒排路线', '1.0', ?, 'ACTIVE', 0, FALSE)",
                RT, MAT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "station_type, std_minutes, status, version, deleted) "
                        + "VALUES (?, 1, 'OP-APS2-10', ?, 10, 'OP10', '车削', 'CNC', 10, 'ENABLED', 0, FALSE)",
                OP10, RT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "station_type, std_minutes, status, version, deleted) "
                        + "VALUES (?, 1, 'OP-APS2-20', ?, 20, 'OP20', '铣削', 'CNC', 10, 'ENABLED', 0, FALSE)",
                OP20, RT);
        // 只留一台 CNC：倒排用例要的是「同工位串行」，两台同类型会让争用变得不确定
        jdbc.update("INSERT INTO base_station (id, tenant_id, doc_no, line_id, code, name, station_type, "
                        + "status, version, deleted) VALUES (?, 1, 'ST-APS2', 1, 'ST-APS2', '数控A', 'CNC', "
                        + "'IDLE', 0, FALSE)", ST_CNC);
        jdbc.update("INSERT INTO base_calendar (id, tenant_id, doc_no, code, name, work_days, day_start, "
                        + "day_minutes, is_default, status, version, deleted) "
                        + "VALUES (?, 1, 'CAL-APS2', 'CAL-APS2', '标准白班', '1111100', '08:00', 480, TRUE, "
                        + "'ENABLED', 0, FALSE)", CAL);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("倒排预览：方案标 BACKWARD，三列落库，工单计划日期不动")
    void previewBackwardWritesDirectionAndLatestStart() {
        WorkOrder order = createOrder(6, DUE_NOON);
        ApsPlanView view = preview(List.of(order.getId()), "BACKWARD");

        assertEquals("BACKWARD", view.getDirection());
        assertEquals("PREVIEW", view.getPlanStatus());
        assertEquals(2, view.getItems().size());

        ApsOrderView summary = view.getOrders().get(0);
        assertEquals(LocalDateTime.of(2026, 12, 21, 10, 0), summary.getLatestStart(),
                "两道 60 分钟，交期 12:00 → 最晚 10:00 开工");
        assertEquals(LocalDateTime.of(2026, 12, 21, 10, 0), summary.getEarliestEnd(),
                "只排这一单也是 10:00 完工（锚点 08:00 起 120 分钟）");
        assertEquals("FEASIBLE", summary.getFeasibility());

        // 三列落在该工单每一行，查询方不用记「哪一行有值」
        Integer rowsWithColumns = jdbc.queryForObject("SELECT COUNT(*) FROM wo_schedule_plan_item "
                + "WHERE plan_id = ? AND latest_start IS NOT NULL AND earliest_end IS NOT NULL "
                + "AND feasibility = 'FEASIBLE'", Integer.class, view.getPlanId());
        assertEquals(2, rowsWithColumns);

        WorkOrder reload = workOrderService.getById(order.getId());
        assertNull(reload.getPlanStartTime(), "预览不能改工单计划日期");
        assertNull(reload.getPlanEndTime());
        assertEquals(DUE_NOON, reload.getDueTime());
    }

    @Test
    @DisplayName("倒排应用：工单计划开始 = 最晚开工，计划完工 = 交期")
    void applyBackwardWritesOrderPlan() {
        WorkOrder order = createOrder(6, DUE_NOON);
        ApsPlanView preview = preview(List.of(order.getId()), "BACKWARD");
        ApsPlanView applied = apsService.apply(preview.getPlanId());

        assertEquals("APPLIED", applied.getPlanStatus());
        assertEquals("BACKWARD", applied.getDirection());
        WorkOrder reload = workOrderService.getById(order.getId());
        assertEquals(LocalDateTime.of(2026, 12, 21, 10, 0), reload.getPlanStartTime());
        assertEquals(DUE_NOON, reload.getPlanEndTime());
        assertEquals(DUE_NOON, reload.getDueTime(), "交期不能被应用覆盖");
    }

    @Test
    @DisplayName("可行性：理论最早完工都晚于交期 → CAPACITY_LATE（调顺序救不了）")
    void capacityLateWhenTheoreticalTooLate() {
        // 30 件 × 10 分钟 × 2 道 = 600 分钟，当天只有 480，理论最早完工是周二 10:00
        WorkOrder order = createOrder(30, DUE_NOON);
        ApsOrderView summary = preview(List.of(order.getId()), "BACKWARD").getOrders().get(0);

        assertEquals(LocalDateTime.of(2026, 12, 22, 10, 0), summary.getEarliestEnd());
        assertEquals("CAPACITY_LATE", summary.getFeasibility());
    }

    @Test
    @DisplayName("正排可行性：理论来得及但第二单被挤过交期 → 第一单 FEASIBLE、第二单 SCHEDULE_LATE")
    void scheduleLateForwardWhenSqueezed() {
        LocalDateTime due = LocalDateTime.of(2026, 12, 21, 11, 0);
        WorkOrder first = createOrder(6, due);   // 08:00-10:00
        WorkOrder second = createOrder(6, due);  // 10:00-12:00，超交期
        ApsPlanView view = preview(List.of(first.getId(), second.getId()), "FORWARD");

        ApsOrderView a = orderOf(view, first.getId());
        ApsOrderView b = orderOf(view, second.getId());
        assertEquals("FEASIBLE", a.getFeasibility());
        assertEquals("SCHEDULE_LATE", b.getFeasibility(), "理论能赶上，但工位被第一单占住");
        assertEquals(LocalDateTime.of(2026, 12, 21, 10, 0), a.getPlannedEndTime());
        assertEquals(LocalDateTime.of(2026, 12, 21, 12, 0), b.getPlannedEndTime());
    }

    @Test
    @DisplayName("倒排可行性：工位被占满时计划开工被挤到基准之前 → SCHEDULE_LATE")
    void scheduleLateBackwardWhenSqueezed() {
        LocalDateTime due = LocalDateTime.of(2026, 12, 21, 12, 0);
        WorkOrder first = createOrder(12, due);  // 两道各 120 分钟，独占 08:00-12:00
        WorkOrder second = createOrder(6, due);
        ApsPlanView view = preview(List.of(first.getId(), second.getId()), "BACKWARD");

        ApsOrderView a = orderOf(view, first.getId());
        ApsOrderView b = orderOf(view, second.getId());
        assertEquals("FEASIBLE", a.getFeasibility());
        assertEquals("SCHEDULE_LATE", b.getFeasibility(), "工位被占满，第二单只能排到基准之前");
        assertTrue(orderOf(view, second.getId()).getPlannedEndTime().isBefore(ANCHOR),
                "倒排结果不裁剪，早于基准也照实给出");
        // 理想基线仍是「能赶上」的：单独排这一单 10:00 就能开工
        assertEquals(LocalDateTime.of(2026, 12, 21, 10, 0), b.getLatestStart());
    }

    @Test
    @DisplayName("可行性：交期很远 → FEASIBLE，三列都有值")
    void feasibleWhenPlentyOfTime() {
        WorkOrder order = createOrder(6, LocalDateTime.of(2026, 12, 31, 17, 0));
        ApsOrderView summary = preview(List.of(order.getId()), "BACKWARD").getOrders().get(0);

        assertEquals("FEASIBLE", summary.getFeasibility());
        assertEquals(LocalDateTime.of(2026, 12, 31, 14, 0), summary.getLatestStart(),
                "16:00 下班：OP20 占 15:00-16:00，OP10 只能 14:00 开工");
        assertEquals(LocalDateTime.of(2026, 12, 21, 10, 0), summary.getEarliestEnd());
    }

    @Test
    @DisplayName("无交期：倒排跳过并说明原因，可行性不给结论（不猜）")
    void noDueNoFeasibility() {
        WorkOrder order = createOrder(6, null);
        ApsPlanView view = preview(List.of(order.getId()), "BACKWARD");

        assertEquals(2, view.getItems().size());
        view.getItems().forEach(i -> {
            assertEquals("SKIPPED", i.getItemStatus());
            assertTrue(i.getMessage().contains("无交期"));
        });
        ApsOrderView summary = view.getOrders().get(0);
        assertNull(summary.getFeasibility());
        assertNull(summary.getLatestStart());
    }

    @Test
    @DisplayName("应用：倒排方案同样取代同批工单的旧方案")
    void backwardSupersedesOldPlan() {
        WorkOrder order = createOrder(6, DUE_NOON);
        ApsPlanView first = preview(List.of(order.getId()), "FORWARD");
        apsService.apply(first.getPlanId());
        ApsPlanView second = preview(List.of(order.getId()), "BACKWARD");
        apsService.apply(second.getPlanId());

        SchedulePlan old = apsService.page(1, 20).getRecords().stream()
                .filter(p -> p.getId().equals(first.getPlanId())).findFirst().orElseThrow();
        assertEquals("SUPERSEDED", old.getPlanStatus());
        assertEquals("APPLIED", apsService.detail(second.getPlanId()).getPlanStatus());
    }

    @Test
    @DisplayName("重排：已应用的倒排方案不会挤自己，再倒排最晚开工不变")
    void backwardExcludesItself() {
        WorkOrder order = createOrder(6, DUE_NOON);
        ApsPlanView first = preview(List.of(order.getId()), "BACKWARD");
        apsService.apply(first.getPlanId());
        ApsPlanView again = preview(List.of(order.getId()), "BACKWARD");

        assertEquals(first.getOrders().get(0).getLatestStart(),
                again.getOrders().get(0).getLatestStart());
        assertEquals(item(first, 10).getPlanStartTime(), item(again, 10).getPlanStartTime());
    }

    @Test
    @DisplayName("下达：倒排方案应用后，任务带出计划时间与工位")
    void releaseFromBackwardPlan() {
        WorkOrder order = createOrder(6, DUE_NOON);
        ApsPlanView preview = preview(List.of(order.getId()), "BACKWARD");
        apsService.apply(preview.getPlanId());

        workOrderService.schedule(order.getId());
        List<OperationTask> tasks = workOrderService.release(order.getId(), true);

        OperationTask op10 = tasks.stream().filter(t -> t.getSeq() == 10).findFirst().orElseThrow();
        assertEquals(item(preview, 10).getPlanStartTime(), op10.getPlanStartTime());
        assertEquals(item(preview, 10).getPlanEndTime(), op10.getPlanEndTime());
        assertEquals(ST_CNC, op10.getStationId());
    }

    @Test
    @DisplayName("方向：非法值按正排执行，不报错（老前端不传也得能跑）")
    void invalidDirectionFallsBackToForward() {
        WorkOrder order = createOrder(6, DUE_NOON);
        ApsPlanView view = preview(List.of(order.getId()), "BOGUS");

        assertEquals("FORWARD", view.getDirection());
        assertEquals(ANCHOR, item(view, 10).getPlanStartTime(), "正排从基准开始");
    }

    // ---------------------------------------------------------------- 夹具

    private WorkOrder createOrder(int qty, LocalDateTime due) {
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(MAT);
        order.setRoutingId(RT);
        order.setPlanQty(BigDecimal.valueOf(qty));
        order.setPriority(5);
        order.setDueTime(due);
        return workOrderService.create(order);
    }

    private ApsPlanView preview(List<Long> workOrderIds, String direction) {
        ApsPlanRequest request = new ApsPlanRequest();
        request.setWorkOrderIds(workOrderIds);
        request.setAnchorTime(ANCHOR);
        request.setDirection(direction);
        return apsService.preview(request);
    }

    private ApsOrderView orderOf(ApsPlanView view, Long workOrderId) {
        return view.getOrders().stream().filter(o -> workOrderId.equals(o.getWorkOrderId()))
                .findFirst().orElseThrow();
    }

    private ApsItemView item(ApsPlanView view, int seq) {
        return view.getItems().stream().filter(i -> i.getSeq() == seq).findFirst().orElseThrow();
    }
}
