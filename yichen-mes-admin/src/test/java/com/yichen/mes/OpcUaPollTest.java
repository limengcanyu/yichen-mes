package com.yichen.mes;

import com.yichen.mes.collector.dto.ChannelProbeResult;
import com.yichen.mes.collector.dto.ChannelRequest;
import com.yichen.mes.collector.dto.ChannelView;
import com.yichen.mes.collector.dto.CollectorDeviceRequest;
import com.yichen.mes.collector.dto.DeviceWithSecret;
import com.yichen.mes.collector.dto.PointRequest;
import com.yichen.mes.collector.poll.ChannelConfig;
import com.yichen.mes.collector.poll.OpcUaConnectionPool;
import com.yichen.mes.collector.poll.OpcUaProtocolClient;
import com.yichen.mes.collector.poll.PointConfig;
import com.yichen.mes.collector.service.CollectorChannelService;
import com.yichen.mes.collector.service.CollectorDeviceService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.support.OpcUaTestServer;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M34 OPC-UA 适配：真 Server（Milo sdk-server）→ 真客户端 → 通道/点位 → 轮询 → 库内信号。
 *
 * <p>与 M33 的 {@link com.yichen.mes.support.ModbusTestServer} 同一口径：不 mock 协议层。
 * 覆盖设计文档 D3（自愈重试）、D5（Variant 转数值）、D6（质量位非 Good 视同没读到）、
 * D7（单点失败不升通道失败），以及「连接复用、断线进 FAULT、恢复回 ACTIVE」。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OpcUaPollTest extends PostgresIntegrationTest {

    private static final Long TENANT = 1L;
    private static final Long EQUIPMENT = 9_970_001L;
    private static final Long STATION = 9_970_002L;
    private static final Long ORDER = 9_970_010L;
    private static final Long TASK = 9_970_011L;

    @Autowired private CollectorChannelService channelService;
    @Autowired private CollectorDeviceService deviceService;
    @Autowired private OpcUaProtocolClient opcUaClient;
    @Autowired private OpcUaConnectionPool pool;

    private Long deviceId;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT);
        jdbc.update("INSERT INTO base_equipment (id, tenant_id, code, name, station_id, status) "
                + "VALUES (?,?,?,?,?,'RUNNING')", EQUIPMENT, TENANT, "EQ-OPCUA-1", "OPC-UA 测试设备", STATION);
        CollectorDeviceRequest request = new CollectorDeviceRequest();
        request.setName("OPC-UA 测试设备");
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

    // ------------------------------------------------------------------ 协议层直读

    @Test
    @DisplayName("直读：UInt32 累计值与 Float 温度按 Variant 原类型转成十进制，不依赖点位 dataType")
    void readUInt32AndFloat() throws Exception {
        try (OpcUaTestServer server = new OpcUaTestServer()) {
            server.addUInt32("Count", 42);
            server.addFloat("Temp", 12.5f);
            ChannelConfig config = configOf(server.port());
            List<PointConfig> points = List.of(
                    point(1L, server.addressOf("Count")),
                    point(2L, server.addressOf("Temp")));

            Map<Long, BigDecimal> values = opcUaClient.read(config, points);

            assertEquals(0, new BigDecimal("42").compareTo(values.get(1L)));
            assertEquals(0, new BigDecimal("12.5").compareTo(values.get(2L)));
            pool.invalidate(config.channelId());
        }
    }

    @Test
    @DisplayName("Boolean 点位转 1/0：true=1、false=0，供 stateMap 使用")
    void readBooleanAsOneZero() throws Exception {
        try (OpcUaTestServer server = new OpcUaTestServer()) {
            server.addBoolean("RunOn", true);
            server.addBoolean("RunOff", false);
            ChannelConfig config = configOf(server.port());
            List<PointConfig> points = List.of(
                    point(1L, server.addressOf("RunOn")),
                    point(2L, server.addressOf("RunOff")));

            Map<Long, BigDecimal> values = opcUaClient.read(config, points);

            assertEquals(0, BigDecimal.ONE.compareTo(values.get(1L)));
            assertEquals(0, BigDecimal.ZERO.compareTo(values.get(2L)));
            pool.invalidate(config.channelId());
        }
    }

    @Test
    @DisplayName("不存在的 NodeId 缺席而不是 0：同批其它点照常返回")
    void badNodeMissingNotZero() throws Exception {
        try (OpcUaTestServer server = new OpcUaTestServer()) {
            server.addUInt32("Count", 7);
            ChannelConfig config = configOf(server.port());
            List<PointConfig> points = List.of(
                    point(1L, server.addressOf("Count")),
                    point(2L, server.addressOf("NoSuchTag")));

            Map<Long, BigDecimal> values = opcUaClient.read(config, points);

            assertNotNull(values.get(1L), "存在的点要读到");
            assertFalse(values.containsKey(2L), "不存在的点必须缺席，不能当 0");
            pool.invalidate(config.channelId());
        }
    }

    @Test
    @DisplayName("质量位非 Good 视同没读到（节点在、值不可信）")
    void badQualityMissing() throws Exception {
        try (OpcUaTestServer server = new OpcUaTestServer()) {
            server.addUInt32("Count", 9);
            server.setBadQuality("Count");
            ChannelConfig config = configOf(server.port());

            Map<Long, BigDecimal> values = opcUaClient.read(config, List.of(point(1L, server.addressOf("Count"))));

            assertTrue(values.isEmpty(), "质量位 Bad 不能当 0 件产出");
            pool.invalidate(config.channelId());
        }
    }

    // ------------------------------------------------------------------ 整链路

    @Test
    @DisplayName("整链路：真 Server 累计值 100→103，DELTA 只记 3 件并落到聚合桶")
    void fullChainCountsToSignal() throws Exception {
        insertRunningTask();
        try (OpcUaTestServer server = new OpcUaTestServer()) {
            server.addUInt32("Count", 100);
            Long channelId = opcUaChannel(server.port());
            createPoint(channelId, "COUNT", "DELTA", server.addressOf("Count"), null);

            ChannelProbeResult baseline = channelService.pollNow(channelId);
            assertTrue(baseline.isOk(), baseline.getMessage());
            assertEquals(0, count("SELECT count(*) FROM dev_signal"), "首轮只记基线");

            server.setUInt32("Count", 103);
            ChannelProbeResult second = channelService.pollNow(channelId);

            assertTrue(second.isOk(), second.getMessage());
            assertEquals(1, count("SELECT count(*) FROM dev_signal"));
            assertEquals(0, new BigDecimal("3").compareTo(jdbc.queryForObject(
                    "SELECT qty FROM dev_signal LIMIT 1", BigDecimal.class)));
            assertEquals(0, new BigDecimal("3").compareTo(jdbc.queryForObject(
                    "SELECT pending_qualified FROM dev_counter LIMIT 1", BigDecimal.class)));
        }
    }

    @Test
    @DisplayName("整链路：BOOLEAN 状态点位 + stateMap，两次确认后设备转 RUNNING")
    void stateBooleanMapsToRunning() throws Exception {
        try (OpcUaTestServer server = new OpcUaTestServer()) {
            jdbc.update("UPDATE base_equipment SET status = 'IDLE' WHERE id = ?", EQUIPMENT);
            server.addBoolean("Run", true);
            Long channelId = opcUaChannel(server.port());
            createPoint(channelId, "STATE", "DELTA", server.addressOf("Run"), "1=RUNNING,0=DOWN");

            channelService.pollNow(channelId);
            assertEquals("IDLE", equipmentStatus(), "状态要连续两次才落信号");

            channelService.pollNow(channelId);
            assertEquals("RUNNING", equipmentStatus());
        }
    }

    // ------------------------------------------------------------------ 连接健康度

    @Test
    @DisplayName("Server 掉线：连续 3 次失败后通道置 FAULT")
    void serverDownMarksChannelFault() throws Exception {
        OpcUaTestServer server = new OpcUaTestServer();
        Long channelId;
        try {
            server.addUInt32("Count", 1);
            channelId = opcUaChannel(server.port());
            createPoint(channelId, "COUNT", "DELTA", server.addressOf("Count"), null);
            assertTrue(channelService.pollNow(channelId).isOk(), "先正常读一次");
        } finally {
            server.close();
        }

        for (int i = 0; i < 3; i++) {
            ChannelProbeResult result = channelService.pollNow(channelId);
            assertFalse(result.isOk(), "Server 已关，poll 应失败");
        }

        assertEquals("FAULT", jdbc.queryForObject(
                "SELECT status FROM dev_channel WHERE id = ?", String.class, channelId));
        assertEquals(3, count("SELECT fail_count FROM dev_channel WHERE id = " + channelId));
        assertNotNull(jdbc.queryForObject(
                "SELECT last_error FROM dev_channel WHERE id = ?", String.class, channelId));
    }

    @Test
    @DisplayName("Server 重启后自愈：连接池重建会话，通道回 ACTIVE 且失败数清零")
    void reconnectAfterServerRestart() throws Exception {
        OpcUaTestServer first = new OpcUaTestServer();
        Long channelId;
        try {
            first.addUInt32("Count", 5);
            channelId = opcUaChannel(first.port());
            createPoint(channelId, "COUNT", "DELTA", first.addressOf("Count"), null);
            assertTrue(channelService.pollNow(channelId).isOk());
        } finally {
            first.close();
        }
        assertFalse(channelService.pollNow(channelId).isOk(), "掉线这一轮必须失败，污染 fail_count");

        try (OpcUaTestServer second = new OpcUaTestServer()) {
            second.addUInt32("Count", 5);
            jdbc.update("UPDATE dev_channel SET port = ? WHERE id = ?", second.port(), channelId);

            ChannelProbeResult recovered = channelService.pollNow(channelId);

            assertTrue(recovered.isOk(), recovered.getMessage());
        }
        assertEquals("ACTIVE", jdbc.queryForObject(
                "SELECT status FROM dev_channel WHERE id = ?", String.class, channelId));
        assertEquals(0, count("SELECT fail_count FROM dev_channel WHERE id = " + channelId));
    }

    @Test
    @DisplayName("连接按通道复用：连续两次 poll 只多出一个会话，不复用会每轮新建")
    void secondPollReusesSession() throws Exception {
        try (OpcUaTestServer server = new OpcUaTestServer()) {
            server.addUInt32("Count", 1);
            Long channelId = opcUaChannel(server.port());
            createPoint(channelId, "COUNT", "DELTA", server.addressOf("Count"), null);
            int before = pool.size();

            assertTrue(channelService.pollNow(channelId).isOk());
            assertTrue(channelService.pollNow(channelId).isOk());

            assertEquals(before + 1, pool.size(), "同一通道两次轮询应复用同一个 OpcUaClient");
        }
    }

    // ------------------------------------------------------------------ 配置校验

    @Test
    @DisplayName("配置校验：非法 NodeId、host 带协议前缀、凭据不是 JSON、用户名口令不成对都被拦")
    void rejectsInvalidConfig() {
        Long channelId = opcUaChannel(4840);

        PointRequest badAddress = basePoint(channelId, "COUNT");
        badAddress.setAddress("HOLDING:0");
        assertThrows(BusinessException.class, () -> channelService.createPoint(badAddress));

        ChannelRequest withScheme = new ChannelRequest();
        withScheme.setName("带前缀-" + System.nanoTime());
        withScheme.setProtocol("OPC_UA");
        withScheme.setHost("opc.tcp://127.0.0.1");
        assertThrows(BusinessException.class, () -> channelService.createChannel(withScheme));

        ChannelRequest badJson = new ChannelRequest();
        badJson.setName("坏凭据-" + System.nanoTime());
        badJson.setProtocol("OPC_UA");
        badJson.setHost("127.0.0.1");
        badJson.setConfig("user=ops");
        assertThrows(BusinessException.class, () -> channelService.createChannel(badJson));

        ChannelRequest halfCredential = new ChannelRequest();
        halfCredential.setName("半凭据-" + System.nanoTime());
        halfCredential.setProtocol("OPC_UA");
        halfCredential.setHost("127.0.0.1");
        halfCredential.setConfig("{\"user\":\"ops\"}");
        assertThrows(BusinessException.class, () -> channelService.createChannel(halfCredential));

        // 合法：端口缺省 4840、没有从站号、凭据加密后只回 hasConfig
        ChannelRequest plain = new ChannelRequest();
        plain.setName("默认端口-" + System.nanoTime());
        plain.setProtocol("OPC_UA");
        plain.setHost("127.0.0.1");
        ChannelView view = channelService.createChannel(plain);
        assertEquals(4840, view.getPort());
        assertNull(view.getUnitId(), "OPC-UA 没有从站号");
        assertFalse(view.isHasConfig(), "没配凭据时 hasConfig=false");
    }

    @Test
    @DisplayName("OPC-UA 的从站号在库里也是 NULL：V42 的 DEFAULT 1 会把它悄悄改回 1")
    void opcUaUnitIdIsNullInDatabase() {
        Long channelId = opcUaChannel(4840);
        assertNull(jdbc.queryForObject("SELECT unit_id::text FROM dev_channel WHERE id = ?", String.class, channelId),
                "OPC-UA 通道不应有从站号");

        // 去掉列默认值后，Modbus 仍由服务层显式写 1，不能变成 NULL
        ChannelRequest modbus = new ChannelRequest();
        modbus.setName("MODBUS-" + System.nanoTime());
        modbus.setProtocol("MODBUS_TCP");
        modbus.setHost("127.0.0.1");
        Long modbusId = channelService.createChannel(modbus).getId();
        assertEquals(1, count("SELECT unit_id FROM dev_channel WHERE id = " + modbusId));
    }

    @Test
    @DisplayName("凭据传 {} 可以清除：留空只表示不修改，否则配错的凭据永远改不回匿名")
    void clearCredentialsWithEmptyJson() {
        ChannelRequest request = new ChannelRequest();
        request.setName("凭据-" + System.nanoTime());
        request.setProtocol("OPC_UA");
        request.setHost("127.0.0.1");
        request.setPort(4840);
        request.setConfig("{\"user\":\"ops\",\"password\":\"p@ss\"}");
        ChannelView created = channelService.createChannel(request);
        assertTrue(created.isHasConfig(), "配了凭据应显示已配置");

        request.setConfig("{}");
        ChannelView cleared = channelService.updateChannel(created.getId(), request);
        assertFalse(cleared.isHasConfig(), "传 {} 应清空凭据");
        assertEquals("", jdbc.queryForObject(
                "SELECT COALESCE(config_enc,'') FROM dev_channel WHERE id = ?", String.class, created.getId()));
    }

    // ------------------------------------------------------------------ 造数

    private ChannelConfig configOf(int port) {
        return new ChannelConfig("OPC_UA", System.nanoTime(), "127.0.0.1", port, null, 2000, null);
    }

    private PointConfig point(Long id, String address) {
        return new PointConfig(id, address, null, false, "COUNT", null, null, null, null, null);
    }

    private Long opcUaChannel(int port) {
        ChannelRequest request = new ChannelRequest();
        request.setName("OPCUA-" + System.nanoTime());
        request.setProtocol("OPC_UA");
        request.setHost("127.0.0.1");
        request.setPort(port);
        request.setTimeoutMs(1500);
        request.setPollIntervalMs(1000);
        return channelService.createChannel(request).getId();
    }

    private void createPoint(Long channelId, String semantic, String counterMode, String address, String stateMap) {
        PointRequest request = basePoint(channelId, semantic);
        request.setAddress(address);
        request.setCounterMode(counterMode);
        if (stateMap != null) {
            request.setStateMap(stateMap);
        }
        channelService.createPoint(request);
    }

    private PointRequest basePoint(Long channelId, String semantic) {
        PointRequest request = new PointRequest();
        request.setChannelId(channelId);
        request.setCollectorDeviceId(deviceId);
        request.setSemantic(semantic);
        request.setCounterMode("DELTA");
        request.setName(semantic + "-" + System.nanoTime());
        return request;
    }

    private void insertRunningTask() {
        jdbc.update("INSERT INTO wo_order (id, tenant_id, doc_no, routing_id, plan_qty, produced_qty, scrap_qty, status) "
                + "VALUES (?,?,?,?,?,0,0,'IN_PROGRESS')", ORDER, TENANT, "WO-OPCUA-TEST", 1L, new BigDecimal("100"));
        jdbc.update("INSERT INTO wo_operation_task (id, tenant_id, work_order_id, operation_id, seq, station_id, "
                + "equipment_id, plan_qty, qualified_qty, scrap_qty, status) VALUES (?,?,?,?,1,?,?,?,0,0,'IN_PROGRESS')",
                TASK, TENANT, ORDER, 1L, STATION, EQUIPMENT, new BigDecimal("50"));
        jdbc.update("INSERT INTO wo_operation_task (id, tenant_id, work_order_id, operation_id, seq, plan_qty, "
                + "qualified_qty, scrap_qty, status) VALUES (?,?,?,?,2,?,0,0,'PENDING')",
                TASK + 1, TENANT, ORDER, 2L, new BigDecimal("50"));
    }

    private String equipmentStatus() {
        return jdbc.queryForObject("SELECT status FROM base_equipment WHERE id = ?", String.class, EQUIPMENT);
    }

    private int count(String sql) {
        Integer value = jdbc.queryForObject(sql, Integer.class);
        return value == null ? 0 : value;
    }
}
