package com.yichen.mes.base.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.mes.base.entity.MaintTask;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface MaintTaskMapper extends BaseMapper<MaintTask> {

    /**
     * 当天单号已用的最大序号，<b>含已逻辑删除的行</b>（与 {@link CheckSheetMapper} 同因，AGENTS 坑 17）。
     * M39 同批把 M38 的 {@code count(...) + 1} 换掉。
     */
    @Select("SELECT COALESCE(MAX(CAST(SUBSTRING(doc_no, 11) AS INTEGER)), 0) "
            + "FROM base_maint_task WHERE doc_no LIKE CONCAT(#{head}, '%')")
    int maxSeqIncludingDeleted(@Param("head") String head);
}
