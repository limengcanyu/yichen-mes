package com.yichen.mes.base.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.mes.base.entity.CheckSheet;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface CheckSheetMapper extends BaseMapper<CheckSheet> {

    /**
     * 当天单号已用的最大序号，<b>含已逻辑删除的行</b>。
     *
     * <p>点检草稿可删（设计 D4），用 {@code count(...) + 1} 会在「删掉当天最后一张」后把序号算回去，
     * 与唯一索引 {@code uk_check_sheet_doc_no} 撞键（AGENTS 坑 17）。租户条件由拦截器拼接。
     */
    @Select("SELECT COALESCE(MAX(CAST(SUBSTRING(doc_no, 11) AS INTEGER)), 0) "
            + "FROM base_check_sheet WHERE doc_no LIKE CONCAT(#{head}, '%')")
    int maxSeqIncludingDeleted(@Param("head") String head);
}
