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

    /** 报废冲销：减回已报废数量（不能减成负数） */
    @Update("UPDATE wo_material_issue_line SET scrapped_qty = COALESCE(scrapped_qty, 0) - #{qty} " +
            "WHERE id = #{lineId} AND COALESCE(scrapped_qty, 0) >= #{qty}")
    int subtractScrappedQty(@Param("lineId") Long lineId, @Param("qty") BigDecimal qty);
}
