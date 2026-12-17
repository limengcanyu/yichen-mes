package com.yichen.mes.execution.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.mes.execution.entity.MaterialIssueLine;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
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
     */
    @Update("UPDATE wo_material_issue_line SET returned_cost_amount = COALESCE(returned_cost_amount, 0) + #{amount} " +
            "WHERE id = #{lineId}")
    int addReturnedCost(@Param("lineId") Long lineId, @Param("amount") BigDecimal amount);

    /** 报废冲销：减回已报废数量（不能减成负数） */
    @Update("UPDATE wo_material_issue_line SET scrapped_qty = COALESCE(scrapped_qty, 0) - #{qty} " +
            "WHERE id = #{lineId} AND COALESCE(scrapped_qty, 0) >= #{qty}")
    int subtractScrappedQty(@Param("lineId") Long lineId, @Param("qty") BigDecimal qty);
}
