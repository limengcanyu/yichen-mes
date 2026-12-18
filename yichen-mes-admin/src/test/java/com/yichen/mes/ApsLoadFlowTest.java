package com.yichen.mes;

import com.yichen.mes.common.BusinessException;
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
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M23-APS3A 产能负荷图：与排程占用同源（APPLIED + SCHEDULED、排除完工/取消）。
 *
 * <p>夹具：一张工单两道工序（各 10 分钟/件），一台 CNC 工位，默认日历周一至周五 08:00-16:00（480 分钟）。
 * 锚点固定 2026-12-21（周一）08:00，所以 6 件 = 120 分钟全部落在周一。
 */
class ApsLoadFlowTest extends PostgresIntegrationTest {

    private static final Long MAT = 9_950_001L;
    private static final Long RT = 9_950_010L;
    private static final Long OP10 = 9_950_011L;
    private static final Long OP20 = 9_950_012L;
    private static final Long ST_CNC = 9_950_021L;
    private static final Long CAL = 9_950_030L;

    private static final LocalDateTime ANCHOR = LocalDateTime.of(2026, 12, 21, 8, 0);
    private static final LocalDate MON = LocalDate.of(2026, 12, 21);
    private static final LocalDate TUE = LocalDate.of(2026, 12, 22);

    @Autowired private ApsScheduleService apsService;
    @Autowired private ApsLoadService loadService;
    @Autowired private WorkOrderService workOrderService;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        jdbc.update("INSERT INTO md_material (id, tenant_id, erp_material_id, code, name, unit, "
                + "version, deleted) VALUES (?, 1, ?, 'APS3-P', '负荷产品', '台', 0, FALSE)", MAT, MAT);
        jdbc.update("INSERT INTO base_routing (id, tenant_id, doc_no, code, name, route_version, "
                        + "product_material_id, status, version, deleted) "
                        + "VALUES (?, 1, 'RT-APS3', 'RT-APS3', '负荷路线', '1.0', ?, 'ACTIVE', 0, FALSE)",
                RT, MAT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "station_type, std_minutes, status, version, deleted) "
                        + "VALUES (?, 1, 'OP-APS3-10', ?, 10, 'OP10', '车削', 'CNC', 10, 'ENABLED', 0, FALSE)",
                OP10, RT);
        jdbc.update("INSERT INTO base_operation (id, tenant_id, doc_no, routing_id, seq, code, name, "
                        + "station_type, std_minutes, status, version, deleted) "
                        + "VALUES (?, 1, 'OP-APS3-20', ?, 20, 'OP20', '铣削', 'CNC', 10, 'ENABLED', 0, FALSE)",
                OP20, RT);
        jdbc.update("INSERT INTO base_station (id, tenant_id, doc_no, line_id, code, name, station_type, "
                        + "status, version, deleted) VALUES (?, 1, 'ST-APS3', 1, 'ST-APS3', '数控A', 'CNC', "
                        + "'IDLE', 0, FALSE)", ST_CNC);
        jdbc.update("INSERT INTO base_calendar (id, tenant_id, doc_no, code, name, work_days, day_start, "
                        + "day_minutes, is_default, status, version, deleted) "
                        + "VALUES (?, 1, 'CAL-APS3', 'CAL-APS3', '标准白班', '1111100', '08:00', 480, TRUE, "
                        + "'ENABLED', 0, FALSE)", CAL);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("预览不占产能：只出 PREVIEW 方案时负荷全 0")
    void previewDoesNotCount() {
        WorkOrder order = createOrder(6);
        ApsPlanView preview = preview(List.of(order.getId()));
        assertEquals("PREVIEW", preview.getPlanStatus());

        ApsLoadView view = load(MON, TUE);
        assertEquals(0, loadOf(view, MON), "预览只是「如果这样排会怎样」，不能假装已经占了产能");
        assertEquals(0, view.getTotalLoadMinutes());
        assertFalse(cell(view, MON).getFull());
    }

    @Test
    @DisplayName("应用后计入：两道各 60 分钟 → 周一负荷 120")
    void appliedCounts() {
        WorkOrder order = createOrder(6);
        ApsPlanView preview = preview(List.of(order.getId()));
        apsService.apply(preview.getPlanId());

        ApsLoadView view = load(MON, TUE);
        assertEquals(120, loadOf(view, MON));
        assertEquals(480, cell(view, MON).getCapacityMinutes());
        assertEquals(0, new BigDecimal("0.25").compareTo(cell(view, MON).getUtilization()),
                "120 / 480 = 0.25");
        assertEquals(0, loadOf(view, TUE), "周二没排东西");
    }

    @Test
    @DisplayName("多单累加：两张单依次应用 → 同一天负荷相加")
    void sumsAcrossOrders() {
        WorkOrder a = createOrder(6);
        WorkOrder b = createOrder(6);
        apsService.apply(preview(List.of(a.getId())).getPlanId());
        apsService.apply(preview(List.of(b.getId())).getPlanId());

        assertEquals(240, loadOf(load(MON, TUE), MON));
    }

    @Test
    @DisplayName("跨天摊开：30 件 = 600 分钟 → 周一 480 + 周二 120，合计等于工序分钟")
    void splitsAcrossDays() {
        WorkOrder order = createOrder(30);
        apsService.apply(preview(List.of(order.getId())).getPlanId());

        ApsLoadView view = load(MON, TUE);
        assertEquals(480, loadOf(view, MON), "周一整班排满");
        assertEquals(120, loadOf(view, TUE), "剩下 2 小时落到周二");
        assertEquals(600, view.getTotalLoadMinutes());
        assertTrue(cell(view, MON).getFull(), "480 / 480 就是排满");
        assertFalse(cell(view, TUE).getFull());
        assertEquals(1, view.getFullCells());
    }

    @Test
    @DisplayName("完工释放产能：工单完工后不再计入负荷")
    void completedOrderReleased() {
        WorkOrder order = createOrder(6);
        apsService.apply(preview(List.of(order.getId())).getPlanId());
        jdbc.update("UPDATE wo_order SET status = 'COMPLETED' WHERE id = ?", order.getId());

        assertEquals(0, loadOf(load(MON, TUE), MON), "货做完了，产能就该释放");
    }

    @Test
    @DisplayName("取代不翻倍：重排后旧方案 SUPERSEDED → 只算新方案那一份")
    void supersededPlanNotDoubleCounted() {
        WorkOrder order = createOrder(6);
        apsService.apply(preview(List.of(order.getId())).getPlanId());
        apsService.apply(preview(List.of(order.getId())).getPlanId());

        assertEquals(120, loadOf(load(MON, TUE), MON),
                "两张 APPLIED 都在明细里的话会算成 240——同一张单排两次不该翻倍");
    }

    @Test
    @DisplayName("区间上限：超过 62 天报参数错误")
    void rangeTooWideRejected() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> load(MON, MON.plusDays(62)));
        assertEquals(10001, ex.getCode());
        assertTrue(ex.getMessage().contains("62"));
    }

    @Test
    @DisplayName("工位筛选：指定工位只返回它，未知工位报 10004")
    void stationFilter() {
        WorkOrder order = createOrder(6);
        apsService.apply(preview(List.of(order.getId())).getPlanId());

        ApsLoadView one = loadService.load(MON, TUE, ST_CNC);
        assertNotNull(one);
        assertEquals(2, one.getCells().size(), "两天 × 一台工位");
        assertTrue(one.getCells().stream().allMatch(c -> ST_CNC.equals(c.getStationId())));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> loadService.load(MON, TUE, 9_959_999L));
        assertEquals(10004, ex.getCode());
    }

    @Test
    @DisplayName("非工作日不出行：区间含周末时只有工作日有格子")
    void weekendHasNoCell() {
        // 2026-12-18 周五 → 12-21 周一，中间两天是周末
        ApsLoadView view = loadService.load(LocalDate.of(2026, 12, 18), MON, (Long) null);
        List<LocalDate> dates = view.getCells().stream().map(ApsLoadCell::getDate).distinct().toList();
        assertEquals(List.of(LocalDate.of(2026, 12, 18), MON), dates);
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

    private ApsPlanView preview(List<Long> workOrderIds) {
        ApsPlanRequest request = new ApsPlanRequest();
        request.setWorkOrderIds(workOrderIds);
        request.setAnchorTime(ANCHOR);
        request.setDirection("FORWARD");
        return apsService.preview(request);
    }

    private ApsLoadView load(LocalDate from, LocalDate to) {
        return loadService.load(from, to, (Long) null);
    }

    private ApsLoadCell cell(ApsLoadView view, LocalDate date) {
        return view.getCells().stream().filter(c -> date.equals(c.getDate())).findFirst()
                .orElseThrow(() -> new AssertionError("没有这一天的格子：" + date));
    }

    private long loadOf(ApsLoadView view, LocalDate date) {
        return cell(view, date).getLoadMinutes();
    }
}
