package com.yichen.mes.execution.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.execution.dto.MaterialIssueCreateRequest;
import com.yichen.mes.execution.dto.MaterialIssueDetail;
import com.yichen.mes.execution.entity.MaterialIssue;

/** 领料发料单服务：DRAFT → ISSUED（扣批次 + 写 Outbox）/ CANCELED */
public interface MaterialIssueService extends IService<MaterialIssue> {

    MaterialIssueDetail create(MaterialIssueCreateRequest request);

    /** 编辑（仅 DRAFT，整单覆盖行） */
    MaterialIssueDetail update(Long id, MaterialIssueCreateRequest request);

    MaterialIssueDetail detail(Long id);

    IPage<MaterialIssue> page(long pageNum, long pageSize, String status, String keyword);

    /** 发料确认：扣减批次、写谱系边、写 ERP 出库事件（同一事务） */
    void issue(Long id);

    void cancel(Long id);
}
