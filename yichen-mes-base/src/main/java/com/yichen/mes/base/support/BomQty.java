package com.yichen.mes.base.support;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * BOM 用料口径的唯一实现：领料建议、齐套校验、倒冲都调这里，禁止各自再乘一遍。
 * 公式：qtyPer × qty ÷ baseQty × (1 + lossRate)，先算「基准量」再乘损耗，保留 4 位。
 */
public final class BomQty {

    private static final int SCALE = 4;

    private BomQty() {
    }

    /**
     * 按产出数量算某组件的标准用量。
     *
     * @param qtyPer   单位用量
     * @param lossRate 损耗率（可空，按 0）
     * @param qty      产出/报工数量
     * @param baseQty  基准数量（可空或 0，按 1）
     */
    public static BigDecimal demand(BigDecimal qtyPer, BigDecimal lossRate, BigDecimal qty,
                                    BigDecimal baseQty) {
        BigDecimal rate = BigDecimal.ONE.add(lossRate == null ? BigDecimal.ZERO : lossRate);
        BigDecimal base = (baseQty == null || baseQty.compareTo(BigDecimal.ZERO) == 0)
                ? BigDecimal.ONE : baseQty;
        return qtyPer.multiply(qty).divide(base, SCALE, RoundingMode.HALF_UP)
                .multiply(rate).setScale(SCALE, RoundingMode.HALF_UP);
    }
}
