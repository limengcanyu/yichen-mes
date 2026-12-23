package com.yichen.mes;

import com.yichen.mes.collector.dto.SpanReasonRequest;
import com.yichen.mes.collector.dto.StopReasonRequest;
import com.yichen.mes.collector.dto.StopReasonView;
import com.yichen.mes.collector.dto.UnclassifiedSpanView;
import com.yichen.mes.collector.service.StopReasonService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.framework.config.TenantContext;
import com.yichen.mes.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M35 停机原因主数据 + 补原因（集成，真实 PostgreSQL）。
 *
 * <p>四条不变量：编码是稳定标识（不可改）、被引用只能停用不能删、只有 DOWN 能补原因、
 * 同原因重复补录幂等且不刷新补录人。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StopReasonTest extends PostgresIntegrationTest {

    private static final Long TENANT = 1L;
    private static final Long EQUIPMENT = 9_980_101L;
    private static final Long USER = 7L;

    @Autowired
    private StopReasonService service;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(TENANT);
        // 补录人会落 reason_updated_by，模拟已登录
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(USER, null, List.of()));
        jdbc.update("INSERT INTO base_equipment (id, tenant_id, code, name, status) "
                + "VALUES (?,?,?,?,'RUNNING')", EQUIPMENT, TENANT, "EQ-STOP-1", "停机测试设备");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    @Test
    @DisplayName("V45 种子带出 8 条原因，计划停机与设备故障分类正确")
    void seedReasonsPresent() {
        List<StopReasonView> rows = service.list(true);
        List<String> codes = rows.stream().map(StopReasonView::getCode).toList();
        assertTrue(codes.containsAll(List.of("PM", "NO_ORDER", "BREAK", "EQUIP_FAULT",
                "SETUP", "MATERIAL_WAIT", "QUALITY_HOLD", "TRIAL")), "种子原因不全：" + codes);

        StopReasonView pm = rows.stream().filter(r -> "PM".equals(r.getCode())).findFirst().orElseThrow();
        assertTrue(pm.getPlanned(), "计划保养必须标为计划停机");
        assertEquals("外部因素", pm.getLossCategoryLabel());

        StopReasonView fault = rows.stream().filter(r -> "EQUIP_FAULT".equals(r.getCode())).findFirst().orElseThrow();
        assertFalse(fault.getPlanned());
        assertEquals("EQUIP_FAILURE", fault.getLossCategory());
    }

    @Test
    @DisplayName("编码重复直接拒绝（历史区间只存 code，撞了就没法解释）")
    void createRejectsDuplicateCode() {
        StopReasonRequest request = request("pm", "重复的计划保养", "EXTERNAL", true);
        BusinessException ex = assertThrows(BusinessException.class, () -> service.create(request));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    @Test
    @DisplayName("修改忽略 code：编码是稳定标识")
    void updateIgnoresCode() {
        Long id = service.create(request("TST_RENAME", "原名", "EQUIP_FAILURE", false)).getId();

        StopReasonRequest patch = request("CHANGED", "改名后", "EQUIP_FAILURE", false);
        StopReasonView updated = service.update(id, patch);

        assertEquals("TST_RENAME", updated.getCode());
        assertEquals("改名后", updated.getName());
        assertEquals("TST_RENAME", jdbc.queryForObject(
                "SELECT code FROM dev_stop_reason WHERE id = ?", String.class, id));
    }

    @Test
    @DisplayName("被停机记录引用的原因不能删，只能停用")
    void removeRejectsWhenReferenced() {
        Long id = service.create(request("TST_INUSE", "被引用", "EQUIP_FAILURE", false)).getId();
        insertSpan("DOWN", "TST_INUSE", base(), base().plusMinutes(30));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.remove(id));
        assertEquals(ErrorCode.STOP_REASON_IN_USE.getCode(), ex.getCode());
        assertTrue(service.list(true).stream().anyMatch(r -> id.equals(r.getId())), "拒绝后不能被删掉");
    }

    @Test
    @DisplayName("没被引用的原因可以删（逻辑删除，列表不再出现）")
    void removeUnused() {
        Long id = service.create(request("TST_DEL", "待删", "EXTERNAL", false)).getId();
        service.remove(id);

        assertFalse(service.list(true).stream().anyMatch(r -> id.equals(r.getId())));
        assertEquals(Boolean.TRUE, jdbc.queryForObject(
                "SELECT deleted FROM dev_stop_reason WHERE id = ?", Boolean.class, id));
    }

    @Test
    @DisplayName("给 DOWN 区间补原因落库并记录补录人；同原因重复补录不刷新补录人")
    void assignReasonOnDownSpan() {
        Long spanId = insertSpan("DOWN", null, base(), base().plusMinutes(45));

        service.assignReason(spanId, "equip_fault"); // 大小写归一
        assertEquals("EQUIP_FAULT", jdbc.queryForObject(
                "SELECT reason_code FROM dev_state_span WHERE id = ?", String.class, spanId));
        assertEquals(USER, jdbc.queryForObject(
                "SELECT reason_updated_by FROM dev_state_span WHERE id = ?", Long.class, spanId));

        // 同原因重复点：幂等，不刷新补录人与时间
        jdbc.update("UPDATE dev_state_span SET reason_updated_time = ? WHERE id = ?",
                Timestamp.valueOf(base().plusDays(1)), spanId);
        service.assignReason(spanId, "EQUIP_FAULT");
        assertEquals(Timestamp.valueOf(base().plusDays(1)), jdbc.queryForObject(
                "SELECT reason_updated_time FROM dev_state_span WHERE id = ?", Timestamp.class, spanId));
    }

    @Test
    @DisplayName("只有 DOWN 能补原因，运行/闲置区间拒绝")
    void assignRejectsNonDownSpan() {
        Long spanId = insertSpan("RUNNING", null, base(), base().plusMinutes(10));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.assignReason(spanId, "EQUIP_FAULT"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    @Test
    @DisplayName("停用的原因不能被补录（历史保留，但不给新记录用）")
    void assignRejectsDisabledReason() {
        StopReasonRequest request = request("TST_OFF", "已停用", "EQUIP_FAILURE", false);
        request.setEnabled(false);
        service.create(request);
        Long spanId = insertSpan("DOWN", null, base(), base().plusMinutes(20));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.assignReason(spanId, "TST_OFF"));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getCode());
    }

    @Test
    @DisplayName("未分类列表只返回没有原因的 DOWN 区间，并按窗口裁剪时长")
    void unclassifiedOnlyOpenReasonDown() {
        insertSpan("DOWN", null, base(), base().plusMinutes(45));
        insertSpan("DOWN", "EQUIP_FAULT", base().plusMinutes(50), base().plusMinutes(80));
        insertSpan("RUNNING", null, base().plusMinutes(80), base().plusMinutes(90));

        List<UnclassifiedSpanView> rows = service.unclassified(base().minusHours(1), base().plusHours(2), 50);

        assertEquals(1, rows.size());
        assertEquals(EQUIPMENT, rows.get(0).getEquipmentId());
        assertEquals("EQ-STOP-1", rows.get(0).getEquipmentCode());
        assertEquals(45L, rows.get(0).getMinutes());
        assertNotNull(rows.get(0).getStartTime());
    }

    // ------------------------------------------------------------------ helpers

    private static LocalDateTime base() {
        return LocalDateTime.of(2026, 12, 16, 8, 0);
    }

    private static StopReasonRequest request(String code, String name, String category, boolean planned) {
        StopReasonRequest r = new StopReasonRequest();
        r.setCode(code);
        r.setName(name);
        r.setLossCategory(category);
        r.setPlanned(planned);
        return r;
    }

    /** 直接插区间：同一设备只能有一条开区间，所以这里一律给 end_time */
    private Long insertSpan(String state, String reasonCode, LocalDateTime start, LocalDateTime end) {
        Long id = com.baomidou.mybatisplus.core.toolkit.IdWorker.getId();
        jdbc.update("INSERT INTO dev_state_span (id, tenant_id, version, equipment_id, state, start_time, "
                        + "end_time, source, reason_code, deleted) VALUES (?,?,0,?,?,?,?,'SIGNAL',?,false)",
                id, TENANT, EQUIPMENT, state, Timestamp.valueOf(start), Timestamp.valueOf(end), reasonCode);
        return id;
    }
}
