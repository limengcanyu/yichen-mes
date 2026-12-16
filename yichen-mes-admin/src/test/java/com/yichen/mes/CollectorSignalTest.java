package com.yichen.mes;

import com.yichen.mes.collector.dto.CollectorDeviceRequest;
import com.yichen.mes.collector.dto.DeviceWithSecret;
import com.yichen.mes.collector.dto.SignalBatchRequest;
import com.yichen.mes.collector.dto.SignalItem;
import com.yichen.mes.collector.dto.SignalResult;
import com.yichen.mes.collector.entity.CollectorDevice;
import com.yichen.mes.collector.service.CollectorDeviceService;
import com.yichen.mes.collector.service.CollectorSignalService;
import com.yichen.mes.framework.config.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * M9-A 采集网关：信号 → 聚合桶 → 报工单。
 * 口径：绑定设备优先、工位兜底；累计合格+报废 ≥ batch_size 立即冲账；
 * 超产（QTY_OVERFLOW）清桶并标 REJECTED，不能每个扫描周期重试。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CollectorSignalTest {

    private static final Long TENANT = 1L;
    private static final Long EQUIPMENT = 9_970_001L;
    private static final Long STATION = 9_970_002L;
    private static final Long ORDER = 9_970_010L;
    private static final Long TASK = 9_970_011L;
    private static final Long NEXT_TASK = 9_970_012L;

    @Autowired private CollectorDeviceService deviceService;
    @Autowired private CollectorSignalService signalService;
    @Autowired private JdbcTemplate jdbc;

    private CollectorDevice device;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT);
        jdbc.update("DELETE FROM dev_signal");
        jdbc.update("DELETE FROM dev_counter");
        jdbc.update("DELETE FROM dev_state_span");
        jdbc.update("DELETE FROM md_collector_device");
        jdbc.update("DELETE FROM wo_work_report");
        jdbc.update("DELETE FROM wo_exception_event");
        jdbc.update("DELETE FROM wo_operation_task");
        jdbc.update("DELETE FROM wo_order");
        jdbc.update("DELETE FROM base_equipment");

        jdbc.update("INSERT INTO base_equipment (id, tenant_id, code, name, station_id, status) "
                + "VALUES (?,?,?,?,?,'RUNNING')", EQUIPMENT, TENANT, "EQ-COL-1", "采集测试设备", STATION);
        jdbc.update("INSERT INTO wo_order (id, tenant_id, doc_no, routing_id, plan_qty, produced_qty, scrap_qty, status) "
                + "VALUES (?,?,?,?,?,0,0,'IN_PROGRESS')", ORDER, TENANT, "WO-COL-TEST", 1L, new BigDecimal("100"));
        jdbc.update("INSERT INTO wo_operation_task (id, tenant_id, work_order_id, operation_id, seq, station_id, "
                + "equipment_id, plan_qty, qualified_qty, scrap_qty, status) VALUES (?,?,?,?,1,?,?,?,0,0,'IN_PROGRESS')",
                TASK, TENANT, ORDER, 1L, STATION, EQUIPMENT, new BigDecimal("50"));
        // 末工序保持 PENDING：让绑定设备的那道不是末序，避免触发倒冲（倒冲在 M8 已单独覆盖）
        jdbc.update("INSERT INTO wo_operation_task (id, tenant_id, work_order_id, operation_id, seq, plan_qty, "
                + "qualified_qty, scrap_qty, status) VALUES (?,?,?,?,2,?,0,0,'PENDING')",
                NEXT_TASK, TENANT, ORDER, 2L, new BigDecimal("50"));

        CollectorDeviceRequest request = new CollectorDeviceRequest();
        request.setName("采集测试设备");
        request.setEquipmentId(EQUIPMENT);
        request.setStationId(STATION);
        request.setBatchSize(5);
        request.setFlushSeconds(600);
        DeviceWithSecret created = deviceService.create(request);
        device = created.getDevice();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("攒够 batch_size 自动报工，信号转 APPLIED，桶清零")
    void flushWhenBatchReached() {
        SignalBatchRequest batch = batchOf(5);
        List<SignalResult> results = signalService.ingest(device, batch);

        assertEquals(5, results.size());
        results.forEach(r -> assertEquals("QUEUED", r.getStatus()));

        Integer reports = jdbc.queryForObject("SELECT COUNT(*) FROM wo_work_report WHERE operation_task_id=?",
                Integer.class, TASK);
        assertEquals(1, reports);
        BigDecimal qualified = jdbc.queryForObject(
                "SELECT qualified_qty FROM wo_work_report WHERE operation_task_id=?", BigDecimal.class, TASK);
        assertEquals(0, new BigDecimal("5").compareTo(qualified));
        BigDecimal taskQty = jdbc.queryForObject(
                "SELECT qualified_qty FROM wo_operation_task WHERE id=?", BigDecimal.class, TASK);
        assertEquals(0, new BigDecimal("5").compareTo(taskQty));

        Integer applied = jdbc.queryForObject("SELECT COUNT(*) FROM dev_signal WHERE process_status='APPLIED'",
                Integer.class);
        assertEquals(5, applied);
        BigDecimal pending = jdbc.queryForObject("SELECT pending_qualified FROM dev_counter WHERE task_id=?",
                BigDecimal.class, TASK);
        assertEquals(0, BigDecimal.ZERO.compareTo(pending));
    }

    @Test
    @DisplayName("同 signalId 重推不重复计数")
    void duplicateSignalIdIgnored() {
        signalService.ingest(device, batchOf(3));
        SignalBatchRequest again = new SignalBatchRequest();
        again.setSignals(List.of(count("SIG-COL-1")));
        List<SignalResult> results = signalService.ingest(device, again);

        assertEquals("DUPLICATE", results.get(0).getStatus());
        BigDecimal pending = jdbc.queryForObject("SELECT pending_qualified FROM dev_counter WHERE task_id=?",
                BigDecimal.class, TASK);
        assertEquals(0, new BigDecimal("3").compareTo(pending));
    }

    @Test
    @DisplayName("报废信号单独进桶，冲账时写在报废列")
    void scrapGoesToScrapColumn() {
        SignalBatchRequest batch = new SignalBatchRequest();
        batch.setSignals(List.of(scrap("SIG-SCRAP-1", "2")));
        signalService.ingest(device, batch);
        // 再补 3 件合格 → 累计 5 触发冲账
        signalService.ingest(device, batchOf(3, 100));

        BigDecimal scrap = jdbc.queryForObject(
                "SELECT scrap_qty FROM wo_work_report WHERE operation_task_id=?", BigDecimal.class, TASK);
        BigDecimal qualified = jdbc.queryForObject(
                "SELECT qualified_qty FROM wo_work_report WHERE operation_task_id=?", BigDecimal.class, TASK);
        assertEquals(0, new BigDecimal("2").compareTo(scrap));
        assertEquals(0, new BigDecimal("3").compareTo(qualified));
    }

    @Test
    @DisplayName("没有运行中任务时记 UNMATCHED，不建桶")
    void unmatchedWhenNoRunningTask() {
        jdbc.update("UPDATE wo_operation_task SET status='PAUSED' WHERE id=?", TASK);
        List<SignalResult> results = signalService.ingest(device, batchOf(1));

        assertEquals("UNMATCHED", results.get(0).getStatus());
        Integer counters = jdbc.queryForObject("SELECT COUNT(*) FROM dev_counter", Integer.class);
        assertEquals(0, counters);
    }

    @Test
    @DisplayName("超产清桶标 REJECTED，不生成第二张报工单")
    void overflowRejectsAndClearsBucket() {
        jdbc.update("UPDATE wo_operation_task SET qualified_qty=? WHERE id=?", new BigDecimal("48"), TASK);
        signalService.ingest(device, batchOf(5));

        Integer reports = jdbc.queryForObject("SELECT COUNT(*) FROM wo_work_report WHERE operation_task_id=?",
                Integer.class, TASK);
        assertEquals(0, reports);
        BigDecimal pending = jdbc.queryForObject("SELECT pending_qualified FROM dev_counter WHERE task_id=?",
                BigDecimal.class, TASK);
        assertEquals(0, BigDecimal.ZERO.compareTo(pending));
        Integer rejected = jdbc.queryForObject("SELECT COUNT(*) FROM dev_signal WHERE process_status='REJECTED'",
                Integer.class);
        assertEquals(5, rejected);
    }

    @Test
    @DisplayName("首信号超 flush_seconds 时下一条信号触发冲账")
    void timeoutFlush() {
        signalService.ingest(device, batchOf(2));
        jdbc.update("UPDATE dev_counter SET first_signal_time=? WHERE task_id=?",
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusMinutes(30)), TASK);
        signalService.ingest(device, batchOf(2, 200));

        Integer reports = jdbc.queryForObject("SELECT COUNT(*) FROM wo_work_report WHERE operation_task_id=?",
                Integer.class, TASK);
        assertEquals(1, reports);
        // 冲账只结算到「触发超时的那一条」为止：积压 2 + 当条 1 = 3，第 4 件开新窗口留在桶里
        BigDecimal qualified = jdbc.queryForObject(
                "SELECT qualified_qty FROM wo_work_report WHERE operation_task_id=?", BigDecimal.class, TASK);
        assertEquals(0, new BigDecimal("3").compareTo(qualified));
        BigDecimal pending = jdbc.queryForObject("SELECT pending_qualified FROM dev_counter WHERE task_id=?",
                BigDecimal.class, TASK);
        assertEquals(0, BigDecimal.ONE.compareTo(pending));
    }

    @Test
    @DisplayName("STATE=DOWN 开停机异常，恢复 RUNNING 自动关闭")
    void stateSignalOpensAndClosesDowntime() {
        SignalBatchRequest down = new SignalBatchRequest();
        down.setSignals(List.of(state("SIG-STATE-1", "DOWN")));
        signalService.ingest(device, down);

        String eqStatus = jdbc.queryForObject("SELECT status FROM base_equipment WHERE id=?", String.class, EQUIPMENT);
        assertEquals("DOWN", eqStatus);
        assertEquals(1, (int) jdbc.queryForObject(
                "SELECT COUNT(*) FROM wo_exception_event WHERE type='DOWNTIME' AND status='OPEN' AND equipment_id=?",
                Integer.class, EQUIPMENT));

        SignalBatchRequest running = new SignalBatchRequest();
        running.setSignals(List.of(state("SIG-STATE-2", "RUNNING")));
        signalService.ingest(device, running);

        eqStatus = jdbc.queryForObject("SELECT status FROM base_equipment WHERE id=?", String.class, EQUIPMENT);
        assertEquals("RUNNING", eqStatus);
        assertEquals(1, (int) jdbc.queryForObject(
                "SELECT COUNT(*) FROM wo_exception_event WHERE type='DOWNTIME' AND status='CLOSED' AND equipment_id=?",
                Integer.class, EQUIPMENT));
    }

    @Test
    @DisplayName("首次状态上报开一条开区间（end_time 为空）")
    void firstStateSignalOpensSpan() {
        signalService.ingest(device, stateBatch("SIG-SPAN-1", "RUNNING"));

        assertEquals(1, (int) jdbc.queryForObject(
                "SELECT COUNT(*) FROM dev_state_span WHERE equipment_id=?", Integer.class, EQUIPMENT));
        assertEquals("RUNNING", jdbc.queryForObject(
                "SELECT state FROM dev_state_span WHERE equipment_id=?", String.class, EQUIPMENT));
        assertEquals(1, (int) jdbc.queryForObject(
                "SELECT COUNT(*) FROM dev_state_span WHERE equipment_id=? AND end_time IS NULL",
                Integer.class, EQUIPMENT));
    }

    @Test
    @DisplayName("状态切换关旧开新，两条区间首尾相接")
    void stateChangeCloseAndOpen() {
        signalService.ingest(device, stateBatch("SIG-SPAN-2", "RUNNING"));
        signalService.ingest(device, stateBatch("SIG-SPAN-3", "DOWN"));

        assertEquals(2, (int) jdbc.queryForObject(
                "SELECT COUNT(*) FROM dev_state_span WHERE equipment_id=?", Integer.class, EQUIPMENT));
        assertEquals(1, (int) jdbc.queryForObject(
                "SELECT COUNT(*) FROM dev_state_span WHERE equipment_id=? AND end_time IS NULL",
                Integer.class, EQUIPMENT));
        assertEquals(0, (int) jdbc.queryForObject(
                "SELECT COUNT(*) FROM dev_state_span WHERE equipment_id=? AND start_time <> "
                        + "COALESCE(end_time, start_time) AND end_time IS NOT NULL AND end_time < start_time",
                Integer.class, EQUIPMENT));
        // 旧的 RUNNING 已闭合，新的 DOWN 开放
        assertEquals("RUNNING", jdbc.queryForObject(
                "SELECT state FROM dev_state_span WHERE equipment_id=? AND end_time IS NOT NULL",
                String.class, EQUIPMENT));
        assertEquals("DOWN", jdbc.queryForObject(
                "SELECT state FROM dev_state_span WHERE equipment_id=? AND end_time IS NULL",
                String.class, EQUIPMENT));
    }

    @Test
    @DisplayName("同状态连续上报不新开区间（避免信号密集时切出碎片）")
    void sameStateDoesNotFragment() {
        signalService.ingest(device, stateBatch("SIG-SPAN-4", "RUNNING"));
        signalService.ingest(device, stateBatch("SIG-SPAN-5", "RUNNING"));
        signalService.ingest(device, stateBatch("SIG-SPAN-6", "RUNNING"));

        assertEquals(1, (int) jdbc.queryForObject(
                "SELECT COUNT(*) FROM dev_state_span WHERE equipment_id=?", Integer.class, EQUIPMENT));
        assertEquals(1, (int) jdbc.queryForObject(
                "SELECT COUNT(*) FROM dev_state_span WHERE equipment_id=? AND end_time IS NULL",
                Integer.class, EQUIPMENT));
    }

    private SignalBatchRequest stateBatch(String signalId, String state) {
        SignalBatchRequest batch = new SignalBatchRequest();
        batch.setSignals(List.of(state(signalId, state)));
        return batch;
    }

    @Test
    @DisplayName("重置密钥后旧密钥失效，新密钥可用")
    void resetSecretRotates() {
        DeviceWithSecret reset = deviceService.resetSecret(device.getId());
        assertNotEquals(device.getSecretEnc(), reset.getDevice().getSecretEnc());
        assertNotNull(reset.getSecret());
        CollectorDevice reloaded = deviceService.getById(device.getId());
        assertEquals(reset.getDevice().getSecretEnc(), reloaded.getSecretEnc());
    }

    private SignalBatchRequest batchOf(int n) {
        return batchOf(n, 0);
    }

    private SignalBatchRequest batchOf(int n, int offset) {
        SignalBatchRequest batch = new SignalBatchRequest();
        List<SignalItem> items = new java.util.ArrayList<>();
        for (int i = 0; i < n; i++) {
            items.add(count("SIG-COL-" + (offset + i)));
        }
        batch.setSignals(items);
        return batch;
    }

    private SignalItem count(String signalId) {
        SignalItem item = new SignalItem();
        item.setSignalId(signalId);
        item.setSignalType("COUNT");
        item.setQty(BigDecimal.ONE);
        return item;
    }

    private SignalItem scrap(String signalId, String qty) {
        SignalItem item = new SignalItem();
        item.setSignalId(signalId);
        item.setSignalType("SCRAP");
        item.setQty(new BigDecimal(qty));
        return item;
    }

    private SignalItem state(String signalId, String state) {
        SignalItem item = new SignalItem();
        item.setSignalId(signalId);
        item.setSignalType("STATE");
        item.setState(state);
        return item;
    }

    private String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
