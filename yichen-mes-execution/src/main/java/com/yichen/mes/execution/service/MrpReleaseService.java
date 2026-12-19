package com.yichen.mes.execution.service;

import com.yichen.mes.execution.dto.MrpReleaseRequest;
import com.yichen.mes.execution.dto.MrpReleaseResult;
import com.yichen.mes.execution.dto.MrpReleaseView;

import java.util.List;

/**
 * MRP 落单（M24-C）：把净需求变成工单草稿（自制件）与请购单（采购件）。
 *
 * <p>只到草稿 {@code CREATED}，下达/排程仍在工单页做。
 * 落单批次号同时是 ERP 请购单幂等键，失败重试必须复用同一批次号。
 */
public interface MrpReleaseService {

    /** 落单；{@code releaseNo} 非空表示重试该批次 */
    MrpReleaseResult release(MrpReleaseRequest request);

    /** 最近落单批次（页面「落单记录」） */
    List<MrpReleaseView> recent(int limit);
}
