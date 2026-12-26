package com.yichen.mes.openapi.mapper;

import com.yichen.mes.openapi.reconcile.ReconcileDocRow;
import com.yichen.mes.openapi.reconcile.ReconcileEventRow;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;

/**
 * 对账取数（M106）：三类已过账单据 + 它们的 Outbox 事件。
 *
 * <p>为什么不用现成的 Mapper 实体查询：对账只需要「单据号 + 数量合计 + 金额合计」三列，
 * 走实体要 select 全部映射列（含 BaseEntity 的 doc_no，坑：V1 的 sys_org 就是这么 500 的），
 * 而且领料要与行表聚合。这里全部用 {@code @Select} 手写聚合，一次一条 SQL 取整批。
 *
 * <p>{@code deleted} 条件一律手写——自定义 {@code @Select} 不会被 {@code @TableLogic} 追加；
 * {@code tenant_id} 由租户拦截器自动补，手写会变成两个条件。
 */
@Mapper
public interface ErpReconcileQueryMapper {

    /** 已发料的领料单（含整单红冲的 REVERSED：期望净量为 0） */
    @Select("""
            SELECT i.doc_no AS docNo, 'ISSUE' AS docType,
                   CAST(i.issue_time AS DATE) AS docDate, i.work_order_doc_no AS workOrderDocNo,
                   COALESCE(SUM(l.issue_qty), 0) AS mesQty,
                   COALESCE(SUM(l.issued_cost_amount), 0) AS mesAmount,
                   i.status AS docStatus
            FROM wo_material_issue i
            LEFT JOIN wo_material_issue_line l ON l.issue_id = i.id AND l.deleted = FALSE
            WHERE i.deleted = FALSE AND i.status IN ('ISSUED', 'REVERSED')
              AND i.issue_time >= #{from} AND i.issue_time < CAST(#{to} AS DATE) + 1
            GROUP BY i.id, i.doc_no, i.issue_time, i.work_order_doc_no, i.status
            ORDER BY i.issue_time, i.doc_no
            """)
    List<ReconcileDocRow> selectIssues(@Param("from") LocalDate from, @Param("to") LocalDate to);

    /** 已退料的退料单（数量列是 wo_material_return_line.qty，不是 return_qty） */
    @Select("""
            SELECT r.doc_no AS docNo, 'RETURN' AS docType,
                   CAST(r.return_time AS DATE) AS docDate, r.work_order_doc_no AS workOrderDocNo,
                   COALESCE(SUM(l.qty), 0) AS mesQty,
                   CAST(0 AS DECIMAL(18,4)) AS mesAmount,
                   r.status AS docStatus
            FROM wo_material_return r
            LEFT JOIN wo_material_return_line l ON l.return_id = r.id AND l.deleted = FALSE
            WHERE r.deleted = FALSE AND r.status = 'RETURNED'
              AND r.return_time >= #{from} AND r.return_time < CAST(#{to} AS DATE) + 1
            GROUP BY r.id, r.doc_no, r.return_time, r.work_order_doc_no, r.status
            ORDER BY r.return_time, r.doc_no
            """)
    List<ReconcileDocRow> selectReturns(@Param("from") LocalDate from, @Param("to") LocalDate to);

    /**
     * 已完工的工单。数量取 {@code produced_qty}（累计完工量）——
     * 一张工单可能分多次完工、写多条 MES_IN，对账比的是累计值。
     */
    @Select("""
            SELECT w.doc_no AS docNo, 'COMPLETE' AS docType,
                   CAST(w.actual_end_time AS DATE) AS docDate, w.doc_no AS workOrderDocNo,
                   COALESCE(w.produced_qty, 0) AS mesQty,
                   CAST(0 AS DECIMAL(18,4)) AS mesAmount,
                   w.status AS docStatus
            FROM wo_order w
            WHERE w.deleted = FALSE AND w.status = 'COMPLETED'
              AND COALESCE(w.produced_qty, 0) > 0
              AND w.actual_end_time >= #{from} AND w.actual_end_time < CAST(#{to} AS DATE) + 1
            ORDER BY w.actual_end_time, w.doc_no
            """)
    List<ReconcileDocRow> selectCompletions(@Param("from") LocalDate from, @Param("to") LocalDate to);

    /**
     * 这批单据号对应的全部 Outbox 事件（同一单号可能有多条：领料 + 红冲、分批完工）。
     *
     * <p>排除 {@code INSPECTION_DECIDED}：它只搬库存状态、不产生库存流水（设计 §3 第 2 条），
     * 拉进来会让每张质检单都被报成「ERP 无流水」。
     */
    @Select("""
            <script>
            SELECT doc_no AS docNo, topic, send_status AS sendStatus,
                   retry_count AS retryCount, last_error AS lastError, created_time AS createdTime
            FROM sys_outbox
            WHERE deleted = FALSE AND doc_no IN
              <foreach collection="docNos" item="d" open="(" separator="," close=")">#{d}</foreach>
              AND topic &lt;&gt; 'INSPECTION_DECIDED'
            ORDER BY created_time, id
            </script>
            """)
    List<ReconcileEventRow> selectEvents(@Param("docNos") Collection<String> docNos);

    /** 区间内「doc_no 为空」的历史事件数：只用于页面提示口径，不参与对账 */
    @Select("""
            <script>
            SELECT COUNT(1) FROM sys_outbox
            WHERE deleted = FALSE AND doc_no IS NULL AND topic &lt;&gt; 'INSPECTION_DECIDED'
              AND created_time &gt;= #{from} AND created_time &lt; CAST(#{to} AS DATE) + 1
            </script>
            """)
    int countLegacyEvents(@Param("from") LocalDate from, @Param("to") LocalDate to);
}
