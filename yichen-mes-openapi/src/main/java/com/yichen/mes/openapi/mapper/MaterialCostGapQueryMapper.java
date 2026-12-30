package com.yichen.mes.openapi.mapper;

import com.yichen.mes.openapi.dto.CostGapPage;
import com.yichen.mes.openapi.dto.CostGapRow;
import com.yichen.mes.openapi.dto.GapEventRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

/**
 * 成本缺口台账取数（M107 领料缺口 + M109 退料偏差）：一行可能是「领料没成本」或「退料成本写偏」。
 *
 * <p>为什么放在 openapi 模块而不是 execution：缺口是「ERP 成本没回来」这件事的视角，
 * 与 M106 的 {@code ErpReconcileQueryMapper} 同款——只读 wo_* 表、不写。
 * <b>必须在 mapper 包下</b>（AGENTS 坑 155）。
 *
 * <p>{@code deleted} 手写、{@code tenant_id} 交给租户拦截器（同 M106 注记）。
 * 口径两条（互斥，靠 issued_cost_amount 区分，所以并集天然不需要去重）：
 * 领料缺口 {@code issue_qty>0 AND issued_cost_amount=0}；
 * 退料偏差 {@code returned_qty>0 AND issued_cost_amount>0 AND returned_cost_amount <> 应回写}。
 * 详见 docs/material-cost-gap-design.md §3 与 docs/return-cost-gap-design.md §3。
 */
@Mapper
public interface MaterialCostGapQueryMapper {

    /**
     * 应回写退料成本的表达式（M109）：原领料单价 × 累计退量。
     * 与 {@code MaterialCostBackfillService} 的重算算法必须逐字一致——台账判据与补齐算法不同源，
     * 就会出现「页面判偏差、补齐不改」（docs/return-cost-gap-design.md §4）。
     */
    String EXPECTED_RETURN_COST =
            "ROUND(l.issued_cost_amount / l.issue_qty * l.returned_qty, 4)";

    /** 是否为领料缺口行（=0）；否则是退料偏差行 */
    String IS_ISSUE_GAP = "COALESCE(l.issued_cost_amount, 0) = 0";

    String GAP_WHERE = """
            FROM wo_material_issue_line l
            JOIN wo_material_issue h ON h.id = l.issue_id
            WHERE h.deleted = FALSE AND l.deleted = FALSE AND h.status = 'ISSUED'
              AND (
                    (COALESCE(l.issue_qty, 0) > 0 AND COALESCE(l.issued_cost_amount, 0) = 0)
                 OR (COALESCE(l.returned_qty, 0) > 0 AND COALESCE(l.issued_cost_amount, 0) > 0
                     AND COALESCE(l.issue_qty, 0) > 0
                     AND COALESCE(l.returned_cost_amount, 0) != ROUND(l.issued_cost_amount / l.issue_qty * l.returned_qty, 4))
                  )
            """;

    @Select("""
            <script>
            SELECT l.id AS lineId, h.doc_no AS issueDocNo, h.work_order_doc_no AS workOrderDocNo,
                   l.line_no AS lineNo, l.material_id AS materialId, l.material_code AS materialCode,
                   l.issue_qty AS issueQty, l.returned_qty AS returnedQty,
                   l.issued_cost_amount AS issuedCostAmount, h.issue_time AS issueTime,
                   l.returned_cost_amount AS returnedCostAmount,
                   h.subcontract_no AS subcontractNo,
                   CASE WHEN COALESCE(l.issued_cost_amount, 0) = 0 THEN 'ISSUE' ELSE 'RETURN' END AS gapType,
                   CASE WHEN COALESCE(l.issued_cost_amount, 0) = 0 THEN NULL
                        ELSE
                        """ + EXPECTED_RETURN_COST + """
                   END AS expectedReturnedCost
            """ + GAP_WHERE + """
              <if test="docNo != null"> AND h.doc_no LIKE CONCAT('%', #{docNo}, '%') </if>
              <if test="workOrderDocNo != null"> AND h.work_order_doc_no LIKE CONCAT('%', #{workOrderDocNo}, '%') </if>
              <if test="materialCode != null"> AND l.material_code LIKE CONCAT('%', #{materialCode}, '%') </if>
            ORDER BY h.issue_time DESC NULLS LAST, h.doc_no DESC, l.line_no
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<CostGapRow> selectGapRows(@Param("docNo") String docNo,
                                   @Param("workOrderDocNo") String workOrderDocNo,
                                   @Param("materialCode") String materialCode,
                                   @Param("limit") int limit,
                                   @Param("offset") int offset);

    /**
     * 汇总与列表共用同一段 WHERE——过滤只影响展示也影响汇总，二者必须同口径（设计 §6.1）。
     * 缺口数量按类型取：领料缺口看 {@code issue_qty}、退料偏差看 {@code returned_qty}（M109）。
     */
    @Select("<script>"
            + "SELECT COUNT(1) AS gapLines, COUNT(DISTINCT h.doc_no) AS gapDocs,"
            + " COALESCE(SUM(CASE WHEN " + IS_ISSUE_GAP + " THEN 1 ELSE 0 END), 0) AS issueGapLines,"
            + " COALESCE(SUM(CASE WHEN " + IS_ISSUE_GAP + " THEN 0 ELSE 1 END), 0) AS returnGapLines,"
            + " COALESCE(SUM(CASE WHEN " + IS_ISSUE_GAP + " THEN l.issue_qty ELSE l.returned_qty END), 0) AS gapQty "
            + GAP_WHERE
            + "<if test=\"docNo != null\"> AND h.doc_no LIKE CONCAT('%', #{docNo}, '%') </if>"
            + "<if test=\"workOrderDocNo != null\"> AND h.work_order_doc_no LIKE CONCAT('%', #{workOrderDocNo}, '%') </if>"
            + "<if test=\"materialCode != null\"> AND l.material_code LIKE CONCAT('%', #{materialCode}, '%') </if>"
            + "</script>")
    CostGapPage.Summary selectGapSummary(@Param("docNo") String docNo,
                                        @Param("workOrderDocNo") String workOrderDocNo,
                                        @Param("materialCode") String materialCode);

    /** 缺口涉及的领料单号（去重）：一键补齐不传单号时用，多取 1 条用来探测「是否被截断」 */
    @Select("""
            <script>
            SELECT DISTINCT h.doc_no
            """ + GAP_WHERE + """
            ORDER BY h.doc_no
            LIMIT #{limit}
            </script>
            """)
    List<String> selectGapDocNos(@Param("limit") int limit);

    /**
     * 这些领料单里**退料成本与应回写值不一致**的行（M109 纠偏用）。
     *
     * <p>关键是 {@code expectedReturnedCost} 用与台账判据**同一个表达式**算出：
     * 写进去的值就是判据里那个值，写完必然不再判偏差（设计 §4「判据与算法必须同源」）。
     * Java 侧不重算，避免除法精度差一位导致「写完还判缺」。
     */
    @Select("""
            <script>
            SELECT l.id AS lineId, h.doc_no AS issueDocNo, l.line_no AS lineNo,
                   l.returned_qty AS returnedQty, l.issued_cost_amount AS issuedCostAmount,
                   l.returned_cost_amount AS returnedCostAmount,
                   'RETURN' AS gapType,
            """ + EXPECTED_RETURN_COST + """
                   AS expectedReturnedCost
            FROM wo_material_issue_line l
            JOIN wo_material_issue h ON h.id = l.issue_id
            WHERE h.deleted = FALSE AND l.deleted = FALSE AND h.status = 'ISSUED'
              AND COALESCE(l.issued_cost_amount, 0) > 0 AND COALESCE(l.returned_qty, 0) > 0
              AND COALESCE(l.issue_qty, 0) > 0
              AND COALESCE(l.returned_cost_amount, 0) != ROUND(l.issued_cost_amount / l.issue_qty * l.returned_qty, 4)
              AND h.doc_no IN
              <foreach collection="docNos" item="d" open="(" separator="," close=")">#{d}</foreach>
            ORDER BY h.doc_no, l.line_no
            </script>
            """)
    List<CostGapRow> selectReturnMissRows(@Param("docNos") Collection<String> docNos);

    /** 这些单号的 MATERIAL_ISSUED 事件状态（同一单号可能有多条：重投会复用同一行，红冲另有事件） */
    @Select("""
            <script>
            SELECT doc_no AS docNo, send_status AS sendStatus, last_error AS lastError
            FROM sys_outbox
            WHERE deleted = FALSE AND topic = 'MATERIAL_ISSUED' AND doc_no IN
              <foreach collection="docNos" item="d" open="(" separator="," close=")">#{d}</foreach>
            </script>
            """)
    List<GapEventRow> selectIssueEvents(@Param("docNos") Collection<String> docNos);

    /**
     * 缺口里事件状态为 DEAD 的领料单号（M108 重推用）。多取 1 条用来探测截断。
     * 与 {@link #GAP_WHERE} 同口径，保证「页面上看到的 DEAD 行」= 「重推的目标」。
     */
    @Select("""
            <script>
            SELECT DISTINCT h.doc_no
            """ + GAP_WHERE + """
              AND EXISTS (SELECT 1 FROM sys_outbox o
                          WHERE o.doc_no = h.doc_no AND o.deleted = FALSE
                            AND o.topic = 'MATERIAL_ISSUED' AND o.send_status = 'DEAD')
            ORDER BY h.doc_no
            LIMIT #{limit}
            </script>
            """)
    List<String> selectDeadGapDocNos(@Param("limit") int limit);

    /** 指定单号里 FAILED/DEAD 的 MATERIAL_ISSUED 事件 id（只取 id，状态机交给 OutboxOpsService） */
    @Select("""
            <script>
            SELECT id
            FROM sys_outbox
            WHERE deleted = FALSE AND topic = 'MATERIAL_ISSUED'
              AND send_status IN ('FAILED', 'DEAD')
              AND doc_no IN
              <foreach collection="docNos" item="d" open="(" separator="," close=")">#{d}</foreach>
            ORDER BY id
            </script>
            """)
    List<Long> selectRetryableEventIds(@Param("docNos") Collection<String> docNos);

    /** 指定单号里存在 ANY 状态 MATERIAL_ISSUED 事件的单号（用来区分「没有事件」与「事件状态正常」） */
    @Select("""
            <script>
            SELECT DISTINCT doc_no
            FROM sys_outbox
            WHERE deleted = FALSE AND topic = 'MATERIAL_ISSUED'
              AND doc_no IN
              <foreach collection="docNos" item="d" open="(" separator="," close=")">#{d}</foreach>
            </script>
            """)
    List<String> selectDocNosWithAnyEvent(@Param("docNos") Collection<String> docNos);
}
