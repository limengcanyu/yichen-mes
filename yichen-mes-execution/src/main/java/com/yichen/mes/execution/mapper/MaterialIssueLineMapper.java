package com.yichen.mes.execution.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.mes.execution.entity.MaterialIssueLine;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;

@Mapper
public interface MaterialIssueLineMapper extends BaseMapper<MaterialIssueLine> {

    /**
     * 累加已报废数量，带条件更新兜并发：两张报废单同时提交时先到先得。
     * <p>
     * 右式只减「已退」，**不能**再减 scrapped_qty —— 那是被更新的同一列，
     * 写成 {@code 2×scrapped + qty ≤ …} 会把正常请求拒掉。更新 0 行说明额度被别人抢了。
     */
    @Update("UPDATE wo_material_issue_line SET scrapped_qty = COALESCE(scrapped_qty, 0) + #{qty} " +
            "WHERE id = #{lineId} " +
            "AND COALESCE(scrapped_qty, 0) + #{qty} <= issue_qty - COALESCE(returned_qty, 0)")
    int addScrappedQty(@Param("lineId") Long lineId, @Param("qty") BigDecimal qty);

    /**
     * 记录已发成本（M21-B）：**覆盖写**，不是累加。
     * 一行只出库一次（幂等键 MR:单号:行号 恒定），重投时 ERP 回放同一金额，
     * 写成累加会让金额随重试次数翻倍。
     */
    @Update("UPDATE wo_material_issue_line SET issued_cost_amount = #{amount} WHERE id = #{lineId}")
    int setIssuedCost(@Param("lineId") Long lineId, @Param("amount") BigDecimal amount);

    /**
     * 累加已退成本（M21-B）：同一原领料行可能被多张退料单分次退，必须累加。
     * 退料是「按原出库价回冲」，各次金额独立正确，加起来就是该行已退总额。
     *
     * <p><b>M109 起业务侧不再调用</b>：分次退时「已写就跳过」会把第二张吞掉（真机 RT…003/004 少 3.2），
     * 改为 {@link #setReturnedCost} 覆盖写。保留本方法只为「逐次累加」场景将来真要时可直接用。
     */
    @Update("UPDATE wo_material_issue_line SET returned_cost_amount = COALESCE(returned_cost_amount, 0) + #{amount} " +
            "WHERE id = #{lineId}")
    int addReturnedCost(@Param("lineId") Long lineId, @Param("amount") BigDecimal amount);

    /**
     * 覆盖写已退成本（M109）：值 = 原领料单价 × **累计**退量，与「点过几次」无关，重复执行结果不变。
     * 口径见 docs/return-cost-gap-design.md §4。
     */
    @Update("UPDATE wo_material_issue_line SET returned_cost_amount = #{amount} WHERE id = #{lineId}")
    int setReturnedCost(@Param("lineId") Long lineId, @Param("amount") BigDecimal amount);

    /** 报废冲销：减回已报废数量（不能减成负数） */
    @Update("UPDATE wo_material_issue_line SET scrapped_qty = COALESCE(scrapped_qty, 0) - #{qty} " +
            "WHERE id = #{lineId} AND COALESCE(scrapped_qty, 0) >= #{qty}")
    int subtractScrappedQty(@Param("lineId") Long lineId, @Param("qty") BigDecimal qty);

    /**
     * 批次按 ERP 实际出库校准回写（M111）。
     *
     * <p>`batch_id` 必须显式置 NULL：MES 自造批次在本地 {@code tr_batch} 里可能有 id，
     * 但 ERP 是按另几个批次出的，留着旧 id 会指向一个根本没出库的批次（AGENTS 坑 16：
     * MyBatis-Plus 的 updateById 跳 null，所以这里直接走 SQL set NULL）。
     *
     * <p>`batch_no` 存 ERP 返回的批次串（跨批时逗号分隔），长度由调用方按 varchar(64) 截断。
     */
    @Update("UPDATE wo_material_issue_line SET batch_no = #{batchNo}, batch_id = NULL WHERE id = #{lineId}")
    int setBatch(@Param("lineId") Long lineId, @Param("batchNo") String batchNo);

    /**
     * 追加一行备注（M111 批次校准留痕）。**幂等**：已含 {@code [M111]} 就不再追加，
     * 否则事件每重试一次就会多攒一段重复文本，把 varchar(500) 撑满后 insert 报错、
     * 整个事件永久失败。SQL 里 `[` 不是 LIKE 通配符（只有 % 和 _），可安全做子串判断。
     */
    @Update("UPDATE wo_material_issue_line SET remark = " +
            "CASE WHEN COALESCE(remark, '') LIKE '%[M111]%' THEN remark " +
            "ELSE CONCAT(COALESCE(remark || ' ', ''), #{note}) END " +
            "WHERE id = #{lineId}")
    int appendRemark(@Param("lineId") Long lineId, @Param("note") String note);
    /**
     * 工单材料成本净额（M22-A）：Σ已发 − Σ已退，取该工单下全部已发料行（含倒冲与计划外）。
     * **报废不冲减**：报废的料已经消耗，其成本是这张工单的损失，要从成品成本里体现。
     * 只统计已发料（ISSUED）的单据，草稿与作废单不参与。
     */
    @Select("SELECT COALESCE(SUM(COALESCE(l.issued_cost_amount, 0) - COALESCE(l.returned_cost_amount, 0)), 0) " +
            "FROM wo_material_issue_line l JOIN wo_material_issue h ON h.id = l.issue_id " +
            "WHERE h.work_order_id = #{workOrderId} AND h.status = 'ISSUED' " +
            "AND COALESCE(h.deleted, false) = false AND COALESCE(l.deleted, false) = false")
    BigDecimal sumNetCostByWorkOrder(@Param("workOrderId") Long workOrderId);

    /**
     * 成本未回填的行数（M22-A）：有实发量但金额为 0，说明这笔料的成本还没从 ERP 回读。
     * 只要 > 0，整张工单的材料成本就不完整，成品入库不许按半截金额入账。
     */
    @Select("SELECT COUNT(1) FROM wo_material_issue_line l JOIN wo_material_issue h ON h.id = l.issue_id " +
            "WHERE h.work_order_id = #{workOrderId} AND h.status = 'ISSUED' " +
            "AND COALESCE(h.deleted, false) = false AND COALESCE(l.deleted, false) = false " +
            "AND COALESCE(l.issue_qty, 0) > 0 AND COALESCE(l.issued_cost_amount, 0) = 0")
    int countUncostedLines(@Param("workOrderId") Long workOrderId);
}
