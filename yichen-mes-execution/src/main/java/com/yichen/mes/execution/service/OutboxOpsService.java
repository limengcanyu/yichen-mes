package com.yichen.mes.execution.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.execution.dto.OutboxEventView;
import com.yichen.mes.execution.dto.OutboxRepushRequest;
import com.yichen.mes.execution.dto.OutboxRepushResult;
import com.yichen.mes.execution.dto.OutboxRetryResult;
import com.yichen.mes.execution.dto.OutboxRevokeResult;
import com.yichen.mes.execution.dto.OutboxSummaryView;

import java.util.List;

/** Outbox 运维：失败事件查询与手动重投（运维只改状态，投递仍只走 OutboxDispatcher） */
public interface OutboxOpsService {

    IPage<OutboxEventView> page(long pageNum, long pageSize, String status, String topic, String keyword);

    OutboxEventView detail(Long id);

    /** 单条重投：仅 FAILED / DEAD 可重置为 NEW */
    void retry(Long id);

    /** 批量重投：逐条判定 */
    OutboxRetryResult retryBatch(List<Long> ids);

    /** 四态总数 + 按主题透视（M110），兼作主题下拉字典 */
    OutboxSummaryView summary();

    /**
     * 一键重推死信（M110）：按主题/单号筛出 DEAD（可选含 FAILED）→ 重置 → **同步投递一轮** → 回查结果。
     *
     * <p>不加事务：重置与投递必须分开，否则投递失败会把「已重置」一起回滚，
     * 而重置本身是该留下的（调度器下一轮还要接着推）。
     */
    OutboxRepushResult repush(OutboxRepushRequest request);

    /**
     * 撤销本地单据（M122）：只对「发料事件还没过账」的死信开放。
     *
     * <p>语义是「承认这张单是错单」——本地红冲（撤单据与已发口径，不回补批次、不动 ERP），
     * 并把该事件置 {@code IGNORED} 归档，此后不会被一键重推再捞回来。
     * 反过来，已 {@code SENT} 的事件不能走这条路：那说明 ERP 已经记账，要撤必须走退货链路。
     */
    OutboxRevokeResult revokeLocal(Long id, String reason);
}
