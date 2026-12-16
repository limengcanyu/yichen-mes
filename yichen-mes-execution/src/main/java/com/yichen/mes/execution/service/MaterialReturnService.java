package com.yichen.mes.execution.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.execution.dto.MaterialReturnDetail;
import com.yichen.mes.execution.dto.MaterialReturnRequest;
import com.yichen.mes.execution.entity.MaterialReturn;

import java.util.List;

/** 领料部分退料：按领料行退数量，一次过账 */
public interface MaterialReturnService extends IService<MaterialReturn> {

    /** 对已发料单按行退料（回补批次 + RETURN 谱系 + 推 ERP 入库，同一事务） */
    MaterialReturnDetail post(Long issueId, MaterialReturnRequest request);

    IPage<MaterialReturn> page(long pageNum, long pageSize, String keyword);

    MaterialReturnDetail detail(Long id);

    /** 该领料单的退料记录（新→旧） */
    List<MaterialReturn> listByIssue(Long issueId);
}
