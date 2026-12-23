package com.yichen.mes.base.service;

import java.math.BigDecimal;

/**
 * 备件出库出口（SPI，M40）。
 *
 * <p>库存权威只在 ERP，本接口只定义「出这一行」，实现放在能调 ERP 的模块（`yichen-mes-openapi` 的
 * {@code ErpSpareStockAdapter}），依赖方向 openapi → base 不破（与 {@link EquipmentStatePort} 同款）。
 *
 * <p>base 侧用 {@code ObjectProvider<SpareStockPort>} 取：拿不到实现时**明确报错**，
 * 绝不静默成功——备件出库没有本地兜底库存。
 */
public interface SpareStockPort {

    /**
     * 出库一行。
     *
     * @param request 幂等键必须形如 {@code SP:<单号>:<行号>}，ERP 重复调用只会命中幂等、不重复变动库存
     * @return ERP 的流水号与金额（金额以 ERP 返回为准，不要自己乘单价）
     * @throws com.yichen.mes.common.BusinessException ERP 拒绝或不可用时，消息要能直接展示给用户
     */
    SpareStockResult issue(SpareStockRequest request);

    /** 出库请求（物料 + 数量 + 幂等键） */
    record SpareStockRequest(String idempotencyKey, Long materialId, BigDecimal quantity,
                             String externalNo, String remark) {
    }

    /** 出库结果：金额一律取 ERP 返回值，跨批出库时 unitCost 是加权均价 */
    record SpareStockResult(String bizNo, BigDecimal unitCost, BigDecimal costAmount, boolean idempotent) {
    }
}
