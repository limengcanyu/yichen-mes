package com.yichen.mes;

import com.yichen.mes.collector.dto.ChannelProbeResult;
import com.yichen.mes.collector.dto.ChannelRequest;
import com.yichen.mes.collector.dto.ChannelView;
import com.yichen.mes.collector.dto.CollectorDeviceRequest;
import com.yichen.mes.collector.dto.DeviceWithSecret;
import com.yichen.mes.collector.dto.PointRequest;
import com.yichen.mes.collector.dto.PointView;
import com.yichen.mes.collector.entity.DevPoint;
import com.yichen.mes.collector.mapper.DevPointMapper;
import com.yichen.mes.collector.service.CollectorChannelService;
import com.yichen.mes.collector.service.CollectorDeviceService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.support.ModbusTestServer;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M33 采集通道与点位：MES 主动读 PLC → 转成 COUNT/SCRAP/STATE → 交既有 ingest。
 *
 * 覆盖三条不变量：读不到的点跳过（不当 0）、DELTA 第一次只记基线、状态连续两次才落信号。
 * 协议路径用自写最小从站（{@link ModbusTestServer}）验真实帧；其余用例走 SIM。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CollectorPollTest extends PostgresIntegrationTest {

    private static final Long TENANT = 1L;
    private static final Long EQUIPMENT = 9_960_001L;
    private static final Long STATION = 9_960_002L;
    private static final Long ORDER = 9_960_010L;
    private static final Long TASK = 9_960_011L;

    @Autowired private CollectorChannelService channelService;
    @Autowired private CollectorDeviceService deviceService;
    @Autowired private DevPointMapper pointMapper;

    private Long deviceId;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT);
        jdbc.update("INSERT INTO base_equipment (id, tenant_id, code, name, station_id, status) "
                + "VALUES (?,?,?,?,?,'RUNNING')", EQUIPMENT, TENANT, "EQ-POLL-1", "直采测试设备", STATION);
        CollectorDeviceRequest request = new CollectorDeviceRequest();
        request.setName("直采测试设备");
        request.setEquipmentId(EQUIPMENT);
        request.setStationId(STATION);
        request.setBatchSize(5);
        request.setFlushSeconds(600);
        DeviceWithSecret created = deviceService.create(request);
        deviceId = created.getDevice().getId();
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    // ------------------------------------------------------------------ DELTA

    @Test
    @DisplayName("DELTA 第一次轮询只记基线，不把 PLC 里的历史累计值当成产量")
    void firstPollOnlyRecordsBaseline() {
        Long channelId = simChannel();
        Long pointId = simPoint(channelId, "COUNT", "DELTA", "100", "1");

        ChannelProbeResult result = channelService.pollNow(channelId);

        assertTrue(result.isOk(), result.getMessage());
        assertEquals(0, count("SELECT count(*) FROM dev_signal"), "第一轮不该产生信号");
        // SIM INCREMENT 是「在 simValue 这条已有累计值上再加一个步长」，所以首轮读到 101，
        // 这正好模拟「PLC 里本来就有历史累计值」的场景——它必须被记成基线而不是产量
        assertEquals(0, new BigDecimal("101").compareTo(lastValue(pointId)), "基线应写回 101");
    }

    @Test
    @DisplayName("DELTA 第二轮按差值产出，并落到工序任务的聚合桶")
    void secondPollWritesDeltaIntoBucket() {
        insertRunningTask();
        Long channelId = simChannel();
        simPoint(channelId, "COUNT", "DELTA", "100", "1");

        channelService.pollNow(channelId);          // 基线 100
        ChannelProbeResult second = channelService.pollNow(channelId); // 101

        assertTrue(second.isOk(), second.getMessage());
        assertEquals(1, count("SELECT count(*) FROM dev_signal"));
        assertEquals(0, new BigDecimal("1").compareTo(jdbc.queryForObject(
                "SELECT qty FROM dev_signal LIMIT 1", BigDecimal.class)));
        assertEquals(0, new BigDecimal("1").compareTo(jdbc.queryForObject(
                "SELECT pending_qualified FROM dev_counter LIMIT 1", BigDecimal.class)));
    }

    @Test
    @DisplayName("DELTA 差值乘换算系数：100 → 103、系数 1 记 3 件")
    void deltaUsesDifference() {
        Long channelId = simChannel();
        Long pointId = simPoint(channelId, "COUNT", "DELTA", "100", "1");
        setLastValue(pointId, "100");
        jdbc.update("UPDATE dev_point SET sim_mode = 'FIXED', sim_value = 103 WHERE id = ?", pointId);

        channelService.pollNow(channelId);

        assertEquals(1, count("SELECT count(*) FROM dev_signal"));
        assertEquals(0, new BigDecimal("3").compareTo(jdbc.queryForObject(
                "SELECT qty FROM dev_signal LIMIT 1", BigDecimal.class)));
    }

    @Test
    @DisplayName("DELTA 计数清零（本次小于上次）按本次值计，不算负数")
    void deltaRolloverCountsCurrent() {
        Long channelId = simChannel();
        Long pointId = simPoint(channelId, "COUNT", "DELTA", "0", "1");
        setLastValue(pointId, "103");
        jdbc.update("UPDATE dev_point SET sim_mode = 'FIXED', sim_value = 2 WHERE id = ?", pointId);

        channelService.pollNow(channelId);

        assertEquals(0, new BigDecimal("2").compareTo(jdbc.queryForObject(
                "SELECT qty FROM dev_signal LIMIT 1", BigDecimal.class)));
    }

    @Test
    @DisplayName("DELTA 值没变不产生信号")
    void deltaSameValueNoSignal() {
        Long channelId = simChannel();
        Long pointId = simPoint(channelId, "COUNT", "DELTA", "0", "1");
        setLastValue(pointId, "100");
        jdbc.update("UPDATE dev_point SET sim_mode = 'FIXED', sim_value = 100 WHERE id = ?", pointId);

        channelService.pollNow(channelId);

        assertEquals(0, count("SELECT count(*) FROM dev_signal"));
    }

    // ------------------------------------------------------------------ LEVEL

    @Test
    @DisplayName("LEVEL 只在 0→非 0 边沿计数，保持为 1 不重复产出")
    void levelCountsOnEdgeOnly() {
        Long channelId = simChannel();
        Long pointId = simPoint(channelId, "COUNT", "LEVEL", "1", "2");
        jdbc.update("UPDATE dev_point SET sim_mode = 'FIXED' WHERE id = ?", pointId);

        channelService.pollNow(channelId);   // 边沿：记 2
        channelService.pollNow(channelId);   // 仍是 1：不记

        assertEquals(1, count("SELECT count(*) FROM dev_signal"));
        assertEquals(0, new BigDecimal("2").compareTo(jdbc.queryForObject(
                "SELECT qty FROM dev_signal LIMIT 1", BigDecimal.class)));

        // 脉冲复位后再来一次 → 再记 2
        setLastValue(pointId, "0");
        channelService.pollNow(channelId);
        assertEquals(2, count("SELECT count(*) FROM dev_signal"));
    }

    // ------------------------------------------------------------------ STATE

    @Test
    @DisplayName("STATE 连续两次读到同一新状态才落信号：开区间、设备状态、停机异常都对齐")
    void stateNeedsTwoConfirmations() {
        insertRunningTask();
        Long channelId = simChannel();
        Long pointId = simPoint(channelId, "STATE", "DELTA", "1", "1");
        jdbc.update("UPDATE dev_point SET sim_mode = 'FIXED', state_map = '0=RUNNING,1=DOWN' WHERE id = ?", pointId);

        channelService.pollNow(channelId);   // 第一次：候选，不落
        assertEquals(0, count("SELECT count(*) FROM dev_state_span"), "第一次读到新状态不应落区间");

        channelService.pollNow(channelId);   // 第二次：确认

        assertEquals(1, count("SELECT count(*) FROM dev_state_span"));
        assertEquals("DOWN", jdbc.queryForObject("SELECT state FROM dev_state_span LIMIT 1", String.class));
        assertEquals("DOWN", jdbc.queryForObject(
                "SELECT status FROM base_equipment WHERE id = ?", String.class, EQUIPMENT));
        assertEquals(1, count("SELECT count(*) FROM wo_exception_event WHERE source = 'AUTO'"));
    }

    @Test
    @DisplayName("已确认的同状态不再重复落信号（去抖在库层面生效）")
    void confirmedStateNotRepeated() {
        Long channelId = simChannel();
        Long pointId = simPoint(channelId, "STATE", "DELTA", "1", "1");
        jdbc.update("UPDATE dev_point SET sim_mode = 'FIXED', state_map = '0=RUNNING,1=DOWN' WHERE id = ?", pointId);
        setLastValue(pointId, "1");
        jdbc.update("UPDATE dev_point SET last_stable_state = 'DOWN' WHERE id = ?", pointId);

        channelService.pollNow(channelId);
        channelService.pollNow(channelId);

        assertEquals(0, count("SELECT count(*) FROM dev_signal"), "同状态不该产生新信号");
        assertEquals(0, count("SELECT count(*) FROM dev_state_span"));
    }

    // ------------------------------------------------------------------ 协议

    @Test
    @DisplayName("Modbus TCP 从站：读保持寄存器并按差值产出")
    void modbusReadsHoldingRegister() throws Exception {
        try (ModbusTestServer server = new ModbusTestServer()) {
            server.set(100, 42);
            Long channelId = modbusChannel(server.port());
            PointRequest point = basePoint(channelId, "COUNT");
            point.setAddress("HOLDING:100");
            point.setDataType("UINT16");
            PointView view = channelService.createPoint(point);
            setLastValue(view.getId(), "40");

            ChannelProbeResult result = channelService.pollNow(channelId);

            assertTrue(result.isOk(), result.getMessage());
            assertEquals(0, new BigDecimal("2").compareTo(jdbc.queryForObject(
                    "SELECT qty FROM dev_signal LIMIT 1", BigDecimal.class)));
        }
    }

    @Test
    @DisplayName("连接失败累计到位：连续 3 次置 FAULT，恢复一次回 ACTIVE 且失败数清零")
    void channelFaultsThenRecovers() throws Exception {
        Long channelId = modbusChannel(1);  // 1 端口必然拒绝
        PointRequest point = basePoint(channelId, "COUNT");
        point.setAddress("HOLDING:0");
        channelService.createPoint(point);

        for (int i = 0; i < 3; i++) {
            ChannelProbeResult r = channelService.pollNow(channelId);
            assertFalse(r.isOk(), "连不上时 poll 应返回失败");
        }
        assertEquals("FAULT", jdbc.queryForObject(
                "SELECT status FROM dev_channel WHERE id = ?", String.class, channelId));
        assertEquals(3, count("SELECT fail_count FROM dev_channel WHERE id = " + channelId));
        assertNotNull(jdbc.queryForObject(
                "SELECT last_error FROM dev_channel WHERE id = ?", String.class, channelId));

        try (ModbusTestServer server = new ModbusTestServer()) {
            jdbc.update("UPDATE dev_channel SET port = ? WHERE id = ?", server.port(), channelId);
            ChannelProbeResult ok = channelService.pollNow(channelId);
            assertTrue(ok.isOk(), ok.getMessage());
        }
        assertEquals("ACTIVE", jdbc.queryForObject(
                "SELECT status FROM dev_channel WHERE id = ?", String.class, channelId));
        assertEquals(0, count("SELECT fail_count FROM dev_channel WHERE id = " + channelId));
    }

    // ------------------------------------------------------------------ 配置校验

    @Test
    @DisplayName("配置校验：地址重复、间隔过小、状态点位缺映射、累计值配 BOOL 都被拦")
    void rejectsInvalidConfig() {
        Long channelId = modbusChannel(502);
        PointRequest point = basePoint(channelId, "COUNT");
        point.setAddress("HOLDING:10");
        channelService.createPoint(point);

        PointRequest duplicate = basePoint(channelId, "COUNT");
        duplicate.setAddress("HOLDING:10");
        assertThrows(BusinessException.class, () -> channelService.createPoint(duplicate));

        ChannelRequest fast = new ChannelRequest();
        fast.setName("过快通道");
        fast.setProtocol("SIM");
        fast.setPollIntervalMs(500);
        assertThrows(BusinessException.class, () -> channelService.createChannel(fast));

        PointRequest noMap = basePoint(channelId, "STATE");
        noMap.setAddress("HOLDING:20");
        assertThrows(BusinessException.class, () -> channelService.createPoint(noMap));

        PointRequest boolDelta = basePoint(channelId, "COUNT");
        boolDelta.setAddress("HOLDING:30");
        boolDelta.setDataType("BOOL");
        boolDelta.setCounterMode("DELTA");
        assertThrows(BusinessException.class, () -> channelService.createPoint(boolDelta));
    }

    // ------------------------------------------------------------------ 造数

    private Long simChannel() {
        ChannelRequest request = new ChannelRequest();
        request.setName("SIM-" + System.nanoTime());
        request.setProtocol("SIM");
        request.setPollIntervalMs(1000);
        ChannelView view = channelService.createChannel(request);
        return view.getId();
    }

    private Long modbusChannel(int port) {
        ChannelRequest request = new ChannelRequest();
        request.setName("PLC-" + System.nanoTime());
        request.setProtocol("MODBUS_TCP");
        request.setHost("127.0.0.1");
        request.setPort(port);
        request.setTimeoutMs(800);
        request.setPollIntervalMs(1000);
        ChannelView view = channelService.createChannel(request);
        return view.getId();
    }

    /** 建一个 SIM 点位：simValue 为起点、pulseQty 为步长/脉冲数量 */
    private Long simPoint(Long channelId, String semantic, String mode, String simValue, String pulseQty) {
        PointRequest request = basePoint(channelId, semantic);
        request.setAddress("SIM:" + System.nanoTime());
        request.setCounterMode(mode);
        request.setSimMode("INCREMENT");
        request.setSimValue(new BigDecimal(simValue));
        request.setPulseQty(new BigDecimal(pulseQty));
        if ("STATE".equals(semantic)) {
            request.setStateMap("0=RUNNING,1=DOWN");
            request.setSimMode("TOGGLE");
        }
        PointView view = channelService.createPoint(request);
        return view.getId();
    }

    private PointRequest basePoint(Long channelId, String semantic) {
        PointRequest request = new PointRequest();
        request.setChannelId(channelId);
        request.setCollectorDeviceId(deviceId);
        request.setSemantic(semantic);
        request.setAddress("HOLDING:0");
        request.setDataType("UINT16");
        request.setCounterMode("DELTA");
        request.setName(semantic + "-" + System.nanoTime());
        return request;
    }

    private void insertRunningTask() {
        jdbc.update("INSERT INTO wo_order (id, tenant_id, doc_no, routing_id, plan_qty, produced_qty, scrap_qty, status) "
                + "VALUES (?,?,?,?,?,0,0,'IN_PROGRESS')", ORDER, TENANT, "WO-POLL-TEST", 1L, new BigDecimal("100"));
        jdbc.update("INSERT INTO wo_operation_task (id, tenant_id, work_order_id, operation_id, seq, station_id, "
                + "equipment_id, plan_qty, qualified_qty, scrap_qty, status) VALUES (?,?,?,?,1,?,?,?,0,0,'IN_PROGRESS')",
                TASK, TENANT, ORDER, 1L, STATION, EQUIPMENT, new BigDecimal("50"));
        jdbc.update("INSERT INTO wo_operation_task (id, tenant_id, work_order_id, operation_id, seq, plan_qty, "
                + "qualified_qty, scrap_qty, status) VALUES (?,?,?,?,2,?,0,0,'PENDING')",
                TASK + 1, TENANT, ORDER, 2L, new BigDecimal("50"));
    }

    private void setLastValue(Long pointId, String value) {
        jdbc.update("UPDATE dev_point SET last_value = ? WHERE id = ?", new BigDecimal(value), pointId);
        DevPoint point = pointMapper.selectById(pointId);
        assertNotNull(point);
    }

    private BigDecimal lastValue(Long pointId) {
        return jdbc.queryForObject("SELECT last_value FROM dev_point WHERE id = ?", BigDecimal.class, pointId);
    }

    private int count(String sql) {
        Integer value = jdbc.queryForObject(sql, Integer.class);
        return value == null ? 0 : value;
    }

    /** 让 IDE/编译期能看见 List 的使用（PointView 列表在断言里未直接用，保留导入语义） */
    @SuppressWarnings("unused")
    private List<PointView> points(Long channelId) {
        return channelService.listPoints(channelId);
    }
}
