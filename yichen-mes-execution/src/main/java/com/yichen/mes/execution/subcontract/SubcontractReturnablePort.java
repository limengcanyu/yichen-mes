package com.yichen.mes.execution.subcontract;

/**
 * 委外组件可退量端口（M121）：退料在<b>同步</b>阶段就要挡住超退。
 *
 * <p>为什么不能只在 outbox 处理里校验：退料是异步投递，等到 handler 才发现超退时
 * 本地退料单已经落地、批次已经回补，只能写一条 DEAD 事件，用户看到的是「退料成功 + 账没动」
 * （真机 SCT 单没生成、ERP 可退 0 却退了 1）。所以这一层必须在 post 的事务里先问 ERP。</p>
 *
 * <p>可退量口径只认 ERP 回读的 {@code returnableQty}——MES 不自己算「已消耗」，
 * 因为消耗 = 已发 × 已收 ÷ 订单成品数，只有 ERP 知道订单成品数与累计收货数。</p>
 */
public interface SubcontractReturnablePort {

    /**
     * @param subcontractNo ERP 委外单号（页面填的 SC 号）
     * @return 双索引快照（ERP 物料 ID / 物料编码）；集成未启用或单查不到返回 {@link SubcontractPending#EMPTY}
     */
    SubcontractPending returnableOf(String subcontractNo);
}
