package com.yichen.mes.execution.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.execution.dto.OutboxEventView;
import com.yichen.mes.execution.dto.OutboxRetryResult;

import java.util.List;

/** Outbox 运维：失败事件查询与手动重投（运维只改状态，投递仍只走 OutboxDispatcher） */
public interface OutboxOpsService {

    IPage<OutboxEventView> page(long pageNum, long pageSize, String status, String topic, String keyword);

    OutboxEventView detail(Long id);

    /** 单条重投：仅 FAILED / DEAD 可重置为 NEW */
    void retry(Long id);

    /** 批量重投：逐条判定 */
    OutboxRetryResult retryBatch(List<Long> ids);
}
