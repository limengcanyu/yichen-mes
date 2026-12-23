package com.yichen.mes.base.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.mes.base.entity.SpareIssue;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface SpareIssueMapper extends BaseMapper<SpareIssue> {

    /**
     * 当天单号已用的最大序号，<b>含已逻辑删除的行</b>。
     *
     * <p>草稿可删，计数式取号会让「删掉当天最后一张」后序号回退撞唯一索引（AGENTS 坑 17/134）。
     */
    @Select("SELECT COALESCE(MAX(CAST(SUBSTRING(doc_no, 11) AS INTEGER)), 0) "
            + "FROM base_spare_issue WHERE doc_no LIKE CONCAT(#{head}, '%')")
    int maxSeqIncludingDeleted(@Param("head") String head);
}
