package com.yichen.mes;

import com.yichen.mes.common.BusinessException;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.report.dto.EquipmentOeeRow;
import com.yichen.mes.report.dto.EquipmentReliabilityResult;
import com.yichen.mes.report.dto.EquipmentReliabilityRow;
import com.yichen.mes.report.dto.EquipmentReliabilitySummary;
import com.yichen.mes.report.service.ReportService;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M41 设备可靠性报表（集成，真实 PostgreSQL 18）。
 *
 * <p>这份报表的价值全在口径，所以用例也全在钉口径：故障次数用停机区间而不是维修单、
 * 未分类停机不计故障但必须可见、可用性与 OEE 报表逐台相等、合计池化而不是平均各行。
 *
 * <p>窗口固定在过去（2026-12-07 周一 ~ 12-13 周日，7 天 = 10080 分钟）：报表会把 {@code to}
 * 按 now 收口，用未来日期会让断言随运行时刻漂移（AGENTS 坑 130）。设备一律绑「全天 1440 分钟、
 * 7 天全上」的日历，让运行分钟等于区间时长，断言可以手算。
 */
class EquipmentReliabilityTest extends PostgresIntegrationTest {

    private static final Long TENANT = 1L;
    private static final Long CAL_FULL = 9_970_001L;
    private static final Long EQ_A = 9_970_010L;
    private static final Long EQ_B = 9_970_011L;

    private static final LocalDate WEEK_FROM = LocalDate.of(2026, 12, 7);
    private static final LocalDate WEEK_TO = LocalDate.of(2026, 12, 13);
    private static final LocalDateTime W_FROM = WEEK_FROM.atStartOfDay();
    private static final LocalDateTime W_TO = WEEK_TO.plusDays(1).atStartOfDay();

    private static final String R_FAIL = "FAIL-BRG";
    private static final String R_SETUP = "SETUP-CHG";
    private static final String R_PLANNED = "PM-PLAN";

    @Autowired
    private ReportService reportService;

    private long seq = 1000;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT);
        // 全天班次：让「班次内」与「全天」重合，先验口径再单独验班次（Q9 的对账字段）
        jdbc.update("INSERT INTO base_calendar (id, tenant_id, doc_no, code, name, work_days, day_start, "
                        + "day_minutes, is_default, status, version, deleted) "
                        + "VALUES (?, ?, 'CAL-FULL', 'CAL-FULL', '全天', '1111111', '00:00', 1440, FALSE, "
                        + "'ENABLED', 0, FALSE)",
                CAL_FULL, TENANT);
        insertReason(R_FAIL, "设备故障", "EQUIP_FAILURE", false);
        insertReason(R_SETUP, "换型调整", "SETUP_ADJUST", false);
        insertReason(R_PLANNED, "计划保养停机", "EXTERNAL", true);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 造数

    private void insertReason(String code, String name, String category, boolean planned) {
        // dev_stop_reason 在 KEEP_TABLES 里跨用例不清，必须幂等（坑 28/74 的同款）
        jdbc.update("INSERT INTO dev_stop_reason (id, tenant_id, doc_no, status, code, name, loss_category, "
                        + "planned, enabled, sort_no, version, deleted) "
                        + "VALUES (?, ?, ?, 'ENABLED', ?, ?, ?, ?, TRUE, 0, 0, FALSE) "
                        + "ON CONFLICT DO NOTHING",
                9_970_100L + Math.abs(code.hashCode() % 100), TENANT, code, code, name, category, planned);
    }

    private void insertEquipment(Long id, String code) {
        jdbc.update("INSERT INTO base_equipment (id, tenant_id, doc_no, code, name, calendar_id, status, "
                        + "version, deleted) VALUES (?, ?, ?, ?, ?, ?, 'RUNNING', 0, FALSE)",
                id, TENANT, code, code, code + " 测试设备", CAL_FULL);
    }

    private void insertSpan(Long equipmentId, String state, String reasonCode,
                            LocalDateTime start, LocalDateTime end) {
        jdbc.update("INSERT INTO dev_state_span (id, tenant_id, doc_no, equipment_id, state, reason_code, "
                        + "start_time, end_time, source, version, deleted) VALUES (?, ?, ?, ?, ?, ?, ?, ?, "
                        + "'SIGNAL', 0, FALSE)",
                ++seq, TENANT, "SP-" + seq, equipmentId, state, reasonCode, start, end);
    }

    private long insertTask(Long equipmentId, String status, LocalDateTime startedAt, LocalDateTime finishedAt) {
        long id = ++seq;
        jdbc.update("INSERT INTO base_maint_task (id, tenant_id, doc_no, status, equipment_id, title, task_type, "
                        + "started_at, finished_at, version, deleted) "
                        + "VALUES (?, ?, ?, ?, ?, '换轴承', 'CORRECTIVE', ?, ?, 0, FALSE)",
                id, TENANT, "MT-T-" + id, status, equipmentId, startedAt, finishedAt);
        return id;
    }

    private void insertSpare(Long equipmentId, String status, String amount, LocalDateTime issuedAt, Long taskId) {
        long id = ++seq;
        jdbc.update("INSERT INTO base_spare_issue (id, tenant_id, doc_no, status, equipment_id, maint_task_id, "
                        + "issued_at, total_amount, version, deleted) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, FALSE)",
                id, TENANT, "SP-T-" + id, status, equipmentId, taskId, issuedAt,
                amount == null ? null : new BigDecimal(amount));
    }

    private void insertSheet(Long equipmentId, String status, LocalDate checkDate, String... results) {
        long sheetId = ++seq;
        jdbc.update("INSERT INTO base_check_sheet (id, tenant_id, doc_no, status, equipment_id, check_date, "
                        + "ng_count, version, deleted) VALUES (?, ?, ?, ?, ?, ?, 0, 0, FALSE)",
                sheetId, TENANT, "PC-T-" + sheetId, status, equipmentId, checkDate);
        int seqNo = 0;
        for (String result : results) {
            jdbc.update("INSERT INTO base_check_result (id, tenant_id, sheet_id, seq, item_name, required, result, "
                            + "version, deleted) VALUES (?, ?, ?, ?, ?, TRUE, ?, 0, FALSE)",
                    ++seq, TENANT, sheetId, ++seqNo, "项目" + seqNo, result);
        }
    }

    private EquipmentReliabilityRow row(EquipmentReliabilityResult result, Long equipmentId) {
        return result.rows().stream()
                .filter(r -> equipmentId.equals(r.equipmentId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有设备 " + equipmentId + " 的行"));
    }

    private static void assertDecimal(String expected, BigDecimal actual) {
        assertNotNull(actual, "期望 " + expected + "，实际为 null");
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                "期望 " + expected + "，实际 " + actual);
    }

    // ---------------------------------------------------------------- 用例

    @Test
    @DisplayName("故障只算「设备故障」原因：换型调整的 DOWN 进其它原因，不进故障")
    void mttrFromFailureSpansOnly() {
        insertEquipment(EQ_A, "EQ-REL-A");
        insertSpan(EQ_A, "RUNNING", null, W_FROM, W_FROM.plusDays(2));
        insertSpan(EQ_A, "DOWN", R_FAIL, W_FROM.plusDays(2), W_FROM.plusDays(2).plusHours(2));
        insertSpan(EQ_A, "DOWN", R_SETUP, W_FROM.plusDays(2).plusHours(2),
                W_FROM.plusDays(2).plusHours(2).plusMinutes(30));
        insertSpan(EQ_A, "RUNNING", null, W_FROM.plusDays(2).plusHours(3), W_TO);

        EquipmentReliabilityRow r = row(reportService.equipmentReliability(WEEK_FROM, WEEK_TO, EQ_A), EQ_A);

        assertEquals(1, r.failureCount(), "换型调整不是故障");
        assertEquals(120, r.failureDownMinutes());
        assertDecimal("120.0", r.mttrMinutes());
        assertEquals(1, r.otherDownCount());
        assertEquals(30, r.otherDownMinutes());
        assertEquals(0, r.unclassifiedDownCount());
    }

    @Test
    @DisplayName("未分类停机（原因没填）单列，不计入故障次数")
    void unclassifiedDownNotCountedAsFailure() {
        insertEquipment(EQ_A, "EQ-REL-B");
        insertSpan(EQ_A, "RUNNING", null, W_FROM, W_FROM.plusDays(1));
        insertSpan(EQ_A, "DOWN", null, W_FROM.plusDays(1), W_FROM.plusDays(1).plusMinutes(90));
        insertSpan(EQ_A, "RUNNING", null, W_FROM.plusDays(1).plusMinutes(90), W_TO);

        EquipmentReliabilityRow r = row(reportService.equipmentReliability(WEEK_FROM, WEEK_TO, EQ_A), EQ_A);

        assertEquals(0, r.failureCount(), "没填原因不能算故障");
        assertNull(r.mttrMinutes(), "无故障时 MTTR 必须是 null 而不是 0");
        assertEquals(1, r.unclassifiedDownCount());
        assertEquals(90, r.unclassifiedDownMinutes());
    }

    @Test
    @DisplayName("计划停机（主数据 planned=true）进计划停机计数，不进故障")
    void plannedDownExcludedFromFailure() {
        insertEquipment(EQ_A, "EQ-REL-C");
        insertSpan(EQ_A, "RUNNING", null, W_FROM, W_FROM.plusDays(1));
        insertSpan(EQ_A, "DOWN", R_PLANNED, W_FROM.plusDays(1), W_FROM.plusDays(1).plusHours(5));
        insertSpan(EQ_A, "RUNNING", null, W_FROM.plusDays(1).plusHours(5), W_TO);

        EquipmentReliabilityRow r = row(reportService.equipmentReliability(WEEK_FROM, WEEK_TO, EQ_A), EQ_A);

        assertEquals(0, r.failureCount());
        assertEquals(1, r.plannedDownCount());
        assertEquals(0, r.otherDownCount());
        assertEquals(0, r.unclassifiedDownCount());
    }

    @Test
    @DisplayName("保养态（MAINTENANCE）不算故障，且从可用时间里扣掉（不是停机损失）")
    void maintenanceStateExcludedFromFailure() {
        insertEquipment(EQ_A, "EQ-REL-D");
        insertSpan(EQ_A, "RUNNING", null, W_FROM, W_FROM.plusDays(2));
        insertSpan(EQ_A, "MAINTENANCE", null, W_FROM.plusDays(2), W_FROM.plusDays(2).plusHours(4));
        insertSpan(EQ_A, "RUNNING", null, W_FROM.plusDays(2).plusHours(4), W_TO);

        EquipmentReliabilityRow r = row(reportService.equipmentReliability(WEEK_FROM, WEEK_TO, EQ_A), EQ_A);

        assertEquals(0, r.failureCount(), "保养不是故障");
        assertEquals(10080 - 240, r.plannedProductionMinutes(), "保养要从可用时间里扣");
        assertEquals(10080 - 240, r.runMinutes());
        assertEquals(1.0, r.availability(), 1e-9);
    }

    @Test
    @DisplayName("MTBF = 运行分钟 ÷ 60 ÷ 故障次数（分母是运行时间，不是日历时间）")
    void mtbfUsesRunMinutes() {
        insertEquipment(EQ_A, "EQ-REL-E");
        insertSpan(EQ_A, "RUNNING", null, W_FROM, W_FROM.plusDays(1));
        insertSpan(EQ_A, "DOWN", R_FAIL, W_FROM.plusDays(1), W_FROM.plusDays(1).plusHours(1));
        insertSpan(EQ_A, "RUNNING", null, W_FROM.plusDays(1).plusHours(1), W_FROM.plusDays(3));
        insertSpan(EQ_A, "DOWN", R_FAIL, W_FROM.plusDays(3), W_FROM.plusDays(3).plusHours(1));
        insertSpan(EQ_A, "RUNNING", null, W_FROM.plusDays(3).plusHours(1), W_TO);

        EquipmentReliabilityRow r = row(reportService.equipmentReliability(WEEK_FROM, WEEK_TO, EQ_A), EQ_A);

        assertEquals(2, r.failureCount());
        assertEquals(10080 - 120, r.runMinutes());
        assertDecimal("83.0", r.mtbfHours());   // 9960 / 60 / 2
        assertDecimal("60.0", r.mttrMinutes()); // 120 / 2
    }

    @Test
    @DisplayName("没有故障 / 没有运行时长时 MTTR、MTBF 都是 null（0 会被读成「每分钟坏一次」）")
    void nullWhenNoFailuresOrNoRun() {
        insertEquipment(EQ_A, "EQ-REL-F");

        EquipmentReliabilityResult result = reportService.equipmentReliability(WEEK_FROM, WEEK_TO, EQ_A);
        EquipmentReliabilityRow r = row(result, EQ_A);

        assertEquals(1, result.rows().size(), "显式指定设备时即使没数据也要回一行");
        assertEquals(0, r.failureCount());
        assertNull(r.mttrMinutes());
        assertNull(r.mtbfHours());
        assertNull(r.availability(), "没有班次数据可用性应为空，不是 100%");
        assertNull(r.checkNgRate());
        assertEquals(0, r.spareCost().compareTo(BigDecimal.ZERO));
    }

    @Test
    @DisplayName("跨窗口边界的停机只算窗口内时长")
    void spanCrossingWindowIsClipped() {
        insertEquipment(EQ_A, "EQ-REL-G");
        insertSpan(EQ_A, "RUNNING", null, W_FROM, WEEK_TO.atStartOfDay().plusHours(23));
        // 周日 23:00 停到周一 01:00：窗口内只有 60 分钟
        insertSpan(EQ_A, "DOWN", R_FAIL, WEEK_TO.atStartOfDay().plusHours(23),
                WEEK_TO.plusDays(1).atStartOfDay().plusHours(1));

        EquipmentReliabilityRow r = row(reportService.equipmentReliability(WEEK_FROM, WEEK_TO, EQ_A), EQ_A);

        assertEquals(1, r.failureCount());
        assertEquals(60, r.failureDownMinutes());
    }

    @Test
    @DisplayName("进行中的停机（end 为空）按窗口末尾收口，不会溢出窗口")
    void openSpanUsesNow() {
        insertEquipment(EQ_A, "EQ-REL-H");
        insertSpan(EQ_A, "RUNNING", null, W_FROM, WEEK_TO.minusDays(1).atStartOfDay());
        insertSpan(EQ_A, "DOWN", R_FAIL, WEEK_TO.minusDays(1).atStartOfDay(), null);

        EquipmentReliabilityRow r = row(reportService.equipmentReliability(WEEK_FROM, WEEK_TO, EQ_A), EQ_A);

        assertEquals(1, r.failureCount());
        assertEquals(2880, r.failureDownMinutes(), "周五 00:00 → 周日 24:00 = 2 天");
        assertEquals(10080 - 2880, r.runMinutes());
    }

    @Test
    @DisplayName("可用性与运行分钟与设备 OEE 报表逐台相等（同一份区间、同一个计算器）")
    void availabilityMatchesOee() {
        insertEquipment(EQ_A, "EQ-REL-I");
        insertSpan(EQ_A, "RUNNING", null, W_FROM, W_FROM.plusDays(4));
        insertSpan(EQ_A, "IDLE", null, W_FROM.plusDays(4), W_TO);

        EquipmentReliabilityRow r = row(reportService.equipmentReliability(WEEK_FROM, WEEK_TO, EQ_A), EQ_A);
        EquipmentOeeRow oee = reportService.equipmentOee(WEEK_FROM, WEEK_TO, EQ_A).rows().stream()
                .filter(x -> EQ_A.equals(x.equipmentId()))
                .findFirst()
                .orElseThrow();

        assertEquals(oee.availability(), r.availability(), 1e-12);
        assertEquals(oee.runMinutes(), r.runMinutes());
        assertEquals(oee.plannedProductionMinutes(), r.plannedProductionMinutes());
    }

    @Test
    @DisplayName("备件成本只算窗口内已出库单；DRAFT 与窗口外都不算，「其中故障」只认 CORRECTIVE 任务")
    void spareCostOnlyIssuedInWindow() {
        insertEquipment(EQ_A, "EQ-REL-J");
        long task = insertTask(EQ_A, "DONE", W_FROM.plusDays(1), W_FROM.plusDays(1).plusHours(2));
        insertSpare(EQ_A, "ISSUED", "100.00", W_FROM.plusDays(1).plusHours(3), task);
        insertSpare(EQ_A, "ISSUED", "20.00", W_FROM.plusDays(2), null);
        insertSpare(EQ_A, "DRAFT", "50.00", W_FROM.plusDays(1), task);
        insertSpare(EQ_A, "ISSUED", "30.00", W_TO.plusDays(1), task);

        EquipmentReliabilityRow r = row(reportService.equipmentReliability(WEEK_FROM, WEEK_TO, EQ_A), EQ_A);

        assertEquals(2, r.spareIssueCount());
        assertDecimal("120.00", r.spareCost());
        assertDecimal("100.00", r.correctiveCost());
    }

    @Test
    @DisplayName("平均修复工时按任务 started→finished 算，与 MTTR（停机时长）分别给数")
    void avgRepairMinutesUsesTaskWindow() {
        insertEquipment(EQ_A, "EQ-REL-K");
        insertSpan(EQ_A, "RUNNING", null, W_FROM, W_FROM.plusDays(1));
        insertSpan(EQ_A, "DOWN", R_FAIL, W_FROM.plusDays(1), W_FROM.plusDays(1).plusHours(6));
        insertSpan(EQ_A, "RUNNING", null, W_FROM.plusDays(1).plusHours(6), W_TO);
        insertTask(EQ_A, "DONE", W_FROM.plusDays(1).plusHours(1), W_FROM.plusDays(1).plusHours(3));
        insertTask(EQ_A, "DONE", W_FROM.plusDays(1).plusHours(3), W_FROM.plusDays(1).plusHours(4));
        insertTask(EQ_A, "OPEN", null, null);

        EquipmentReliabilityRow r = row(reportService.equipmentReliability(WEEK_FROM, WEEK_TO, EQ_A), EQ_A);

        assertDecimal("360.0", r.mttrMinutes());
        assertDecimal("90.0", r.avgRepairMinutes());  // (120 + 60) / 2
        assertEquals(2, r.correctiveDoneCount());
        assertEquals(1, r.correctiveOpenCount());
    }

    @Test
    @DisplayName("点检异常率：NA 与草稿单都不进分子分母")
    void checkNgRateIgnoresNaAndDraft() {
        insertEquipment(EQ_A, "EQ-REL-L");
        insertSheet(EQ_A, "SUBMITTED", WEEK_FROM.plusDays(1), "OK", "NG", "NA");
        insertSheet(EQ_A, "DRAFT", WEEK_FROM.plusDays(2), "OK", "OK");
        insertSheet(EQ_A, "SUBMITTED", WEEK_TO.plusDays(2), "NG");

        EquipmentReliabilityRow r = row(reportService.equipmentReliability(WEEK_FROM, WEEK_TO, EQ_A), EQ_A);

        assertEquals(1, r.checkSheetCount());
        assertEquals(1, r.checkOkCount());
        assertEquals(1, r.checkNgCount());
        assertEquals(0.5, r.checkNgRate(), 1e-9);
    }

    @Test
    @DisplayName("合计池化：Σ停机 ÷ Σ次数，不等于各行平均")
    void summaryPoolsInsteadOfAveraging() {
        insertEquipment(EQ_A, "EQ-REL-M1");
        insertEquipment(EQ_B, "EQ-REL-M2");
        // A：1 次 × 30 分钟 → 行 MTTR 30
        insertSpan(EQ_A, "RUNNING", null, W_FROM, W_FROM.plusDays(1));
        insertSpan(EQ_A, "DOWN", R_FAIL, W_FROM.plusDays(1), W_FROM.plusDays(1).plusMinutes(30));
        insertSpan(EQ_A, "RUNNING", null, W_FROM.plusDays(1).plusMinutes(30), W_TO);
        // B：3 次 × 120 分钟 → 行 MTTR 120
        LocalDateTime cur = W_FROM;
        for (int i = 0; i < 3; i++) {
            insertSpan(EQ_B, "RUNNING", null, cur, cur.plusDays(1));
            insertSpan(EQ_B, "DOWN", R_FAIL, cur.plusDays(1), cur.plusDays(1).plusHours(2));
            cur = cur.plusDays(1).plusHours(2);
        }
        insertSpan(EQ_B, "RUNNING", null, cur, W_TO);

        EquipmentReliabilitySummary s = reportService.equipmentReliability(WEEK_FROM, WEEK_TO, null).summary();

        assertEquals(4, s.failureCount());
        // 行平均 = (30 + 120) / 2 = 75；池化 = (30 + 360) / 4 = 97.5
        assertDecimal("97.5", s.mttrMinutes());
        assertEquals(2, s.activeEquipmentCount());
        assertEquals(390, s.failureDownMinutes());
    }

    @Test
    @DisplayName("只列窗口内有活动的设备；显式指定无活动设备时仍回一行")
    void onlyActiveEquipmentListed() {
        insertEquipment(EQ_A, "EQ-REL-N1");
        insertEquipment(EQ_B, "EQ-REL-N2");
        insertSpare(EQ_A, "ISSUED", "10.00", W_FROM.plusDays(1), null);

        EquipmentReliabilityResult all = reportService.equipmentReliability(WEEK_FROM, WEEK_TO, null);
        assertEquals(1, all.rows().size(), "只有备件单的设备也算有活动，另一台无活动不出现");
        assertEquals(EQ_A, all.rows().get(0).equipmentId());

        EquipmentReliabilityResult single = reportService.equipmentReliability(WEEK_FROM, WEEK_TO, EQ_B);
        assertEquals(1, single.rows().size());
        assertEquals(0, single.rows().get(0).failureCount());
    }

    @Test
    @DisplayName("区间校验：from>to 交换；超过 366 天报 10001；不存在的设备报 10004")
    void windowValidation() {
        insertEquipment(EQ_A, "EQ-REL-O");

        EquipmentReliabilityResult swapped = reportService.equipmentReliability(WEEK_TO, WEEK_FROM, EQ_A);
        assertEquals(WEEK_FROM.toString(), swapped.from());
        assertEquals(WEEK_TO.toString(), swapped.to());

        BusinessException tooLong = assertThrows(BusinessException.class,
                () -> reportService.equipmentReliability(WEEK_FROM, WEEK_FROM.plusDays(400), EQ_A));
        assertTrue(tooLong.getMessage().contains("366"), tooLong.getMessage());

        assertThrows(BusinessException.class,
                () -> reportService.equipmentReliability(WEEK_FROM, WEEK_TO, 9_999_999L));
    }

    @Test
    @DisplayName("设备主数据被删但区间还在：行仍出现（编码用 id 兜底），不静默丢数据")
    void spanOfDeletedEquipmentStillListed() {
        long ghost = 9_970_099L;
        insertSpan(ghost, "DOWN", R_FAIL, W_FROM.plusDays(1), W_FROM.plusDays(1).plusHours(1));

        EquipmentReliabilityResult all = reportService.equipmentReliability(WEEK_FROM, WEEK_TO, null);

        assertEquals(1, all.rows().size());
        assertEquals(String.valueOf(ghost), all.rows().get(0).equipmentCode());
        assertEquals(1, all.rows().get(0).failureCount());
        assertEquals(60, all.rows().get(0).failureDownMinutes());
    }

    @Test
    @DisplayName("已删设备只有运行区间时不出 run=0 的空行")
    void deletedEquipmentWithOnlyRunningSpanNotListed() {
        long ghost = 9_970_098L;
        insertSpan(ghost, "RUNNING", null, LocalDateTime.of(2026, 12, 9, 8, 0),
                LocalDateTime.of(2026, 12, 9, 10, 0));

        EquipmentReliabilityResult all = reportService.equipmentReliability(WEEK_FROM, WEEK_TO, null);

        assertTrue(all.rows().isEmpty(), "只有运行区间的已删设备不该补行");
        assertEquals(0, all.summary().activeEquipmentCount());
    }

    @Test
    @DisplayName("故障停机分钟（班内）与损失瀑布的「设备故障」行对得上")
    void failureShiftMinutesReconcileWithLoss() {
        insertEquipment(EQ_A, "EQ-REL-P");
        insertSpan(EQ_A, "RUNNING", null, W_FROM, W_FROM.plusDays(2));
        insertSpan(EQ_A, "DOWN", R_FAIL, W_FROM.plusDays(2), W_FROM.plusDays(2).plusHours(3));
        insertSpan(EQ_A, "RUNNING", null, W_FROM.plusDays(2).plusHours(3), W_TO);

        EquipmentReliabilityRow r = row(reportService.equipmentReliability(WEEK_FROM, WEEK_TO, EQ_A), EQ_A);

        // 全天日历下「班内」=「全天」，与瀑布同窗口无门槛的故障停机分钟一致
        assertEquals(r.failureDownMinutes(), r.failureDownShiftMinutes());
        assertEquals(180, r.failureDownShiftMinutes());
        assertEquals(180L, reportService.equipmentLoss(WEEK_FROM, WEEK_TO, EQ_A, 0)
                .lossByCategory().stream()
                .filter(x -> "EQUIP_FAILURE".equals(x.category()))
                .mapToLong(x -> x.minutes())
                .sum());
    }
}
