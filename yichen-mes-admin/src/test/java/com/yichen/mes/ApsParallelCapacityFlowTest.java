package com.yichen.mes;

import com.yichen.mes.base.controller.StationController;
import com.yichen.mes.base.entity.Station;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.execution.dto.ApsItemView;
import com.yichen.mes.execution.dto.ApsLoadCell;
import com.yichen.mes.execution.dto.ApsLoadView;
import com.yichen.mes.execution.dto.ApsPlanRequest;
import com.yichen.mes.execution.dto.ApsPlanView;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.ApsLoadService;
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
import java.time.LocalDate;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M23-APS3B 工位并行产能：从主数据到排程、到负荷图的真实库流程。
 *
 * <p>夹具：一张工单两道工序（各 10 分钟/件，共 20 工作分钟/件），一台只有一个工位的产线；
 * 默认日历周一至周五 08:00-16:00。锚点 2026-12-21（周一）08:00。
 * 并行度 2 时 6 件 = 120 工作分钟 → 60 墙钟分钟。
 */
class ApsParallelCapacityFlowTest extends PostgresIntegrationTest {

    private static final Long MAT = 9_960_001L;
    private static final Long RT = 9_960_010L;
    private static final Long OP10 = 9_960_011L;
    private static final Long OP20 = 9_960_012L;
    private static final Long ST = 9_960_021L;
    private static final Long CAL = 9_960_030L;

    private static final LocalDateTime ANCHOR = LocalDateTime.of(2026, 12, 21, 8, 0);
    private static final LocalDate MON = LocalDate.of(2026, 12, 21);

    @Autowired private ApsScheduleService apsService;
    @Autowired private ApsLoadService loadService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private StationController stationController;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                + "version, deleted) VALUES (?, 1, ?, 'APS3B-P', '并行产品', '台', 0, FALSE)", MAT, MAT);
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT-APS3B', 'RT-APS3B', '并行路线', '1.0', ?, 'ACTIVE', 0, FALSE)",
                RT, MAT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "station_type, std_minutes, status, version, deleted) "
                        + "VALUES (?, 1, 'OP-APS3B-10', ?, 10, 'OP10', '车削', 'CNC', 10, 'ENABLED', 0, FALSE)",
                OP10, RT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "station_type, std_minutes, status, version, deleted) "
                        + "VALUES (?, 1, 'OP-APS3B-20', ?, 20, 'OP20', '铣削', 'CNC', 10, 'ENABLED', 0, FALSE)",
                OP20, RT);
        jdbc.update("INSERT INTO base_station (id, tenant_id, doc_no, line_id, code, name, station_type, "
                        + "status, capacity, version, deleted) VALUES (?, 1, 'ST-APS3B', 1, 'ST-APS3B', "
                        + "'双工装加工中心', 'CNC', 'IDLE', 2, 0, FALSE)", ST);
        jdbc.update("INSERT INTO base_calendar (id, tenant_id, doc_no, code, name, work_days, day_start, "
                        + "day_minutes, is_default, status, version, deleted) "
                        + "VALUES (?, 1, 'CAL-APS3B', 'CAL-APS3B', '标准白班', '1111100', '08:00', 480, TRUE, "
                        + "'ENABLED', 0, FALSE)", CAL);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("并行度 2：6 件 × 20 工作分钟 = 120 → 计划区间 60 分钟，明细回显 capacity=2")
    void parallelHalvesPlanWindow() {
        WorkOrder order = createOrder(6);
        ApsPlanView plan = previewAndApply(List.of(order.getId()));

        List<Map<String, Object>> rows = items(plan.getPlanId());
        assertEquals(2, rows.size());
        assertEquals(LocalDateTime.of(2026, 12, 21, 8, 0), ts(rows.get(0).get("plan_start_time")));
        assertEquals(LocalDateTime.of(2026, 12, 21, 8, 30), ts(rows.get(0).get("plan_end_time")),
                "60 工作分钟 ÷ 并行度 2 = 30 分钟");
        assertEquals(LocalDateTime.of(2026, 12, 21, 9, 0), ts(rows.get(1).get("plan_end_time")));

        ApsItemView first = plan.getItems().stream().filter(i -> i.getSeq() == 10).findFirst().orElseThrow();
        assertEquals(2, first.getCapacity(), "明细要带并行度，界面才能标 ×2");
    }

    @Test
    @DisplayName("并行度 1（默认）：同样 6 件 → 计划区间 120 分钟，回归串行基线")
    void serialKeepsFullWindow() {
        jdbc.update("UPDATE base_station SET capacity = 1 WHERE id = ?", ST);
        WorkOrder order = createOrder(6);
        ApsPlanView plan = previewAndApply(List.of(order.getId()));

        List<Map<String, Object>> rows = items(plan.getPlanId());
        assertEquals(LocalDateTime.of(2026, 12, 21, 8, 0), ts(rows.get(0).get("plan_start_time")));
        assertEquals(LocalDateTime.of(2026, 12, 21, 9, 0), ts(rows.get(0).get("plan_end_time")),
                "串行时 60 工作分钟全占，与 APS-1/2 一致");
        assertEquals(LocalDateTime.of(2026, 12, 21, 10, 0), ts(rows.get(1).get("plan_end_time")));
    }

    @Test
    @DisplayName("负荷图同源：并行度 2 时当天负荷是 60（墙钟），格子带 capacity=2")
    void loadUsesWallClock() {
        WorkOrder order = createOrder(6);
        previewAndApply(List.of(order.getId()));

        ApsLoadView view = loadService.load(MON, MON, ST);
        assertEquals(1, view.getCells().size());
        ApsLoadCell cell = view.getCells().get(0);
        assertEquals(60, cell.getLoadMinutes(), "已排分钟是并行折算后的墙钟，不是 120 工作分钟");
        assertEquals(480, cell.getCapacityMinutes(), "分母仍是当天班次分钟");
        assertEquals(2, cell.getCapacity());
        assertFalse(cell.getFull());
    }

    @Test
    @DisplayName("并行不等于可重叠：两张单排同一台工位，区间首尾相接不重叠")
    void twoOrdersDoNotOverlap() {
        WorkOrder a = createOrder(6);
        WorkOrder b = createOrder(6);
        apsService.apply(preview(List.of(a.getId())).getPlanId());
        apsService.apply(preview(List.of(b.getId())).getPlanId());

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT plan_start_time, plan_end_time FROM wo_schedule_plan_item "
                        + "WHERE item_status = 'SCHEDULED' AND station_id = ? ORDER BY plan_start_time", ST);
        assertEquals(4, rows.size());
        for (int i = 1; i < rows.size(); i++) {
            LocalDateTime prevEnd = ts(rows.get(i - 1).get("plan_end_time"));
            LocalDateTime curStart = ts(rows.get(i).get("plan_start_time"));
            assertFalse(curStart.isBefore(prevEnd),
                    "第 " + i + " 条在 " + curStart + " 开工，但上一条到 " + prevEnd + " 才结束");
        }
    }

    @Test
    @DisplayName("改并行度只影响之后的排程：已应用方案明细不变，重排后变快")
    void capacityChangeAffectsOnlyNewPlans() {
        WorkOrder order = createOrder(6);
        ApsPlanView first = previewAndApply(List.of(order.getId()));
        LocalDateTime before = ts(items(first.getPlanId()).get(1).get("plan_end_time"));
        assertEquals(LocalDateTime.of(2026, 12, 21, 9, 0), before);

        jdbc.update("UPDATE base_station SET capacity = 4 WHERE id = ?", ST);
        ApsPlanView second = previewAndApply(List.of(order.getId()));

        assertEquals(before, ts(items(first.getPlanId()).get(1).get("plan_end_time")),
                "历史排程是当时的口径，不能被新并行度回算");
        assertEquals(LocalDateTime.of(2026, 12, 21, 8, 30), ts(items(second.getPlanId()).get(1).get("plan_end_time")),
                "每道 60 工作分钟 ÷ 4 = 15 分钟，两道共 30 分钟");
    }

    @Test
    @DisplayName("并行度校验：0 报 10001，缺省落 1")
    void capacityValidated() {
        Station bad = new Station();
        bad.setCapacity(0);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> stationController.update(ST, bad));
        assertEquals(10001, ex.getCode());
        assertTrue(ex.getMessage().contains("并行产能"));

        Station created = new Station();
        created.setCode("ST-APS3B-NEW");
        created.setName("新工位");
        created.setLineId(1L);
        Station saved = stationController.create(created).getData();
        assertEquals(1, saved.getCapacity(), "不填并行度就是串行");
        jdbc.update("DELETE FROM base_station WHERE id = ?", saved.getId());
    }

    // ---------------------------------------------------------------- 夹具

    private WorkOrder createOrder(int qty) {
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(MAT);
        order.setRoutingId(RT);
        order.setPlanQty(BigDecimal.valueOf(qty));
        order.setPriority(5);
        order.setDueTime(LocalDateTime.of(2026, 12, 31, 17, 0));
        return workOrderService.create(order);
    }

    /** JDBC 取 TIMESTAMP 回来是 java.sql.Timestamp，断言前统一转 LocalDateTime */
    private static LocalDateTime ts(Object value) {
        if (value instanceof Timestamp stamp) {
            return stamp.toLocalDateTime();
        }
        return (LocalDateTime) value;
    }

    private List<Map<String, Object>> items(Long planId) {
        return jdbc.queryForList("SELECT plan_start_time, plan_end_time FROM wo_schedule_plan_item "
                + "WHERE plan_id = ? AND item_status = 'SCHEDULED' ORDER BY seq", planId);
    }

    private ApsPlanView preview(List<Long> workOrderIds) {
        ApsPlanRequest request = new ApsPlanRequest();
        request.setWorkOrderIds(workOrderIds);
        request.setAnchorTime(ANCHOR);
        request.setDirection("FORWARD");
        return apsService.preview(request);
    }

    private ApsPlanView previewAndApply(List<Long> workOrderIds) {
        ApsPlanView plan = preview(workOrderIds);
        apsService.apply(plan.getPlanId());
        return plan;
    }
}
