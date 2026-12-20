package com.yichen.mes.execution.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.mes.execution.entity.MrpDemand;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface MrpDemandMapper extends BaseMapper<MrpDemand> {

    /**
     * 单号最大值（不含 deleted 条件）。
     *
     * <p>必须走自定义 SQL：BaseMapper 默认过滤 {@code deleted = false}，删掉当天最后一条后
     * {@code max(doc_no)} 会回退，而唯一索引不区分 deleted，插入直接撞键。
     */
    @Select("SELECT max(doc_no) FROM mrp_demand WHERE doc_no LIKE #{prefix} || '%'")
    String selectMaxDocNo(@Param("prefix") String prefix);
}
