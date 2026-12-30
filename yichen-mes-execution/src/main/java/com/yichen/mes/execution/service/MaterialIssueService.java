package com.yichen.mes.execution.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.service.IService;
import com.yichen.mes.execution.dto.MaterialIssueCreateRequest;
import com.yichen.mes.execution.dto.MaterialIssueDetail;
import com.yichen.mes.execution.dto.MaterialIssueReverseResult;
import com.yichen.mes.execution.entity.MaterialIssue;

/** 领料发料单服务：DRAFT → ISSUED（扣批次 + 写 Outbox）/ CANCELED */
public interface MaterialIssueService extends IService<MaterialIssue> {

    MaterialIssueDetail create(MaterialIssueCreateRequest request);

    /** 编辑（仅 DRAFT，整单覆盖行） */
    MaterialIssueDetail update(Long id, MaterialIssueCreateRequest request);

    MaterialIssueDetail detail(Long id);

    IPage<MaterialIssue> page(long pageNum, long pageSize, String status, String keyword, String issueType);

    /** 发料确认：扣减批次、写谱系边、写 ERP 出库事件（同一事务） */
    void issue(Long id);

    void cancel(Long id);

    /**
     * 红冲（退料）：ISSUED → REVERSED，回补批次、写 RETURN 谱系。
     *
     * <p>M122 起自动判定要不要通知 ERP：原发料事件没 {@code SENT} 过（ERP 从未记账）就只做本地红冲，
     * 否则按老行为推 {@code MATERIAL_RETURNED}。判定依据见 {@code MaterialIssueReverseResult.reason}。
     */
    MaterialIssueReverseResult reverse(Long id);

    /**
     * 强制本地红冲（M122，供死信台账「撤销本地单据」用）：不动 ERP、不写事件。
     *
     * <p>与 {@link #reverse(Long)} 共用同一套状态守卫（只有 ISSUED 能红冲、有退料记录不能红冲）。
     */
    MaterialIssueReverseResult reverseLocal(Long id, String reason);

    /**
     * 倒冲：建单 + 立即发料，同一事务（失败整单回滚，不留 DRAFT 垃圾）。
     * 来源固定 BACKFLUSH，单号走 MB 前缀；调用方负责算量与选批。
     */
    MaterialIssueDetail issueBackflush(MaterialIssueCreateRequest request);
}
