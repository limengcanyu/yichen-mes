package com.yichen.mes;
import com.yichen.mes.base.controller.OperationController;
import com.yichen.mes.base.entity.Operation;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.execution.dto.ApsItemView;
import com.yichen.mes.execution.dto.ApsPlanRequest;
import com.yichen.mes.execution.dto.ApsPlanView;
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
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
/**
 * M23-APS3C 车间资源池：工序归属车间后，只在本车间挑工位；车间内挑不出来就不排（不跨车间兜底）。
 *
 * <p>夹具：两个车间各一条产线。机加车间（WS-A）两台 CNC 工位 ST-A1 / ST-A2；
 * 装配车间（WS-B）一台 CNC 工位 ST-B + 一台装配工位 ST-B-ASM。
 * 工序 OP10 / OP20 各 60 分钟/件，锚点 2026-12-21（周一）08:00，白班 08:00 起 480 分钟。
 */
class ApsWorkshopPoolFlowTest extends PostgresIntegrationTest {

    private static final Long FACTORY = 9_970_001L;

    private static final Long WS_A = 9_970_002L;

    private static final Long WS_B = 9_970_003L;

    private static final Long LINE_A = 9_970_011L;

    private static final Long LINE_B = 9_970_012L;

    private static final Long MAT = 9_970_020L;

    private static final Long RT = 9_970_030L;

    private static final Long OP10 = 9_970_031L;

    private static final Long OP20 = 9_970_032L;

    private static final Long ST_A1 = 9_970_041L;

    private static final Long ST_A2 = 9_970_042L;

    private static final Long ST_B = 9_970_043L;

    private static final Long ST_B_ASM = 9_970_044L;

    private static final Long CAL = 9_970_050L;
    private static final LocalDateTime ANCHOR = LocalDateTime.of(2026, 12, 21, 8, 0);
    @Autowired private ApsScheduleService apsService;
    @Autowired private WorkOrderService workOrderService;
    @Autowired private OperationController operationController;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("INSERT INTO base_factory (id, tenant_id, doc_no, code, name, status, version, deleted) "
                + "VALUES (?, 1, 'F-APS3C', 'F-APS3C', 'APS3C 工厂', 'ENABLED', 0, FALSE)", FACTORY);
        jdbc.update("INSERT INTO base_workshop (id, tenant_id, doc_no, factory_id, code, name, status, version, deleted) "
                + "VALUES (?, 1, 'WS-A', ?, 'WS-A', '机加车间', 'ENABLED', 0, FALSE)", WS_A, FACTORY);
        jdbc.update("INSERT INTO base_workshop (id, tenant_id, doc_no, factory_id, code, name, status, version, deleted) "
                + "VALUES (?, 1, 'WS-B', ?, 'WS-B', '装配车间', 'ENABLED', 0, FALSE)", WS_B, FACTORY);
        jdbc.update("INSERT INTO base_production_line (id, tenant_id, doc_no, workshop_id, code, name, status, "
                + "version, deleted) VALUES (?, 1, 'LN-A', ?, 'LN-A', '机加一线', 'ENABLED', 0, FALSE)", LINE_A, WS_A);
        jdbc.update("INSERT INTO base_production_line (id, tenant_id, doc_no, workshop_id, code, name, status, "
                + "version, deleted) VALUES (?, 1, 'LN-B', ?, 'LN-B', '装配一线', 'ENABLED', 0, FALSE)", LINE_B, WS_B);
        station(ST_A1, "ST-A1", "机加 CNC 一号", "CNC", LINE_A, "IDLE");
        station(ST_A2, "ST-A2", "机加 CNC 二号", "CNC", LINE_A, "IDLE");
        station(ST_B, "ST-B", "装配 CNC 一号", "CNC", LINE_B, "IDLE");
        station(ST_B_ASM, "ST-B-ASM", "装配工位", "ASSEMBLE", LINE_B, "IDLE");
        jdbc.update("INSERT INTO base_calendar (id, tenant_id, doc_no, code, name, work_days, day_start, "
                + "day_minutes, is_default, status, version, deleted) "
                + "VALUES (?, 1, 'CAL-APS3C', 'CAL-APS3C', '标准白班', '1111100', '08:00', 480, TRUE, "
                + "'ENABLED', 0, FALSE)", CAL);
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                + "version, deleted) VALUES (?, 1, ?, 'APS3C-P', '车间产品', '台', 0, FALSE)", MAT, MAT);
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT-APS3C', 'RT-APS3C', '车间路线', '1.0', ?, 'ACTIVE', 0, FALSE)",
                RT, MAT);
        operation(OP10, 10, "OP10", "车削", "CNC", WS_A);
        operation(OP20, 20, "OP20", "铣削", "CNC", WS_A);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("工序绑机加车间：两道工序都落在机加车间的工位，不去装配车间")
    void staysInsideWorkshop() {
        ApsPlanView plan = plan(createOrder(1));
        List<Map<String, Object>> rows = items(plan.getPlanId());
        assertEquals(2, rows.size());
        rows.forEach(r -> assertEquals(ST_A1, ((Number) r.get("station_id")).longValue(),
                "首选按工位号稳定落 ST-A1，但必须是机加车间的工位"));
        assertTrue(rows.stream().noneMatch(r -> ((Number) r.get("station_id")).longValue() == ST_B),
                "不允许跨到装配车间");
    }

    @Test
    @DisplayName("车间内两台同类型：被占用的那台不会被硬塞，改挑本车间另一台")
    void picksEarliestWithinWorkshop() {
        apsService.apply(plan(createOrder(1)).getPlanId());
        // ST-A1 已被上一单占 08:00-10:00，新单应落到同车间的 ST-A2
        ApsPlanView second = plan(createOrder(1));
        List<Map<String, Object>> rows = items(second.getPlanId());
        rows.forEach(r -> assertEquals(ST_A2, ((Number) r.get("station_id")).longValue(),
                "ST-A1 占用到 10:00，新单在 08:00 开工只能上 ST-A2"));
        assertEquals(LocalDateTime.of(2026, 12, 21, 8, 0), ts(rows.get(0).get("plan_start_time")));
    }

    @Test
    @DisplayName("车间内没有该类型工位：该工序不排，说明点名车间，其余工序照常")
    void noMatchingTypeDoesNotFallBack() {
        jdbc.update("UPDATE base_operation SET station_type = 'ASSEMBLE' WHERE id = ?", OP20);
        ApsPlanView plan = plan(createOrder(1));
        List<ApsItemView> items = plan.getItems();
        ApsItemView op10 = items.stream().filter(i -> i.getSeq() == 10).findFirst().orElseThrow();
        ApsItemView op20 = items.stream().filter(i -> i.getSeq() == 20).findFirst().orElseThrow();
        assertEquals("SCHEDULED", op10.getItemStatus());
        assertEquals(ST_A1, Long.valueOf(op10.getStationId()));
        assertEquals("UNSCHEDULED", op20.getItemStatus(), "装配工序不在机加车间，不能跨车间兜底");
        assertNull(op20.getStationId());
        assertTrue(op20.getMessage().contains("车间「机加车间」内没有类型为 ASSEMBLE 的可用工位"),
                "说明要点名车间与类型，实际：" + op20.getMessage());
        assertTrue(items.stream().noneMatch(i -> Long.valueOf(ST_B_ASM).equals(i.getStationId())),
                "装配车间有装配工位也不能用");
    }

    @Test
    @DisplayName("车间内工位全部停用：不跨车间兜底，两道工序都未排并说明原因")
    void downStationsInWorkshopDoNotFallBack() {
        jdbc.update("UPDATE base_station SET status = 'DOWN' WHERE id IN (?, ?)", ST_A1, ST_A2);
        ApsPlanView plan = plan(createOrder(1));
        List<ApsItemView> items = plan.getItems();
        assertEquals(2, items.size());
        items.forEach(i -> {
            assertEquals("UNSCHEDULED", i.getItemStatus(), "机加车间没工位了，不能排到装配车间");
            assertNull(i.getStationId());
            assertTrue(i.getMessage().contains("车间「机加车间」内没有类型为 CNC 的可用工位"),
                    "实际：" + i.getMessage());
        });
    }

    @Test
    @DisplayName("工序不绑车间：仍是全厂按类型挑（装配车间的工位也能用）")
    void nullWorkshopKeepsGlobalBehavior() {
        jdbc.update("UPDATE base_operation SET workshop_id = NULL");
        jdbc.update("UPDATE base_station SET status = 'DOWN' WHERE id = ?", ST_A2);
        apsService.apply(plan(createOrder(1)).getPlanId());
        // ST-A1 占 08:00-10:00；不限车间时新单可以用装配车间的 ST-B
        ApsPlanView second = plan(createOrder(1));
        List<Map<String, Object>> rows = items(second.getPlanId());
        rows.forEach(r -> assertEquals(ST_B, ((Number) r.get("station_id")).longValue(),
                "不限车间就该回到全厂资源池"));
    }

    @Test
    @DisplayName("首选工位在别的车间：以车间约束为准，忽略首选")
    void preferredStationOutsideWorkshopIgnored() {
        jdbc.update("UPDATE base_operation SET default_station_id = ? WHERE id = ?", ST_B, OP10);
        ApsPlanView plan = plan(createOrder(1));
        ApsItemView op10 = plan.getItems().stream().filter(i -> i.getSeq() == 10).findFirst().orElseThrow();
        assertEquals(ST_A1, Long.valueOf(op10.getStationId()), "车间是物理约束，首选只是偏好");
    }

    @Test
    @DisplayName("工序写不存在的车间：创建报 10001")
    void unknownWorkshopRejected() {
        Operation op = new Operation();
        op.setRoutingId(RT);
        op.setSeq(30);
        op.setCode("OP30");
        op.setName("磨削");
        op.setStationType("CNC");
        op.setWorkshopId(999_999_999L);
        BusinessException ex = assertThrows(BusinessException.class, () -> operationController.create(op));
        assertEquals(10001, ex.getCode());
        assertTrue(ex.getMessage().contains("车间不存在"));
    }

    @Test
    @DisplayName("PUT 传空车间要真的清空（updateById 会跳过 null）")
    void clearingWorkshopTakesEffect() {
        Operation update = new Operation();
        update.setSeq(10);
        update.setName("车削");
        update.setStationType("CNC");
        update.setWorkshopId(null);
        operationController.update(OP10, update);
        Object workshopId = jdbc.queryForObject(
                "SELECT workshop_id FROM base_operation WHERE id = ?", Object.class, OP10);
        assertNull(workshopId, "清空车间必须落库，否则界面清掉了、排程还在按旧车间挑");
    }
    // ---------------------------------------------------------------- 夹具

    private void station(Long id, String code, String name, String type, Long lineId, String status) {
        jdbc.update("INSERT INTO base_station (id, tenant_id, doc_no, line_id, code, name, station_type, "
                        + "status, capacity, version, deleted) VALUES (?, 1, ?, ?, ?, ?, ?, ?, 1, 0, FALSE)",
                id, code, lineId, code, name, type, status);
    }

    private void operation(Long id, int seq, String code, String name, String type, Long workshopId) {
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "station_type, std_minutes, workshop_id, status, version, deleted) "
                        + "VALUES (?, 1, ?, ?, ?, ?, ?, ?, 60, ?, 'ENABLED', 0, FALSE)",
                id, code, RT, seq, code, name, type, workshopId);
    }

    private WorkOrder createOrder(int qty) {
        WorkOrder order = new WorkOrder();
        order.setProductMaterialId(MAT);
        order.setRoutingId(RT);
        order.setPlanQty(BigDecimal.valueOf(qty));
        order.setPriority(5);
        order.setDueTime(LocalDateTime.of(2026, 12, 31, 17, 0));
        return workOrderService.create(order);
    }

    private ApsPlanView plan(WorkOrder order) {
        ApsPlanRequest request = new ApsPlanRequest();
        request.setWorkOrderIds(List.of(order.getId()));
        request.setAnchorTime(ANCHOR);
        request.setDirection("FORWARD");
        return apsService.preview(request);
    }

    private List<Map<String, Object>> items(Long planId) {
        return jdbc.queryForList("SELECT seq, station_id, plan_start_time, plan_end_time "
                + "FROM wo_schedule_plan_item WHERE plan_id = ? ORDER BY seq", planId);
    }

    private static LocalDateTime ts(Object value) {
        if (value instanceof java.sql.Timestamp stamp) {
            return stamp.toLocalDateTime();
        }
        return (LocalDateTime) value;
    }
}
