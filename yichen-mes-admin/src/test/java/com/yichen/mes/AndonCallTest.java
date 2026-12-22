package com.yichen.mes;

import com.yichen.mes.base.entity.Operation;
import com.yichen.mes.base.entity.Routing;
import com.yichen.mes.base.entity.Station;
import com.yichen.mes.base.mapper.OperationMapper;
import com.yichen.mes.base.mapper.RoutingMapper;
import com.yichen.mes.base.mapper.StationMapper;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.execution.dto.AndonBoardView;
import com.yichen.mes.execution.entity.ExceptionEvent;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.job.AndonEscalationJob;
import com.yichen.mes.execution.mapper.ExceptionEventMapper;
import com.yichen.mes.execution.service.ExceptionEventService;
import com.yichen.mes.execution.service.WorkOrderService;
import com.yichen.mes.execution.support.AndonSla;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M32 安灯呼叫：14 例（设计文档 docs/andon-call-design.md §7）。
 * <p>
 * 覆盖三件事：① 呼叫能建成（工位级 / 工单级）且负例挡得住；② 认领-关闭状态机（含 OPEN 直关、
 * 首次认领落响应人、升级后可继续处理）；③ 看板口径（排序、overdue 现算、MTTA/MTTR 分母）。
 * <p>
 * 升级任务的自动调度在 application-test.yml 里被推到 1 小时后，用例自己调 {@link AndonEscalationJob#run()}，
 * 避免后台任务把造好的「超时未处理」行提前改成 ESCALATED。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AndonCallTest extends PostgresIntegrationTest {

    @Autowired private ExceptionEventService exceptionService;
    @Autowired private ExceptionEventMapper eventMapper;
    @Autowired private AndonEscalationJob escalationJob;
    @Autowired private AndonSla sla;
    @Autowired private StationMapper stationMapper;
    @Autowired private RoutingMapper routingMapper;
    @Autowired private OperationMapper operationMapper;
    @Autowired private WorkOrderService orderService;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        SecurityContextHolder.clearContext();
    }

    // ------------------------------------------------------------------ 1-5 建单

    @Test
    @Order(1)
    void stationOnlyCallWithoutWorkOrder() {
        Station station = newStation("ST-ANDON-1");

        ExceptionEvent event = new ExceptionEvent();
        event.setStationId(station.getId());
        event.setType("MATERIAL_SHORTAGE");
        event.setSource("MANUAL");
        event.setDescription("3 号线工位缺 M8 螺栓");
        ExceptionEvent saved = exceptionService.open(event);

        assertNotNull(saved.getId());
        assertEquals("OPEN", saved.getStatus());
        assertEquals("MANUAL", saved.getSource());
        assertEquals(station.getId(), eventMapper.selectById(saved.getId()).getStationId());
        assertNull(eventMapper.selectById(saved.getId()).getWorkOrderId(), "工位级呼叫没有工单");

        // 内部链路不传 source 时按 AUTO 处理（系统自动链路：缺料/倒冲/采集停机）
        ExceptionEvent auto = new ExceptionEvent();
        auto.setStationId(station.getId());
        auto.setType("BACKFLUSH_FAILED");
        assertEquals("AUTO", exceptionService.open(auto).getSource());
    }

    @Test
    @Order(2)
    void workOrderOnlyCallWithoutStation() {
        Long orderId = newWorkOrder();

        ExceptionEvent event = new ExceptionEvent();
        event.setWorkOrderId(orderId);
        event.setType("EQUIPMENT_DOWN");
        event.setSource("AUTO");
        ExceptionEvent saved = exceptionService.open(event);

        assertEquals("OPEN", saved.getStatus());
        assertNull(saved.getStationId(), "工单级事件可以没有工位");
        assertEquals(orderId, eventMapper.selectById(saved.getId()).getWorkOrderId());
    }

    @Test
    @Order(3)
    void callRequiresWorkOrderOrStation() {
        ExceptionEvent event = new ExceptionEvent();
        event.setType("OTHER");
        event.setSource("MANUAL");
        BusinessException ex = assertBiz(() -> exceptionService.open(event), ErrorCode.PARAM_ERROR);
        assertTrue(ex.getMessage().contains("工单或工位"), "文案要告诉用户缺什么：" + ex.getMessage());
        assertEquals(0, countAll());
    }

    @Test
    @Order(4)
    void manualCallRejectsSystemOnlyType() {
        Station station = newStation("ST-ANDON-4");
        ExceptionEvent event = new ExceptionEvent();
        event.setStationId(station.getId());
        event.setType("BACKFLUSH_FAILED");
        event.setSource("MANUAL");
        BusinessException ex = assertBiz(() -> exceptionService.open(event), ErrorCode.PARAM_ERROR);
        assertTrue(ex.getMessage().contains("人工呼叫只支持"), "报错要列出可选范围：" + ex.getMessage());
        assertEquals(0, countAll());
    }

    @Test
    @Order(5)
    void unknownStationOrWorkOrderRejected() {
        assertBiz(() -> exceptionService.open(callAtStation(999_999L, "OTHER")), ErrorCode.NOT_FOUND);

        ExceptionEvent noOrder = new ExceptionEvent();
        noOrder.setWorkOrderId(999_999L);
        noOrder.setType("OTHER");
        noOrder.setSource("AUTO");
        assertBiz(() -> exceptionService.open(noOrder), ErrorCode.NOT_FOUND);

        assertEquals(0, countAll(), "校验失败不能落库");
    }

    // ------------------------------------------------------------------ 6-8 状态机

    @Test
    @Order(6)
    void firstProcessWritesResponderAndTime() {
        Station station = newStation("ST-ANDON-6");
        Long id = exceptionService.open(callAtStation(station.getId(), "QUALITY_ISSUE")).getId();

        // 模拟登录态：process 用 SecurityUtils.currentUserId() 记响应人
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(888L, null, List.of()));

        exceptionService.process(id);

        ExceptionEvent after = eventMapper.selectById(id);
        assertEquals("PROCESSING", after.getStatus());
        assertNotNull(after.getRespondedAt(), "首次认领必须记响应时间，否则 MTTA 永远算不出来");
        assertEquals(888L, after.getRespondedBy(), "响应人要独立落列：关闭时 updated_by 会被覆盖");
    }

    @Test
    @Order(7)
    void secondProcessRejectedAndResponseTimeUntouched() {
        Station station = newStation("ST-ANDON-7");
        Long id = exceptionService.open(callAtStation(station.getId(), "OTHER")).getId();

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(777L, null, List.of()));
        exceptionService.process(id);
        LocalDateTime first = eventMapper.selectById(id).getRespondedAt();
        assertNotNull(first);

        // 现场会重复点「认领」：状态机对同状态迁移幂等放行（States.assertTransition from==to 直接返回），
        // 但响应时间与响应人只认第一次，否则 MTTA 会随着重复点击越变越小
        exceptionService.process(id);

        ExceptionEvent after = eventMapper.selectById(id);
        assertEquals("PROCESSING", after.getStatus(), "重复认领不能让状态倒退");
        assertEquals(first, after.getRespondedAt(), "重复认领不能改写响应时间");
        assertEquals(777L, after.getRespondedBy());
    }

    @Test
    @Order(8)
    void closeDirectlyFromOpenAndResolutionRequired() {
        Station station = newStation("ST-ANDON-8");
        Long id = exceptionService.open(callAtStation(station.getId(), "OTHER")).getId();

        assertBiz(() -> exceptionService.close(id, "  "), ErrorCode.PARAM_ERROR);

        // 误报不必先点「处理中」
        exceptionService.close(id, "误报，来料已找到");
        ExceptionEvent after = eventMapper.selectById(id);
        assertEquals("CLOSED", after.getStatus());
        assertNotNull(after.getClosedAt());
        assertEquals("误报，来料已找到", after.getResolution());
        assertNull(after.getRespondedAt(), "没认领就关闭：MTTA 不该被伪造出响应时间");
    }

    // ------------------------------------------------------------------ 9-10 超时升级

    @Test
    @Order(9)
    void escalationJobOnlyEscalatesOverdue() {
        Station station = newStation("ST-ANDON-9");
        Long overdue = exceptionService.open(callAtStation(station.getId(), "MATERIAL_SHORTAGE")).getId();
        Long fresh = exceptionService.open(callAtStation(station.getId(), "MATERIAL_SHORTAGE")).getId();

        // 阈值 +1 分钟，确保越过边界
        backdateCreated(overdue, sla.of("MATERIAL_SHORTAGE") + 1L);

        escalationJob.run();

        ExceptionEvent escalated = eventMapper.selectById(overdue);
        assertEquals("ESCALATED", escalated.getStatus());
        assertNotNull(escalated.getEscalatedAt(), "升级要留痕时间，否则报表分不清「升级过」和「一直没人管」");

        ExceptionEvent untouched = eventMapper.selectById(fresh);
        assertEquals("OPEN", untouched.getStatus(), "没超时的不许动");
        assertNull(untouched.getEscalatedAt());
    }

    @Test
    @Order(10)
    void escalatedCanStillBeProcessedOrClosed() {
        Station station = newStation("ST-ANDON-10");
        Long toProcess = exceptionService.open(callAtStation(station.getId(), "DOWNTIME")).getId();
        Long toClose = exceptionService.open(callAtStation(station.getId(), "DOWNTIME")).getId();
        markEscalated(toProcess);
        markEscalated(toClose);

        exceptionService.process(toProcess);
        assertEquals("PROCESSING", eventMapper.selectById(toProcess).getStatus());

        exceptionService.close(toClose, "已通知设备科到场");
        assertEquals("CLOSED", eventMapper.selectById(toClose).getStatus(), "升级后直接关闭要允许，现场不会按状态机点按钮");
    }

    // ------------------------------------------------------------------ 11-13 看板

    @Test
    @Order(11)
    void boardListsLongestWaitingFirstAndFlagsOverdue() {
        Station station = newStation("ST-ANDON-11");
        Long oldest = exceptionService.open(callAtStation(station.getId(), "MATERIAL_SHORTAGE")).getId();
        Long newer = exceptionService.open(callAtStation(station.getId(), "CHANGEOVER")).getId();
        Long closed = exceptionService.open(callAtStation(station.getId(), "OTHER")).getId();

        backdateCreated(oldest, sla.of("MATERIAL_SHORTAGE") + 5L);
        backdateCreated(newer, 1L);
        exceptionService.close(closed, "已处理");

        AndonBoardView board = exceptionService.board(station.getId());

        List<AndonBoardView.Call> open = board.getOpen();
        assertEquals(2, open.size(), "已关闭的不进未关闭列表");
        assertEquals(oldest, open.get(0).getId(), "等待最久的排最前，现场先看它");
        assertEquals(newer, open.get(1).getId());

        assertTrue(open.get(0).isOverdue(), "超过缺料 SLA 应标 overdue");
        assertFalse(open.get(1).isOverdue());
        assertEquals(1, board.getOverdue());
        assertEquals("缺料", open.get(0).getTypeLabel(), "中文名由后端给，前端不硬编码码表");
        assertEquals("ST-ANDON-11", open.get(0).getStationName());
    }

    @Test
    @Order(12)
    void boardCountersMatchData() {
        Station station = newStation("ST-ANDON-12");
        exceptionService.open(callAtStation(station.getId(), "OTHER"));
        exceptionService.open(callAtStation(station.getId(), "OTHER"));
        Long processing = exceptionService.open(callAtStation(station.getId(), "QUALITY_ISSUE")).getId();
        Long closed = exceptionService.open(callAtStation(station.getId(), "OTHER")).getId();
        Long escalated = exceptionService.open(callAtStation(station.getId(), "DOWNTIME")).getId();
        exceptionService.process(processing);
        exceptionService.close(closed, "已换刀");
        markEscalated(escalated);

        AndonBoardView board = exceptionService.board(null);

        assertEquals(2, board.getUnresponded());
        assertEquals(1, board.getProcessing());
        assertEquals(1, board.getEscalated());
        assertEquals(1, board.getClosedToday());
        assertEquals(sla.snapshot(), board.getSlaMinutes(), "阈值快照要透给前端显示文案");

        Map<String, Integer> byType = board.getByType().stream()
                .collect(java.util.stream.Collectors.toMap(AndonBoardView.Group::getKey,
                        AndonBoardView.Group::getCalls));
        assertEquals(3, byType.get("OTHER"), "按类型分组含已关闭的今日呼叫");
        assertEquals(1, byType.get("DOWNTIME"));

        List<AndonBoardView.Group> byStation = board.getByStation();
        assertEquals(1, byStation.size(), "没有工位的历史事件不塞「未指定工位」，否则与总数对不上");
        assertEquals(5, byStation.get(0).getCalls());
    }

    @Test
    @Order(13)
    void mttaAndMttrOnlyCountAnsweredRows() {
        Station station = newStation("ST-ANDON-13");
        Long answered = exceptionService.open(callAtStation(station.getId(), "OTHER")).getId();
        exceptionService.open(callAtStation(station.getId(), "OTHER"));  // 没人管，不能进分母

        backdateCreated(answered, 60L);
        // 60 分钟前开的：30 分钟响应、40 分钟关闭（直接按 created_time 相对量算，免得受用例耗时影响）
        jdbc.update("UPDATE wo_exception_event SET responded_at = created_time + INTERVAL '30 minutes', "
                + "closed_at = created_time + INTERVAL '40 minutes', status = 'CLOSED', resolution = '已处理' "
                + "WHERE id = ?", answered);

        AndonBoardView board = exceptionService.board(null);

        assertNotNull(board.getMttaMinutes());
        assertEquals(0, new BigDecimal("30.0").compareTo(board.getMttaMinutes()),
                "MTTA 只算已响应的行，实际=" + board.getMttaMinutes());
        assertNotNull(board.getMttrMinutes());
        assertEquals(0, new BigDecimal("40.0").compareTo(board.getMttrMinutes()),
                "MTTR 只算已关闭的行，实际=" + board.getMttrMinutes());
        assertEquals(1, board.getClosedToday());
    }

    // ------------------------------------------------------------------ 14 类型范围

    @Test
    @Order(14)
    void unknownTypeOnlyRejectedForManualCalls() {
        Station station = newStation("ST-ANDON-14");

        ExceptionEvent manual = new ExceptionEvent();
        manual.setStationId(station.getId());
        manual.setType("FOO");
        manual.setSource("MANUAL");
        BusinessException ex = assertBiz(() -> exceptionService.open(manual), ErrorCode.PARAM_ERROR);
        assertTrue(ex.getMessage().contains("MATERIAL_SHORTAGE"), "报错要带可选码值：" + ex.getMessage());

        // AUTO 不受白名单限制：历史值与内部结论类事件（EQUIPMENT_DOWN 等）必须仍能写入
        ExceptionEvent auto = new ExceptionEvent();
        auto.setStationId(station.getId());
        auto.setType("FOO");
        auto.setSource("AUTO");
        assertEquals("FOO", exceptionService.open(auto).getType());

        // 来源本身也要校验，避免脏值进库让看板分组出现幽灵来源
        ExceptionEvent badSource = new ExceptionEvent();
        badSource.setStationId(station.getId());
        badSource.setType("OTHER");
        badSource.setSource("ROBOT");
        assertBiz(() -> exceptionService.open(badSource), ErrorCode.PARAM_ERROR);
    }

    // ------------------------------------------------------------------ 造数与工具

    private Station newStation(String code) {
        Station station = new Station();
        station.setLineId(1L);
        station.setCode(code);
        station.setName(code);
        station.setStationType("ASSEMBLE");
        station.setIsKeyStation(false);
        station.setStatus("IDLE");
        station.setCapacity(1);
        stationMapper.insert(station);
        return station;
    }

    private Long newWorkOrder() {
        Routing routing = new Routing();
        routing.setCode("RT-ANDON-" + System.nanoTime());
        routing.setName("安灯测试路线");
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
        order.setPlanQty(new BigDecimal("10"));
        return orderService.create(order).getId();
    }

    private ExceptionEvent callAtStation(Long stationId, String type) {
        ExceptionEvent event = new ExceptionEvent();
        event.setStationId(stationId);
        event.setType(type);
        event.setSource("MANUAL");
        return event;
    }

    /** 把创建时间往前挪（模拟「已经等了 N 分钟」）：MetaObjectHandler 会覆盖实体上的 createdTime，只能直改库 */
    private void backdateCreated(Long id, long minutesAgo) {
        jdbc.update("UPDATE wo_exception_event SET created_time = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now().minusMinutes(minutesAgo)), id);
    }

    private void markEscalated(Long id) {
        jdbc.update("UPDATE wo_exception_event SET status = 'ESCALATED', escalated_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)), id);
    }

    private long countAll() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM wo_exception_event WHERE deleted = FALSE", Long.class);
    }

    private BusinessException assertBiz(Runnable action, ErrorCode code) {
        BusinessException ex = assertThrows(BusinessException.class, action::run);
        assertEquals(code.getCode(), ex.getCode(), "错误码不符: " + ex.getCode() + " " + ex.getMessage());
        return ex;
    }
}
