package com.yichen.mes.report.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 报表聚合查询（只读）。
 * 与业务模块不同，这里走 JdbcTemplate 而非 MyBatis-Plus：
 * 聚合 SQL 需要显式 GROUP BY / 子查询，绕开租户行拦截器的改写更可预期，
 * 因此所有语句都显式带 tenant_id = :tenantId 与 deleted = FALSE。
 */
@Repository
@RequiredArgsConstructor
public class ReportRepository {

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * 窗口内产出汇总。
     * 口径：合格数只取「末道工序」报工（否则同一件产品会在每道工序各算一次，产量虚高），
     * 报废数取全部工序（报废可能发生在中间工序）。末道工序判定：同工单内不存在 seq 更大的任务。
     */
    public OutputSum sumOutput(long tenantId, LocalDateTime from, LocalDateTime to) {
        String sql = """
                SELECT COALESCE(SUM(CASE WHEN NOT EXISTS (
                           SELECT 1 FROM wo_operation_task n
                           WHERE n.work_order_id = t.work_order_id AND n.seq > t.seq AND n.deleted = FALSE
                       ) THEN w.qualified_qty ELSE 0 END), 0) AS qualified_qty,
                       COALESCE(SUM(w.scrap_qty), 0) AS scrap_qty
                FROM wo_work_report w
                JOIN wo_operation_task t ON t.id = w.operation_task_id AND t.deleted = FALSE
                WHERE w.tenant_id = :tenantId AND w.deleted = FALSE AND w.status = 'CONFIRMED'
                  AND w.reported_at >= :from AND w.reported_at < :to
                """;
        return jdbc.queryForObject(sql,
                new MapSqlParameterSource("tenantId", tenantId).addValue("from", from).addValue("to", to),
                (rs, i) -> new OutputSum(rs.getBigDecimal("qualified_qty"), rs.getBigDecimal("scrap_qty")));
    }

    /** 按自然日的产量趋势（口径同 {@link #sumOutput}） */
    public List<TrendRow> outputTrend(long tenantId, LocalDateTime from, LocalDateTime to) {
        String sql = """
                SELECT CAST(w.reported_at AS DATE) AS d,
                       COALESCE(SUM(CASE WHEN NOT EXISTS (
                           SELECT 1 FROM wo_operation_task n
                           WHERE n.work_order_id = t.work_order_id AND n.seq > t.seq AND n.deleted = FALSE
                       ) THEN w.qualified_qty ELSE 0 END), 0) AS qualified_qty,
                       COALESCE(SUM(w.scrap_qty), 0) AS scrap_qty
                FROM wo_work_report w
                JOIN wo_operation_task t ON t.id = w.operation_task_id AND t.deleted = FALSE
                WHERE w.tenant_id = :tenantId AND w.deleted = FALSE AND w.status = 'CONFIRMED'
                  AND w.reported_at >= :from AND w.reported_at < :to
                GROUP BY CAST(w.reported_at AS DATE)
                ORDER BY d
                """;
        return jdbc.query(sql,
                new MapSqlParameterSource("tenantId", tenantId).addValue("from", from).addValue("to", to),
                (rs, i) -> new TrendRow(rs.getDate("d").toLocalDate(),
                        rs.getBigDecimal("qualified_qty"), rs.getBigDecimal("scrap_qty")));
    }

    /** 工单状态分布 */
    public List<StatusCountRow> countWorkOrderByStatus(long tenantId) {
        String sql = "SELECT status, COUNT(*) AS cnt FROM wo_order "
                + "WHERE tenant_id = :tenantId AND deleted = FALSE GROUP BY status";
        return jdbc.query(sql, new MapSqlParameterSource("tenantId", tenantId),
                (rs, i) -> new StatusCountRow(rs.getString("status"), rs.getLong("cnt")));
    }

    /** 窗口内完工工单的准时完工统计 */
    public OnTimeRow onTimeStat(long tenantId, LocalDateTime from) {
        String sql = """
                SELECT COUNT(*) AS total,
                       COALESCE(SUM(CASE WHEN actual_end_time IS NOT NULL AND plan_end_time IS NOT NULL
                                          AND actual_end_time <= plan_end_time THEN 1 ELSE 0 END), 0) AS ontime
                FROM wo_order
                WHERE tenant_id = :tenantId AND deleted = FALSE
                  AND status IN ('COMPLETED', 'CLOSED') AND actual_end_time >= :from
                """;
        return jdbc.queryForObject(sql,
                new MapSqlParameterSource("tenantId", tenantId).addValue("from", from),
                (rs, i) -> new OnTimeRow(rs.getLong("total"), rs.getLong("ontime")));
    }

    /** 窗口内已判定检验单的合格统计 */
    public PassRow inspectionPassStat(long tenantId, LocalDateTime from) {
        String sql = """
                SELECT COUNT(*) AS total,
                       COALESCE(SUM(CASE WHEN result = 'PASS' THEN 1 ELSE 0 END), 0) AS passed
                FROM qa_inspection_order
                WHERE tenant_id = :tenantId AND deleted = FALSE
                  AND result IS NOT NULL AND inspected_at >= :from
                """;
        return jdbc.queryForObject(sql,
                new MapSqlParameterSource("tenantId", tenantId).addValue("from", from),
                (rs, i) -> new PassRow(rs.getLong("total"), rs.getLong("passed")));
    }

    /** 未关闭 NCR 数量 */
    public long countOpenNcr(long tenantId) {
        String sql = "SELECT COUNT(*) FROM qa_ncr WHERE tenant_id = :tenantId AND deleted = FALSE AND status <> 'CLOSED'";
        Long v = jdbc.queryForObject(sql, new MapSqlParameterSource("tenantId", tenantId), Long.class);
        return v == null ? 0 : v;
    }

    /** 已派工/执行中的工序任务数（在制待办） */
    public long countPendingTasks(long tenantId) {
        String sql = "SELECT COUNT(*) FROM wo_operation_task WHERE tenant_id = :tenantId AND deleted = FALSE "
                + "AND status IN ('DISPATCHED', 'IN_PROGRESS')";
        Long v = jdbc.queryForObject(sql, new MapSqlParameterSource("tenantId", tenantId), Long.class);
        return v == null ? 0 : v;
    }

    /** OEE 分子分母：窗口内已完工工序任务的标准工时、实际工时与数量 */
    public List<OeeTaskRow> completedTasksWithHours(long tenantId, LocalDateTime from) {
        String sql = """
                SELECT t.id              AS task_id,
                       t.qualified_qty   AS qualified_qty,
                       t.scrap_qty       AS scrap_qty,
                       t.started_at      AS started_at,
                       t.finished_at     AS finished_at,
                       op.std_minutes    AS std_minutes,
                       COALESCE((SELECT SUM(w.work_minutes) FROM wo_work_report w
                                 WHERE w.operation_task_id = t.id AND w.deleted = FALSE
                                   AND w.status = 'CONFIRMED'), 0) AS work_minutes
                FROM wo_operation_task t
                JOIN base_operation op ON op.id = t.operation_id AND op.deleted = FALSE
                WHERE t.tenant_id = :tenantId AND t.deleted = FALSE
                  AND t.status = 'COMPLETED' AND t.finished_at >= :from
                """;
        return jdbc.query(sql,
                new MapSqlParameterSource("tenantId", tenantId).addValue("from", from),
                (rs, i) -> new OeeTaskRow(
                        rs.getLong("task_id"),
                        rs.getBigDecimal("qualified_qty"),
                        rs.getBigDecimal("scrap_qty"),
                        rs.getTimestamp("started_at") == null ? null : rs.getTimestamp("started_at").toLocalDateTime(),
                        rs.getTimestamp("finished_at") == null ? null : rs.getTimestamp("finished_at").toLocalDateTime(),
                        rs.getBigDecimal("std_minutes"),
                        rs.getLong("work_minutes")));
    }

    /** 异常事件（用于统计停机时长） */
    public List<DowntimeRow> downtimeEvents(long tenantId, LocalDateTime from) {
        String sql = """
                SELECT operation_task_id, type, created_time, closed_at
                FROM wo_exception_event
                WHERE tenant_id = :tenantId AND deleted = FALSE
                  AND operation_task_id IS NOT NULL AND created_time >= :from
                """;
        return jdbc.query(sql,
                new MapSqlParameterSource("tenantId", tenantId).addValue("from", from),
                (rs, i) -> new DowntimeRow(
                        rs.getLong("operation_task_id"),
                        rs.getString("type"),
                        rs.getTimestamp("created_time") == null ? null : rs.getTimestamp("created_time").toLocalDateTime(),
                        rs.getTimestamp("closed_at") == null ? null : rs.getTimestamp("closed_at").toLocalDateTime()));
    }

    /**
     * 设备状态区间（窗口内有交集即可，Open 端由调用方传入的 to 收口）。
     * 只取 state 三值，其它脏数据按 IDLE 计入，避免因为一个坏值整行消失。
     */
    public List<EquipmentSpanRow> equipmentSpans(long tenantId, LocalDateTime from, LocalDateTime to,
                                                 Long equipmentId) {
        String sql = """
                SELECT s.equipment_id, e.code AS equipment_code, s.state, s.reason_code,
                       s.start_time, s.end_time
                FROM dev_state_span s
                LEFT JOIN base_equipment e ON e.id = s.equipment_id AND e.deleted = FALSE
                WHERE s.tenant_id = :tenantId AND s.deleted = FALSE
                  AND s.start_time < :to
                  AND (s.end_time IS NULL OR s.end_time > :from)
                  AND (:equipmentId IS NULL OR s.equipment_id = :equipmentId)
                ORDER BY s.equipment_id, s.start_time
                """;
        return jdbc.query(sql,
                new MapSqlParameterSource("tenantId", tenantId)
                        .addValue("from", from)
                        .addValue("to", to)
                        // PG 对 NULL 参数无法推断类型，必须显式给 BIGINT（H2 宽松会掩盖这个问题）
                        .addValue("equipmentId", equipmentId, java.sql.Types.BIGINT),
                (rs, i) -> new EquipmentSpanRow(
                        rs.getLong("equipment_id"),
                        rs.getString("equipment_code"),
                        rs.getString("state"),
                        rs.getString("reason_code"),
                        rs.getTimestamp("start_time") == null ? null : rs.getTimestamp("start_time").toLocalDateTime(),
                        rs.getTimestamp("end_time") == null ? null : rs.getTimestamp("end_time").toLocalDateTime()));
    }

    /**
     * 窗口内按设备汇总的报工产出。
     * ideal_minutes = Σ(合格数 × 工序标准工时)，标准工时为空的工序不计入理想时间（性能会偏低而不是虚高）。
     */
    public List<EquipmentOutputRow> equipmentOutput(long tenantId, LocalDateTime from, LocalDateTime to) {
        String sql = """
                SELECT t.equipment_id,
                       COALESCE(SUM(w.qualified_qty), 0) AS qualified_qty,
                       COALESCE(SUM(w.scrap_qty), 0) AS scrap_qty,
                       COALESCE(SUM(w.qualified_qty * COALESCE(op.std_minutes, 0)), 0) AS ideal_minutes
                FROM wo_work_report w
                JOIN wo_operation_task t ON t.id = w.operation_task_id AND t.deleted = FALSE
                LEFT JOIN base_operation op ON op.id = t.operation_id AND op.deleted = FALSE
                WHERE w.tenant_id = :tenantId AND w.deleted = FALSE AND w.status = 'CONFIRMED'
                  AND t.equipment_id IS NOT NULL
                  AND w.reported_at >= :from AND w.reported_at < :to
                GROUP BY t.equipment_id
                """;
        return jdbc.query(sql,
                new MapSqlParameterSource("tenantId", tenantId)
                        .addValue("from", from)
                        .addValue("to", to),
                (rs, i) -> new EquipmentOutputRow(
                        rs.getLong("equipment_id"),
                        rs.getBigDecimal("qualified_qty"),
                        rs.getBigDecimal("scrap_qty"),
                        rs.getBigDecimal("ideal_minutes")));
    }

    /** 停机原因主数据（M35）：帕累托的名称与分类都从这里取，区间只存 code */
    public List<StopReasonRow> stopReasons(long tenantId) {
        String sql = """
                SELECT code, name, loss_category, planned FROM dev_stop_reason
                WHERE tenant_id = :tenantId AND deleted = FALSE
                ORDER BY sort_no, code
                """;
        return jdbc.query(sql, new MapSqlParameterSource("tenantId", tenantId),
                (rs, i) -> new StopReasonRow(
                        rs.getString("code"),
                        rs.getString("name"),
                        rs.getString("loss_category"),
                        rs.getBoolean("planned")));
    }

    /** 参与统计的设备数（日历时间的乘数）；指定设备时只看它 */
    public long equipmentCount(long tenantId, Long equipmentId) {
        String sql = """
                SELECT COUNT(1) FROM base_equipment
                WHERE tenant_id = :tenantId AND deleted = FALSE
                  AND (:equipmentId IS NULL OR id = :equipmentId)
                """;
        Long count = jdbc.queryForObject(sql,
                new MapSqlParameterSource("tenantId", tenantId)
                        .addValue("equipmentId", equipmentId, java.sql.Types.BIGINT),
                Long.class);
        return count == null ? 0 : count;
    }

    public record StopReasonRow(String code, String name, String lossCategory, Boolean planned) {
    }

    /** 设备基础信息（只取参与统计的那些） */
    public List<EquipmentInfoRow> equipmentInfos(long tenantId, List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        String sql = """
                SELECT id, code, name FROM base_equipment
                WHERE tenant_id = :tenantId AND deleted = FALSE AND id IN (:ids)
                """;
        return jdbc.query(sql,
                new MapSqlParameterSource("tenantId", tenantId).addValue("ids", ids),
                (rs, i) -> new EquipmentInfoRow(rs.getLong("id"), rs.getString("code"), rs.getString("name")));
    }

    public record EquipmentSpanRow(Long equipmentId, String equipmentCode, String state, String reasonCode,
                                   LocalDateTime start, LocalDateTime end) {
    }

    public record EquipmentOutputRow(Long equipmentId, BigDecimal qualifiedQty, BigDecimal scrapQty,
                                     BigDecimal idealMinutes) {
    }

    public record EquipmentInfoRow(Long id, String code, String name) {
    }

    /** 可做 SPC 分析的检验项（实测值条数 ≥ 3） */
    public List<SpcItemRow> spcItems(long tenantId) {
        String sql = """
                SELECT i.item_name AS item_name, COUNT(*) AS cnt
                FROM qa_inspection_item i
                JOIN qa_inspection_order o ON o.id = i.inspection_order_id AND o.deleted = FALSE
                WHERE i.tenant_id = :tenantId AND i.deleted = FALSE
                  AND i.measured_value IS NOT NULL AND o.result IS NOT NULL
                GROUP BY i.item_name
                HAVING COUNT(*) >= 3
                ORDER BY cnt DESC
                """;
        return jdbc.query(sql, new MapSqlParameterSource("tenantId", tenantId),
                (rs, i) -> new SpcItemRow(rs.getString("item_name"), rs.getLong("cnt")));
    }

    /** 指定检验项的实测值序列 */
    public List<SpcPointRow> spcPoints(long tenantId, String itemName, int limit) {
        String sql = """
                SELECT i.measured_value AS measured_value,
                       i.upper_value    AS upper_value,
                       i.lower_value    AS lower_value,
                       o.doc_no         AS doc_no,
                       o.inspected_at   AS inspected_at
                FROM qa_inspection_item i
                JOIN qa_inspection_order o ON o.id = i.inspection_order_id AND o.deleted = FALSE
                WHERE i.tenant_id = :tenantId AND i.deleted = FALSE
                  AND i.item_name = :itemName AND i.measured_value IS NOT NULL AND o.result IS NOT NULL
                ORDER BY o.inspected_at, i.id
                LIMIT :lim
                """;
        return jdbc.query(sql, new MapSqlParameterSource("tenantId", tenantId)
                        .addValue("itemName", itemName).addValue("lim", limit),
                (rs, i) -> new SpcPointRow(
                        rs.getString("measured_value"),
                        rs.getBigDecimal("upper_value"),
                        rs.getBigDecimal("lower_value"),
                        rs.getString("doc_no"),
                        rs.getTimestamp("inspected_at") == null ? null : rs.getTimestamp("inspected_at").toLocalDateTime()));
    }

    public record OutputSum(BigDecimal qualifiedQty, BigDecimal scrapQty) {
    }

    public record TrendRow(LocalDate date, BigDecimal qualifiedQty, BigDecimal scrapQty) {
    }

    public record StatusCountRow(String status, long count) {
    }

    public record OnTimeRow(long total, long ontime) {
    }

    public record PassRow(long total, long passed) {
    }

    public record OeeTaskRow(Long taskId, BigDecimal qualifiedQty, BigDecimal scrapQty,
                             LocalDateTime startedAt, LocalDateTime finishedAt,
                             BigDecimal stdMinutes, long workMinutes) {
    }

    public record DowntimeRow(Long taskId, String type, LocalDateTime start, LocalDateTime end) {
    }

    public record SpcItemRow(String itemName, long count) {
    }

    public record SpcPointRow(String measuredValue, BigDecimal upper, BigDecimal lower,
                              String docNo, LocalDateTime inspectedAt) {
    }
}
